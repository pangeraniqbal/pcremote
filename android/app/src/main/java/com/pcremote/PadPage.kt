package com.pcremote

import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.os.SystemClock
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CenterFocusStrong
import androidx.compose.material.icons.filled.ControlCamera
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.SwapVert
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Menampung delta sentuhan dengan normalisasi DPI & kurva akselerasi independen refresh-rate (dp/ms),
 * lalu mengirimkannya langsung dengan presisi 0.25 px lewat jalur cepat UDP / TCP_NODELAY.
 */
class PadSender(private val c: ConnectionManager) {
    @Volatile var sens = 1.4f
    @Volatile var natural = true
    @Volatile var density = 2.75f
    @Volatile var leftBtnHeld = false
    @Volatile var rightBtnHeld = false
    private var mx = 0f
    private var my = 0f
    private var sx = 0f
    private var sy = 0f
    private var smoothVel = 0f
    private var lastMoveAt = 0L
    private var lastFlushAt = 0L

    fun resetStroke() {
        smoothVel = 0f
        lastMoveAt = 0L
        lastFlushAt = 0L
    }

    fun move(dx: Float, dy: Float, eventTimeMs: Long = SystemClock.uptimeMillis()) {
        val invD = 1f / density.coerceAtLeast(1f)
        val dxDp = dx * invD
        val dyDp = dy * invD
        val dtMs = if (lastMoveAt == 0L) 8f else (eventTimeMs - lastMoveAt).coerceIn(2L, 40L).toFloat()
        lastMoveAt = eventTimeMs

        val vel = hypot(dxDp, dyDp) / dtMs
        smoothVel = if (smoothVel == 0f) vel else smoothVel * 0.68f + vel * 0.32f
        val curve = 0.68f + (smoothVel * 1.15f).coerceAtMost(2.15f)
        val gain = sens * 2.55f * curve
        mx += dxDp * gain
        my += dyDp * gain
    }

    fun scroll(dx: Float, dy: Float) {
        val k = (if (natural) 5.5f else -5.5f) / density.coerceAtLeast(1f)
        sy += dy * k
        sx -= dx * k
    }

    fun flush(force: Boolean = true) {
        val now = SystemClock.uptimeMillis()
        if (!force && now - lastFlushAt < 11L) return
        lastFlushAt = now

        if (c.supportsSubPixel()) {
            val ix4 = (mx * 4f).roundToInt()
            val iy4 = (my * 4f).roundToInt()
            if (ix4 != 0 || iy4 != 0) {
                mx -= ix4 / 4f
                my -= iy4 / 4f
                c.mouseMove(ix4, iy4)
            }
        } else {
            val ix = mx.roundToInt()
            val iy = my.roundToInt()
            if (ix != 0 || iy != 0) {
                mx -= ix
                my -= iy
                c.mouseMove(ix * 4, iy * 4)
            }
        }
        val jx = sx.roundToInt()
        val jy = sy.roundToInt()
        if (jx != 0 || jy != 0) {
            sx -= jx
            sy -= jy
            c.mouseScroll(jx, jy)
        }
    }

    fun click(b: String) = c.send("mouse.btn") { put("b", b); put("s", "click") }
    fun down(b: String) = c.send("mouse.btn") { put("b", b); put("s", "down") }
    fun up(b: String) = c.send("mouse.btn") { put("b", b); put("s", "up") }
    fun holdDown(b: String) {
        if (b == "left") leftBtnHeld = true
        else if (b == "right") rightBtnHeld = true
        down(b)
    }
    fun holdUp(b: String) {
        if (b == "left") leftBtnHeld = false
        else if (b == "right") rightBtnHeld = false
        up(b)
    }
}

/** Siklus cepat bahasa dikte suara (tekan-tahan tombol Dikte). */
internal fun cycleVoiceDictationLang(current: String) {
    val (next, label) = when (current) {
        "id-ID" -> "en-US" to "English"
        "en-US" -> "auto" to "Otomatis"
        else -> "id-ID" to "Indonesia"
    }
    Core.scope.launch { Core.store.setVoiceLang(next) }
    Core.toasts.tryEmit("Bahasa dikte: $label")
}

/** Launcher dikte suara bersama (dipakai di PadPage maupun Fullscreen Keyboard Dock) dengan opsi ID / EN / Otomatis. */
@Composable
internal fun rememberVoiceDictation(c: ConnectionManager): () -> Unit {
    val voiceLang by Core.store.voiceLang.collectAsStateWithLifecycle(initialValue = "id-ID")
    val latestLang = rememberUpdatedState(voiceLang)
    val voiceLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            val rawSpoken = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull().orEmpty()
            val spoken = rawSpoken
                .replace('\u00A0', ' ')
                .replace(Regex("[\\p{Cf}]"), "")
                .replace(Regex("[ \\t]+"), " ")
                .trim()
            if (spoken.isNotEmpty()) {
                Core.scope.launch {
                    if (c.state.value !is Conn.Online) {
                        withTimeoutOrNull(3000L) {
                            c.state.first { it is Conn.Online }
                        }
                    }
                    if (c.state.value is Conn.Online) {
                        c.typeText(0, spoken)
                        Core.toasts.tryEmit("Mengetik: $spoken")
                    } else {
                        Core.toasts.tryEmit("Tidak terhubung ke PC")
                    }
                }
            }
        }
    }
    return {
        val lang = latestLang.value
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            when (lang) {
                "en-US" -> {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "en-US")
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "en-US")
                    putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, "en-US")
                    putExtra(RecognizerIntent.EXTRA_PROMPT, "Speak (English)…")
                }
                "auto" -> {
                    putExtra(RecognizerIntent.EXTRA_PROMPT, "Bicara / Speak…")
                }
                else -> {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, "id-ID")
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "id-ID")
                    putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, "id-ID")
                    putExtra(RecognizerIntent.EXTRA_PROMPT, "Bicara (Indonesia)…")
                }
            }
        }
        runCatching { voiceLauncher.launch(i) }.onFailure {
            Core.toasts.tryEmit("Voice typing tidak tersedia di HP ini")
        }
    }
}

/** Trackpad lebar penuh di atas Fullscreen Keyboard Dock saat mode Landscape (tanpa Tampil Layar). */
@Composable
internal fun LandscapeTrackpadAboveKeyboard(c: ConnectionManager, modifier: Modifier = Modifier) {
    val sens by Core.store.padSens.collectAsStateWithLifecycle(initialValue = 1.4f)
    val natural by Core.store.padNatural.collectAsStateWithLifecycle(initialValue = true)
    val density = LocalDensity.current.density
    val pad = remember(c) { PadSender(c) }
    pad.sens = sens
    pad.natural = natural
    pad.density = density

    BoxWithConstraints(modifier) {
        if (maxHeight >= 44.dp) {
            UnifiedTrackpadCard(
                pad = pad,
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                radius = 18.dp,
                stripWidth = 48.dp,
            )
        }
    }
}

/**
 * Halaman Pad V2 — Trackpad bersih tanpa distraksi + strip scroll menyatu (#262628) + tombol klik #242426 + Keyboard/Dikte.
 */
@Composable
fun PadPage() {
    val c = Core.conn
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val connState by c.state.collectAsStateWithLifecycle()
    val sens by Core.store.padSens.collectAsStateWithLifecycle(initialValue = 1.4f)
    val natural by Core.store.padNatural.collectAsStateWithLifecycle(initialValue = true)
    val gyroSens by Core.store.gyroSens.collectAsStateWithLifecycle(initialValue = 1.2f)
    val gyroHoldMode by Core.store.gyroHoldMode.collectAsStateWithLifecycle(initialValue = true)
    val voiceLang by Core.store.voiceLang.collectAsStateWithLifecycle(initialValue = "id-ID")
    val density = LocalDensity.current.density
    val pad = remember { PadSender(c) }
    pad.sens = sens
    pad.natural = natural
    pad.density = density
    var kb by Core.padKb
    var gyroOn by Core.padGyro
    val startVoice = rememberVoiceDictation(c)

    val hasGyro = remember(ctx) { hasGyroscopeSensor(ctx) }
    val gyroEngine = remember(ctx, c) { GyroPointerEngine(ctx, c) }
    val gyroCalibrating by gyroEngine.calibrating.collectAsStateWithLifecycle()
    val cfg = LocalConfiguration.current
    gyroEngine.sensitivity = gyroSens
    gyroEngine.holdToAim = gyroHoldMode
    gyroEngine.naturalScroll = natural
    gyroEngine.displayRotation = remember(cfg.orientation, ctx) { readDisplayRotation(ctx) }

    var appResumed by remember(lifecycleOwner) {
        mutableStateOf(lifecycleOwner.lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
    }
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, ev ->
            when (ev) {
                Lifecycle.Event.ON_RESUME -> appResumed = true
                Lifecycle.Event.ON_PAUSE, Lifecycle.Event.ON_STOP -> appResumed = false
                else -> {}
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    val overlayBlocking = Core.showSettings.value || Core.macroEditorOpen.value || Core.screenFullscreen.value
    val lockGyroOrientation = gyroOn && hasGyro && !kb && !overlayBlocking
    DisposableEffect(ctx, lockGyroOrientation) {
        val act = ctx.findActivity()
        if (lockGyroOrientation && act != null) {
            act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_LOCKED
        }
        onDispose {
            if (lockGyroOrientation && act != null) {
                act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
    }
    val shouldRunGyro = lockGyroOrientation && appResumed && connState is Conn.Online
    DisposableEffect(shouldRunGyro) {
        if (shouldRunGyro) {
            if (!gyroEngine.start()) {
                gyroOn = false
                Core.toasts.tryEmit("Sensor gyroscope tidak tersedia di HP ini")
            }
        } else {
            gyroEngine.stop()
        }
        onDispose { gyroEngine.stop() }
    }

    fun toggleGyro() {
        if (!gyroOn) {
            if (!hasGyro) {
                Core.toasts.tryEmit("Sensor gyroscope tidak tersedia di HP ini")
                return
            }
            if (connState !is Conn.Online) {
                Core.toasts.tryEmit("Belum terhubung ke PC")
                return
            }
            gyroOn = true
        } else {
            gyroOn = false
        }
    }

    fun recenterCursor() {
        if (connState !is Conn.Online) {
            Core.toasts.tryEmit("Belum terhubung ke PC")
            return
        }
        gyroEngine.recenter()
    }

    fun btnDown(b: String) {
        if (gyroOn) gyroEngine.onButtonDown(b)
        pad.holdDown(b)
    }

    fun btnUp(b: String) {
        gyroEngine.onButtonUp(b)
        pad.holdUp(b)
    }

    val wide = isWideLayout()
    val narrow = isNarrowPane()
    val compact = isCompactChrome()
    val landscape = isLandscape()
    val screenOn = isScreenActive()

    if (kb && !landscape && !screenOn) {
        // Portrait tanpa tampil layar + Keyboard:
        // Touchpad di atas -> Klik kiri & Klik kanan persis di bawah touchpad -> Text field + Dikte + Keyboard biru -> Modifiers.
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val showPad = maxHeight >= 210.dp
            val kbState = rememberLiveKeyboardState(c)
            val inputH = if (showPad) 44.dp else 38.dp
            Column(
                Modifier
                    .fillMaxSize()
                    .let { if (!showPad) it.verticalScroll(rememberScrollState()) else it }
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (showPad) {
                    UnifiedTrackpadCard(
                        pad = pad,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        radius = 20.dp,
                        stripWidth = 48.dp,
                    )
                }
                Row(
                    Modifier.fillMaxWidth().height(if (showPad) 48.dp else 44.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    HoldButton("Klik kiri", Modifier.weight(1f).fillMaxHeight(), { pad.holdDown("left") }, { pad.holdUp("left") }, compact = !showPad)
                    HoldButton("Klik kanan", Modifier.weight(1f).fillMaxHeight(), { pad.holdDown("right") }, { pad.holdUp("right") }, compact = !showPad)
                }
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    LiveInputBox(kbState, compact = !showPad, modifier = Modifier.weight(1f))
                    IconBox(Icons.Default.Mic, false, Modifier.size(inputH), onLongClick = { cycleVoiceDictationLang(voiceLang) }) { startVoice() }
                    IconBox(Icons.Default.Keyboard, true, Modifier.size(inputH)) { kb = false }
                }
                LiveModifiersRow(kbState, compact = !showPad)
            }
        }
    } else if (kb) {
        // Portrait + Layar + Keyboard:
        // Klik kiri & Klik kanan di atas text field -> Text field + Dikte + Keyboard biru -> Modifiers.
        val kbState = rememberLiveKeyboardState(c)
        val tight = landscape
        val rowH = if (tight) 38.dp else 44.dp
        val iconSz = if (tight) 38.dp else 44.dp
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = if (narrow) 4.dp else 16.dp, vertical = if (tight) 4.dp else 8.dp),
            verticalArrangement = Arrangement.spacedBy(if (tight) 6.dp else 10.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().height(rowH),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HoldButton("Klik kiri", Modifier.weight(1f).fillMaxHeight(), { pad.holdDown("left") }, { pad.holdUp("left") }, compact = tight)
                HoldButton("Klik kanan", Modifier.weight(1f).fillMaxHeight(), { pad.holdDown("right") }, { pad.holdUp("right") }, compact = tight)
            }
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                LiveInputBox(kbState, compact = tight, modifier = Modifier.weight(1f))
                IconBox(Icons.Default.Mic, false, Modifier.size(iconSz), onLongClick = { cycleVoiceDictationLang(voiceLang) }) { startVoice() }
                IconBox(Icons.Default.Keyboard, true, Modifier.size(iconSz)) { kb = false }
            }
            LiveModifiersRow(kbState, compact = tight)
        }
    } else if (wide) {
        // Landscape tanpa layar V2: Kiri Trackpad/Gyro+ScrollStrip penuh, kanan 264dp (Klik kiri & Klik kanan sama besar + Dikte & Keyboard sama besar)
        Row(
            Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            UnifiedTrackpadCard(
                pad = pad,
                modifier = Modifier.weight(1f).fillMaxHeight(),
                radius = 24.dp,
                stripWidth = 52.dp,
                showGyroControls = hasGyro,
                gyroOn = gyroOn,
                gyroHoldMode = gyroHoldMode,
                gyroCalibrating = gyroCalibrating,
                gyroEngine = gyroEngine,
                compactControls = false,
                onToggleGyro = { toggleGyro() },
                onRecenter = { recenterCursor() },
            )
            Column(
                Modifier.width(264.dp).fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                HoldButton("Klik kiri", Modifier.fillMaxWidth().weight(1f), { btnDown("left") }, { btnUp("left") }, radius = 18.dp)
                HoldButton("Klik kanan", Modifier.fillMaxWidth().weight(1f), { btnDown("right") }, { btnUp("right") }, radius = 18.dp)
                Row(Modifier.fillMaxWidth().height(56.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    ToolPadBtn("Dikte", Icons.Default.Mic, false, Modifier.weight(1f).fillMaxHeight(), onLongClick = { cycleVoiceDictationLang(voiceLang) }) { startVoice() }
                    ToolPadBtn("Keyboard", Icons.Default.Keyboard, false, Modifier.weight(1f).fillMaxHeight()) { kb = true }
                }
            }
        }
    } else if (compact) {
        // Portrait + Layar atau Landscape + Layar (panel kanan)
        val btnH = if (narrow) 44.dp else 50.dp
        val iconW = if (narrow) 42.dp else 48.dp
        Column(
            Modifier
                .fillMaxSize()
                .padding(horizontal = if (narrow) 12.dp else 16.dp, vertical = if (narrow) 8.dp else 6.dp),
            verticalArrangement = Arrangement.spacedBy(if (narrow) 8.dp else 10.dp),
        ) {
            UnifiedTrackpadCard(
                pad = pad,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                radius = if (narrow) 18.dp else 20.dp,
                stripWidth = if (narrow) 40.dp else 46.dp,
                showGyroControls = hasGyro,
                gyroOn = gyroOn,
                gyroHoldMode = gyroHoldMode,
                gyroCalibrating = gyroCalibrating,
                gyroEngine = gyroEngine,
                compactControls = narrow,
                onToggleGyro = { toggleGyro() },
                onRecenter = { recenterCursor() },
            )
            Row(
                Modifier.fillMaxWidth().height(btnH),
                horizontalArrangement = Arrangement.spacedBy(if (narrow) 6.dp else 8.dp),
            ) {
                HoldButton(if (narrow) "Kiri" else "Klik kiri", Modifier.weight(1f).fillMaxHeight(), { btnDown("left") }, { btnUp("left") }, compact = true, radius = 14.dp)
                HoldButton(if (narrow) "Kanan" else "Klik kanan", Modifier.weight(1f).fillMaxHeight(), { btnDown("right") }, { btnUp("right") }, compact = true, radius = 14.dp)
                IconBox(Icons.Default.Mic, false, Modifier.width(iconW).fillMaxHeight(), radius = 14.dp, onLongClick = { cycleVoiceDictationLang(voiceLang) }) { startVoice() }
                IconBox(Icons.Default.Keyboard, false, Modifier.width(iconW).fillMaxHeight(), radius = 14.dp) { kb = true }
            }
        }
    } else {
        // Portrait penuh V2 (783:3111): Trackpad/Gyro+ScrollStrip + baris Klik (60dp) + baris Dikte & Keyboard (52dp)
        Column(
            Modifier
                .fillMaxSize()
                .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            UnifiedTrackpadCard(
                pad = pad,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                radius = 24.dp,
                stripWidth = 52.dp,
                showGyroControls = hasGyro,
                gyroOn = gyroOn,
                gyroHoldMode = gyroHoldMode,
                gyroCalibrating = gyroCalibrating,
                gyroEngine = gyroEngine,
                compactControls = false,
                onToggleGyro = { toggleGyro() },
                onRecenter = { recenterCursor() },
            )
            Row(
                Modifier.fillMaxWidth().height(60.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                HoldButton("Klik kiri", Modifier.weight(1f).fillMaxHeight(), { btnDown("left") }, { btnUp("left") }, radius = 18.dp)
                HoldButton("Klik kanan", Modifier.weight(1f).fillMaxHeight(), { btnDown("right") }, { btnUp("right") }, radius = 18.dp)
            }
            Row(
                Modifier.fillMaxWidth().height(52.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ToolPadBtn("Dikte", Icons.Default.Mic, false, Modifier.weight(1f).fillMaxHeight(), onLongClick = { cycleVoiceDictationLang(voiceLang) }) { startVoice() }
                ToolPadBtn("Keyboard", Icons.Default.Keyboard, false, Modifier.weight(1f).fillMaxHeight()) { kb = true }
            }
        }
    }
}

/**
 * Kartu Trackpad & Gyro Pointer terpadu V2:
 * - Mode Trackpad: permukaan sentuh Compose murni multi-touch + sampel historis 120–480 Hz + pil cepat Gyro.
 * - Mode Gyro Pointer: area Clutch (tahan = jeda di Toggle Aktif, atau tahan = bidik di Tahan Bidik),
 *   ketuk = klik kiri anti-miss, 2 jari = klik kanan/scroll, pil Tengah (Recenter) & pil Gyro aktif.
 * - Strip kanan #262628 selalu aktif untuk scroll halus (otomatis menjeda gyro saat sedang scroll).
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun UnifiedTrackpadCard(
    pad: PadSender,
    modifier: Modifier,
    radius: Dp = 24.dp,
    stripWidth: Dp = 52.dp,
    showGyroControls: Boolean = false,
    gyroOn: Boolean = false,
    gyroHoldMode: Boolean = true,
    gyroCalibrating: Boolean = false,
    gyroEngine: GyroPointerEngine? = null,
    compactControls: Boolean = false,
    onToggleGyro: (() -> Unit)? = null,
    onRecenter: (() -> Unit)? = null,
) {
    val hf = LocalHapticFeedback.current
    var clutchDown by remember { mutableStateOf(false) }
    var gyroScrollDown by remember { mutableStateOf(false) }

    LaunchedEffect(gyroOn) {
        if (!gyroOn) {
            clutchDown = false
            gyroScrollDown = false
            gyroEngine?.setClutchTouching(false)
            gyroEngine?.setScrollPaused(false)
            gyroEngine?.setGyroScrollHeld(false)
        }
    }

    Row(
        modifier
            .clip(RoundedCornerShape(radius))
            .background(Surf),
    ) {
        BoxWithConstraints(Modifier.weight(1f).fillMaxHeight()) {
            val iconOnlyPills = maxWidth < 225.dp
            val compactBar = compactControls || maxWidth < 290.dp
            val showCenterIcon = maxHeight >= 140.dp
            Crossfade(
                targetState = gyroOn,
                animationSpec = tween(180, easing = FastOutSlowInEasing),
                label = "padGyroCrossfade",
            ) { isGyro ->
                if (!isGyro) {
                    // Permukaan Trackpad murni (mendukung multi-touch bersamaan dengan tombol tahan Klik kiri/kanan)
                    Box(
                        Modifier
                            .fillMaxSize()
                            .pointerInput(pad) {
                                val slop = viewConfiguration.touchSlop
                                val moveSlop = slop * 0.50f
                                var lastTapUpAt = 0L

                                awaitEachGesture {
                                    val first = awaitFirstDown(requireUnconsumed = true)
                                    first.consume()
                                    val downAt = first.uptimeMillis
                                    val dragCandidate = !pad.leftBtnHeld && (downAt - lastTapUpAt) in 1L..299L
                                    var activeId = first.id
                                    var lastX = first.position.x
                                    var lastY = first.position.y
                                    var lastCx = 0f
                                    var lastCy = 0f
                                    var inMulti = false
                                    var maxPtr = 1
                                    var moved = false
                                    var scrolled = false
                                    var dragging = false
                                    var totalX = 0f
                                    var totalY = 0f
                                    var sTotalX = 0f
                                    var sTotalY = 0f
                                    var lastEventTime = downAt
                                    var cancelled = false

                                    pad.resetStroke()

                                    fun feedSingleMove(dx: Float, dy: Float, tMs: Long) {
                                        if (dx == 0f && dy == 0f) return
                                        totalX += dx
                                        totalY += dy
                                        if (!moved && hypot(totalX, totalY) > moveSlop) {
                                            moved = true
                                            if (dragCandidate && !pad.leftBtnHeld) {
                                                dragging = true
                                                pad.down("left")
                                            }
                                            pad.move(totalX * 0.5f, totalY * 0.5f, tMs)
                                            pad.flush(force = true)
                                        } else if (moved) {
                                            pad.move(dx, dy, tMs)
                                            pad.flush(force = false)
                                        }
                                    }

                                    fun feedScroll(dx: Float, dy: Float) {
                                        if (dx == 0f && dy == 0f) return
                                        sTotalX += dx
                                        sTotalY += dy
                                        if (!scrolled && hypot(sTotalX, sTotalY) > slop) scrolled = true
                                        if (scrolled) {
                                            pad.scroll(dx, dy)
                                            pad.flush(force = false)
                                        }
                                    }

                                    try {
                                        while (true) {
                                            val ev = awaitPointerEvent()
                                            val pressed = ev.changes.filter { it.pressed }
                                            val count = pressed.size
                                            ev.changes.firstOrNull()?.let { lastEventTime = it.uptimeMillis }
                                            if (count == 0) {
                                                ev.changes.forEach { it.consume() }
                                                break
                                            }
                                            if (count > maxPtr) maxPtr = count

                                            if (count >= 2) {
                                                var cx = 0f
                                                var cy = 0f
                                                for (ch in pressed) {
                                                    cx += ch.position.x
                                                    cy += ch.position.y
                                                }
                                                cx /= count
                                                cy /= count
                                                if (!inMulti) {
                                                    inMulti = true
                                                    lastCx = cx
                                                    lastCy = cy
                                                } else {
                                                    feedScroll(cx - lastCx, cy - lastCy)
                                                    lastCx = cx
                                                    lastCy = cy
                                                }
                                                ev.changes.forEach { if (it.positionChanged()) it.consume() }
                                            } else if (maxPtr == 1 && count == 1) {
                                                inMulti = false
                                                val p = pressed.firstOrNull { it.id == activeId } ?: pressed[0].also {
                                                    activeId = it.id
                                                    lastX = it.position.x
                                                    lastY = it.position.y
                                                }
                                                val hist = p.historical
                                                for (h in hist) {
                                                    feedSingleMove(h.position.x - lastX, h.position.y - lastY, h.uptimeMillis)
                                                    lastX = h.position.x
                                                    lastY = h.position.y
                                                }
                                                feedSingleMove(p.position.x - lastX, p.position.y - lastY, p.uptimeMillis)
                                                lastX = p.position.x
                                                lastY = p.position.y
                                                if (p.positionChanged()) p.consume()
                                            } else {
                                                inMulti = false
                                                ev.changes.forEach { if (it.positionChanged()) it.consume() }
                                            }
                                        }
                                    } catch (t: Throwable) {
                                        cancelled = true
                                        throw t
                                    } finally {
                                        pad.flush(force = true)
                                        pad.resetStroke()
                                        val wasDrag = dragging
                                        if (dragging) {
                                            dragging = false
                                            pad.up("left")
                                        }
                                        if (!cancelled) {
                                            val dur = (lastEventTime - downAt).coerceAtLeast(0L)
                                            if (!wasDrag && !pad.leftBtnHeld && maxPtr == 1 && !moved && dur < 260L) {
                                                pad.click("left")
                                                lastTapUpAt = lastEventTime
                                            } else if (!pad.rightBtnHeld && maxPtr == 2 && !scrolled && dur < 320L) {
                                                pad.click("right")
                                            }
                                        }
                                    }
                                }
                            },
                    )
                } else {
                    // Permukaan Gyro Pointer:
                    // - Mode Toggle Aktif (default): menyentuh pad langsung menjeda gyro (Clutch / ketuk cepat = klik kiri nol goyang).
                    // - Mode Tahan Bidik: menahan pad mengaktifkan bidik gyro; ketuk cepat = klik kiri.
                    // - 2 jari geser = scroll, 2 jari ketuk = klik kanan.
                    val activeAim = if (gyroHoldMode) clutchDown else !clutchDown
                    val surfaceBg by animateColorAsState(
                        targetValue = if (clutchDown) SurfClick else Surf,
                        animationSpec = tween(150),
                        label = "gyroSurfBg",
                    )
                    val badgeBg by animateColorAsState(
                        targetValue = when {
                            gyroCalibrating -> AccentBg
                            activeAim -> Accent.copy(alpha = 0.22f)
                            else -> Surf2
                        },
                        animationSpec = tween(170),
                        label = "gyroBadgeBg",
                    )
                    val badgeTint by animateColorAsState(
                        targetValue = when {
                            gyroCalibrating -> AccentTint
                            activeAim -> AccentTint
                            else -> Muted
                        },
                        animationSpec = tween(170),
                        label = "gyroBadgeTint",
                    )
                    val latestHoldMode = rememberUpdatedState(gyroHoldMode)

                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(surfaceBg)
                            .pointerInput(pad, gyroEngine) {
                                val slop = viewConfiguration.touchSlop
                                awaitEachGesture {
                                    val first = awaitFirstDown(requireUnconsumed = true)
                                    first.consume()
                                    val downAt = first.uptimeMillis
                                    val downX = first.position.x
                                    val downY = first.position.y
                                    var maxPtr = 1
                                    var inMulti = false
                                    var fingerMoved = false
                                    var scrolled = false
                                    var lastCx = 0f
                                    var lastCy = 0f
                                    var sTotalX = 0f
                                    var sTotalY = 0f
                                    var lastEventTime = downAt
                                    var cancelled = false

                                    clutchDown = true
                                    gyroEngine?.setClutchTouching(true)

                                    try {
                                        while (true) {
                                            val ev = awaitPointerEvent()
                                            val pressed = ev.changes.filter { it.pressed }
                                            val count = pressed.size
                                            ev.changes.firstOrNull()?.let { lastEventTime = it.uptimeMillis }
                                            if (count == 0) {
                                                ev.changes.forEach { it.consume() }
                                                break
                                            }
                                            if (count > maxPtr) maxPtr = count
                                            if (count >= 2) {
                                                gyroEngine?.setScrollPaused(true)
                                                var cx = 0f
                                                var cy = 0f
                                                for (ch in pressed) {
                                                    cx += ch.position.x
                                                    cy += ch.position.y
                                                }
                                                cx /= count
                                                cy /= count
                                                if (!inMulti) {
                                                    inMulti = true
                                                    lastCx = cx
                                                    lastCy = cy
                                                } else {
                                                    val dx = cx - lastCx
                                                    val dy = cy - lastCy
                                                    lastCx = cx
                                                    lastCy = cy
                                                    sTotalX += dx
                                                    sTotalY += dy
                                                    if (!scrolled && hypot(sTotalX, sTotalY) > slop) scrolled = true
                                                    if (scrolled) {
                                                        pad.scroll(dx, dy)
                                                        pad.flush(force = false)
                                                    }
                                                }
                                                ev.changes.forEach { if (it.positionChanged()) it.consume() }
                                            } else {
                                                inMulti = false
                                                if (count == 1 && !fingerMoved) {
                                                    val p = pressed[0]
                                                    if (hypot(p.position.x - downX, p.position.y - downY) > slop) {
                                                        fingerMoved = true
                                                    }
                                                }
                                                ev.changes.forEach { if (it.positionChanged()) it.consume() }
                                            }
                                        }
                                    } catch (t: Throwable) {
                                        cancelled = true
                                        throw t
                                    } finally {
                                        val movedByGyro = gyroEngine?.movedSinceClutch == true
                                        clutchDown = false
                                        gyroEngine?.setClutchTouching(false)
                                        gyroEngine?.setScrollPaused(false)
                                        pad.flush(force = true)
                                        if (!cancelled) {
                                            val dur = (lastEventTime - downAt).coerceAtLeast(0L)
                                            val allowTapClick = !fingerMoved && (!latestHoldMode.value || !movedByGyro)
                                            if (maxPtr == 1 && allowTapClick && !pad.leftBtnHeld && dur < 230L) {
                                                // Ketuk cepat pada permukaan Gyro = klik kiri bebas goyang (Click Freeze)
                                                gyroEngine?.freezeForTap(if (latestHoldMode.value) 100L else 135L)
                                                pad.click("left")
                                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            } else if (maxPtr == 2 && !scrolled && !pad.rightBtnHeld && dur < 320L) {
                                                gyroEngine?.freezeForTap(135L)
                                                pad.click("right")
                                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            }
                                        }
                                    }
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(
                            Modifier.padding(
                                top = if (compactBar) 38.dp else 44.dp,
                                bottom = 10.dp,
                                start = 14.dp,
                                end = 14.dp,
                            ),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(if (compactBar) 6.dp else 10.dp, Alignment.CenterVertically),
                        ) {
                            if (showCenterIcon) {
                                Box(
                                    Modifier
                                        .size(if (compactBar) 40.dp else 52.dp)
                                        .clip(CircleShape)
                                        .background(badgeBg),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        imageVector = if (!activeAim && !gyroCalibrating) Icons.Default.Pause else Icons.Default.ControlCamera,
                                        contentDescription = null,
                                        tint = badgeTint,
                                        modifier = Modifier.size(if (compactBar) 20.dp else 26.dp),
                                    )
                                }
                            }
                            val hintText = when {
                                gyroCalibrating -> "Menyiapkan sensor…"
                                gyroHoldMode && clutchDown -> "Membidik aktif"
                                gyroHoldMode -> if (compactBar) "Tahan untuk bidik" else "Tahan untuk bidik · Ketuk = klik"
                                clutchDown -> if (compactBar) "Dijeda" else "Dijeda · Lepas untuk lanjut"
                                else -> if (compactBar) "Tahan untuk jeda" else "Arahkan HP · Tahan untuk jeda"
                            }
                            Text(
                                text = hintText,
                                color = if (activeAim && !gyroCalibrating) Ink.copy(alpha = 0.86f) else Muted,
                                fontSize = if (compactBar) 11.5.sp else 13.sp,
                                lineHeight = if (compactBar) 14.sp else 16.sp,
                                fontWeight = FontWeight.Medium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            // Kontrol overlay ringkas di bagian atas permukaan Pad (pil Gyro + tombol Tengah saat Gyro aktif)
            if (showGyroControls && onToggleGyro != null) {
                val pillH = if (compactBar) 32.dp else 36.dp
                val pillPadH = if (iconOnlyPills) 9.dp else if (compactBar) 9.dp else 12.dp
                val pillFont = if (compactBar) 12.sp else 12.5.sp
                Row(
                    Modifier
                        .align(Alignment.TopEnd)
                        .fillMaxWidth()
                        .padding(if (compactBar) 8.dp else 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (gyroOn) {
                        val activeAim = if (gyroHoldMode) clutchDown else !clutchDown
                        val dotCol by animateColorAsState(
                            targetValue = when {
                                gyroCalibrating -> AccentTint
                                activeAim -> Good
                                else -> Muted
                            },
                            animationSpec = tween(160),
                            label = "gyroDotCol",
                        )
                        Row(
                            Modifier.weight(1f),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(dotCol))
                            Text(
                                text = when {
                                    gyroCalibrating -> "Kalibrasi…"
                                    activeAim -> if (compactBar) "Aktif" else "Gyro aktif"
                                    else -> if (compactBar) "Jeda" else "Dijeda"
                                },
                                color = if (activeAim && !gyroCalibrating) Ink else Muted,
                                fontSize = if (compactBar) 11.5.sp else 12.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (onRecenter != null) {
                            val (recInt, recScale) = rememberPressInteraction(0.93f)
                            Row(
                                Modifier
                                    .scaleLayer(recScale)
                                    .height(pillH)
                                    .clip(CircleShape)
                                    .background(Surf2)
                                    .clickable(interactionSource = recInt, indication = LocalIndication.current) {
                                        hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onRecenter()
                                    }
                                    .padding(horizontal = pillPadH),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(Icons.Default.CenterFocusStrong, "Tengah layar", tint = Ink, modifier = Modifier.size(15.dp))
                                if (!iconOnlyPills) {
                                    Text("Tengah", color = Ink, fontSize = pillFont, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                }
                            }
                        }
                    } else {
                        Spacer(Modifier.weight(1f))
                    }

                    val (gyroInt, gyroScale) = rememberPressInteraction(0.93f)
                    val gyroPillBg by animateColorAsState(
                        targetValue = if (gyroOn) Accent else Surf2.copy(alpha = 0.88f),
                        animationSpec = tween(160),
                        label = "gyroPillBg",
                    )
                    Row(
                        Modifier
                            .scaleLayer(gyroScale)
                            .height(pillH)
                            .clip(CircleShape)
                            .background(gyroPillBg)
                            .clickable(interactionSource = gyroInt, indication = LocalIndication.current) {
                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onToggleGyro()
                            }
                            .padding(horizontal = pillPadH),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(
                            Icons.Default.ControlCamera,
                            contentDescription = if (gyroOn) "Matikan Gyro" else "Aktifkan Gyro",
                            tint = Ink,
                            modifier = Modifier.size(15.dp),
                        )
                        if (!iconOnlyPills) {
                            Text("Gyro", color = Ink, fontSize = pillFont, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        }
                    }
                }
            }

            // Tombol tahan Gyro Scroll di bawah permukaan Gyro (tahan & ayun pergelangan tangan atas/bawah untuk scroll)
            if (gyroOn && gyroEngine != null && maxHeight >= 115.dp) {
                val scrollBg by animateColorAsState(
                    targetValue = if (gyroScrollDown) Accent else Surf2.copy(alpha = 0.90f),
                    animationSpec = tween(140),
                    label = "gyroScrollBtnBg",
                )
                val scrollH = if (compactBar) 32.dp else 36.dp
                Row(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = if (compactBar) 8.dp else 12.dp)
                        .height(scrollH)
                        .clip(CircleShape)
                        .background(scrollBg)
                        .pointerInput(gyroEngine) {
                            awaitEachGesture {
                                val down = awaitFirstDown(requireUnconsumed = false)
                                down.consume()
                                gyroScrollDown = true
                                gyroEngine.setGyroScrollHeld(true)
                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                try {
                                    while (true) {
                                        val ev = awaitPointerEvent()
                                        val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                                        ch.consume()
                                        if (!ch.pressed) break
                                    }
                                } finally {
                                    gyroScrollDown = false
                                    gyroEngine.setGyroScrollHeld(false)
                                }
                            }
                        }
                        .padding(horizontal = if (compactBar) 12.dp else 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(Icons.Default.SwapVert, "Tahan Gyro Scroll", tint = Ink, modifier = Modifier.size(16.dp))
                    Text(
                        if (gyroScrollDown) "Ayun atas/bawah…" else if (compactBar) "Tahan Scroll" else "Tahan untuk Gyro Scroll",
                        color = Ink,
                        fontSize = if (compactBar) 11.5.sp else 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }
            }
        }
        Column(
            Modifier
                .width(stripWidth)
                .fillMaxHeight()
                .background(ScrollStripBg)
                .pointerInput(pad, gyroEngine) {
                    detectVerticalDragGestures(
                        onDragStart = { gyroEngine?.setScrollPaused(true) },
                        onDragEnd = {
                            gyroEngine?.setScrollPaused(false)
                            pad.flush()
                        },
                        onDragCancel = {
                            gyroEngine?.setScrollPaused(false)
                            pad.flush()
                        },
                    ) { change, dy ->
                        change.consume()
                        pad.scroll(0f, dy)
                        pad.flush(force = false)
                    }
                },
            verticalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Icon(Icons.Default.KeyboardArrowUp, null, tint = Muted, modifier = Modifier.size(19.dp))
            Icon(Icons.Default.KeyboardArrowDown, null, tint = Muted, modifier = Modifier.size(19.dp))
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ToolPadBtn(
    label: String,
    icon: ImageVector,
    active: Boolean,
    modifier: Modifier,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val hf = LocalHapticFeedback.current
    val (interaction, scale) = rememberPressInteraction(0.95f)
    val bg by animateColorAsState(if (active) Accent else Surf, tween(160), label = "toolPadBg")
    Row(
        modifier
            .scaleLayer(scale)
            .clip(RoundedCornerShape(16.dp))
            .background(bg)
            .combinedClickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                onClick = {
                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onClick()
                },
                onLongClick = if (onLongClick != null) ({
                    hf.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongClick()
                }) else null,
            )
            .padding(horizontal = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        Icon(icon, null, tint = Ink, modifier = Modifier.size(19.dp))
        Text(label, color = Ink, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun IconBox(
    icon: ImageVector,
    active: Boolean,
    modifier: Modifier = Modifier.width(48.dp).fillMaxHeight(),
    radius: Dp = 14.dp,
    onLongClick: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val hf = LocalHapticFeedback.current
    val (interaction, scale) = rememberPressInteraction(0.92f)
    val bg by animateColorAsState(if (active) Accent else Surf, tween(160), label = "iconBoxBg")
    Box(
        modifier
            .scaleLayer(scale)
            .clip(RoundedCornerShape(radius))
            .background(bg)
            .combinedClickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
                onClick = {
                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onClick()
                },
                onLongClick = if (onLongClick != null) ({
                    hf.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLongClick()
                }) else null,
            ),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, null, tint = Ink, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun HoldButton(
    label: String,
    modifier: Modifier,
    onDown: () -> Unit,
    onUp: () -> Unit,
    compact: Boolean = false,
    radius: Dp = 16.dp,
) {
    val hf = LocalHapticFeedback.current
    val latestOnDown = rememberUpdatedState(onDown)
    val latestOnUp = rememberUpdatedState(onUp)
    var pressed by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.96f else 1f,
        animationSpec = spring(dampingRatio = 0.74f, stiffness = 640f),
        label = "holdBtnScale",
    )
    val bg by animateColorAsState(if (pressed) Accent else SurfClick, tween(110), label = "holdBtnBg")
    Box(
        modifier
            .scaleLayer(scale)
            .clip(RoundedCornerShape(radius))
            .background(bg)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    pressed = true
                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    latestOnDown.value()
                    try {
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                            if (!ch.pressed) {
                                ch.consume()
                                break
                            }
                            ch.consume()
                        }
                    } finally {
                        pressed = false
                        latestOnUp.value()
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = Ink,
            fontSize = if (compact) 13.sp else 15.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
        )
    }
}

private const val SENT = "\u200B"

private class LiveKeyboardState(private val c: ConnectionManager) {
    var tf by mutableStateOf(TextFieldValue(SENT, TextRange(1)))
    var ctrl by mutableStateOf(false)
    var alt by mutableStateOf(false)
    var shift by mutableStateOf(false)
    var win by mutableStateOf(false)
    val focus = FocusRequester()

    fun mods(): List<String> = buildList {
        if (ctrl) add("ctrl")
        if (alt) add("alt")
        if (shift) add("shift")
        if (win) add("win")
    }

    fun clearMods() {
        ctrl = false; alt = false; shift = false; win = false
    }

    fun key(k: String) {
        c.combo(k, *mods().toTypedArray())
        clearMods()
        if (k == "Enter") {
            tf = TextFieldValue(SENT, TextRange(1))
        }
    }

    fun onChange(n: TextFieldValue) {
        val prev = tf.text
        val cur = n.text
        var p = 0
        val lim = min(prev.length, cur.length)
        while (p < lim && prev[p] == cur[p]) p++
        var bs = prev.length - p
        if (p == 0 && prev.length > 1 && bs > 0) bs = prev.length - 1
        val ins = cur.substring(p).replace(SENT, "")
        val m = mods()
        if (bs > 0 || ins.isNotEmpty()) {
            if (m.isNotEmpty() && bs == 0 && ins.isNotEmpty()) {
                c.combo(ins.take(1).uppercase(), *m.toTypedArray())
                if (ins.length > 1) c.typeText(0, ins.drop(1))
                clearMods()
            } else {
                c.typeText(bs, ins)
            }
        }
        val next = if (cur.isEmpty() || cur.length > 120) SENT else cur
        tf = TextFieldValue(next, TextRange(next.length))
    }
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun rememberLiveKeyboardState(c: ConnectionManager): LiveKeyboardState {
    val state = remember(c) { LiveKeyboardState(c) }
    val ime = LocalSoftwareKeyboardController.current
    LaunchedEffect(state) {
        delay(60L)
        runCatching { state.focus.requestFocus() }
        ime?.show()
    }
    DisposableEffect(state) { onDispose { ime?.hide() } }
    return state
}

@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun LiveInputBox(state: LiveKeyboardState, compact: Boolean, modifier: Modifier = Modifier) {
    val ime = LocalSoftwareKeyboardController.current
    val isEmptyPreview = state.tf.text.replace(SENT, "").isEmpty()
    BasicTextField(
        value = state.tf,
        onValueChange = { state.onChange(it) },
        modifier = modifier
            .height(if (compact) 38.dp else 44.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Surf)
            .border(1.dp, Surf2, RoundedCornerShape(12.dp))
            .clickable {
                runCatching { state.focus.requestFocus() }
                ime?.show()
            }
            .padding(horizontal = 14.dp)
            .focusRequester(state.focus),
        textStyle = TextStyle(color = Ink, fontSize = if (compact) 14.sp else 15.sp),
        cursorBrush = SolidColor(AccentTint),
        singleLine = true,
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Send, autoCorrectEnabled = false),
        keyboardActions = KeyboardActions(onSend = { state.key("Enter") }),
        decorationBox = { inner ->
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.CenterStart) {
                if (isEmptyPreview) {
                    Text("Ketik langsung ke PC…", color = Muted, fontSize = if (compact) 14.sp else 15.sp, maxLines = 1)
                }
                inner()
            }
        },
    )
}

@Composable
private fun LiveModifiersRow(state: LiveKeyboardState, compact: Boolean) {
    val h = if (compact) 34.dp else 40.dp
    LazyRow(horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 7.dp)) {
        item { KeyModChip("Ctrl", state.ctrl, h) { state.ctrl = !state.ctrl } }
        item { KeyModChip("Alt", state.alt, h) { state.alt = !state.alt } }
        item { KeyModChip("Shift", state.shift, h) { state.shift = !state.shift } }
        item { KeyModChip("Win", state.win, h) { state.win = !state.win } }
        items(
            listOf(
                "Esc" to "Esc",
                "Tab" to "Tab",
                "Del" to "Delete",
                "←" to "Left",
                "↑" to "Up",
                "↓" to "Down",
                "→" to "Right",
                "⏎" to "Enter",
                "⌫" to "Backspace",
                "Home" to "Home",
                "End" to "End",
                "PgUp" to "PageUp",
                "PgDn" to "PageDown",
            ),
        ) { (label, k) ->
            KeyModChip(label, false, h) { state.key(k) }
        }
    }
}

@Composable
private fun KeyModChip(label: String, active: Boolean, height: Dp, onClick: () -> Unit) {
    val hf = LocalHapticFeedback.current
    val (interaction, scale) = rememberPressInteraction(0.93f)
    val bg by animateColorAsState(if (active) Accent else Surf, tween(150), label = "keyModBg")
    Box(
        Modifier
            .scaleLayer(scale)
            .height(height)
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .clickable(interactionSource = interaction, indication = LocalIndication.current) {
                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            }
            .padding(horizontal = 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = Ink,
            fontSize = 13.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
        )
    }
}

/**
 * Panel Keyboard mengambang V2 (dipakai di Fullscreen Keyboard Dock & seluruh mode Keyboard Landscape).
 */
@Composable
internal fun KeyboardPanel(
    c: ConnectionManager,
    compact: Boolean = false,
    showVoice: Boolean = true,
    onClose: (() -> Unit)? = null,
) {
    val state = rememberLiveKeyboardState(c)
    val startVoice = rememberVoiceDictation(c)
    val voiceLang by Core.store.voiceLang.collectAsStateWithLifecycle(initialValue = "id-ID")
    val rowH = if (compact) 38.dp else 44.dp
    Column(verticalArrangement = Arrangement.spacedBy(if (compact) 7.dp else 10.dp)) {
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            LiveInputBox(state, compact = compact, modifier = Modifier.weight(1f))
            if (showVoice) {
                IconBox(
                    Icons.Default.Mic,
                    false,
                    Modifier.size(rowH),
                    radius = 12.dp,
                    onLongClick = { cycleVoiceDictationLang(voiceLang) },
                ) { startVoice() }
            }
            if (onClose != null) {
                val (interaction, scale) = rememberPressInteraction(0.94f)
                Box(
                    Modifier
                        .scaleLayer(scale)
                        .height(rowH)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Surf2)
                        .clickable(interactionSource = interaction, indication = LocalIndication.current, onClick = onClose)
                        .padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("Tutup", color = Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        LiveModifiersRow(state, compact = compact)
    }
}
