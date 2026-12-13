package com.pcremote

import android.app.Activity
import android.content.Intent
import android.os.SystemClock
import android.speech.RecognizerIntent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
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

    fun move(dx: Float, dy: Float) {
        val invD = 1f / density.coerceAtLeast(1f)
        val dxDp = dx * invD
        val dyDp = dy * invD
        val now = SystemClock.uptimeMillis()
        val dtMs = if (lastMoveAt == 0L) 8f else (now - lastMoveAt).coerceIn(4L, 40L).toFloat()
        lastMoveAt = now

        val vel = hypot(dxDp, dyDp) / dtMs   // kecepatan fisik jari (dp/ms), konsisten di 60/90/120 Hz
        smoothVel = if (smoothVel == 0f) vel else smoothVel * 0.65f + vel * 0.35f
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
        // Gabungkan event sentuh 120-480 Hz menjadi maks ~90 Hz (tiap 11 ms) agar tidak membanjiri kanal Wi-Fi!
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
}

@Composable
fun PadPage() {
    val c = Core.conn
    val sens by Core.store.padSens.collectAsStateWithLifecycle(initialValue = 1.4f)
    val natural by Core.store.padNatural.collectAsStateWithLifecycle(initialValue = true)
    val density = LocalDensity.current.density
    val pad = remember { PadSender(c) }
    pad.sens = sens
    pad.natural = natural
    pad.density = density
    var kb by Core.padKb

    DisposableEffect(Unit) {
        onDispose { Core.padKb.value = false }
    }

    val voiceLauncher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { res ->
        if (res.resultCode == Activity.RESULT_OK) {
            val spoken = res.data?.getStringArrayListExtra(RecognizerIntent.EXTRA_RESULTS)?.firstOrNull()?.trim().orEmpty()
            if (spoken.isNotEmpty()) {
                c.typeText(0, spoken)
                Core.toasts.tryEmit("Mengetik: $spoken")
            }
        }
    }
    fun startVoice() {
        val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
            putExtra(RecognizerIntent.EXTRA_LANGUAGE, "id-ID")
            putExtra(RecognizerIntent.EXTRA_LANGUAGE_PREFERENCE, "id-ID")
            putExtra(RecognizerIntent.EXTRA_ONLY_RETURN_LANGUAGE_PREFERENCE, "id-ID")
            putExtra(RecognizerIntent.EXTRA_PROMPT, "Bicara (Bahasa Indonesia)…")
        }
        runCatching { voiceLauncher.launch(i) }.onFailure {
            Core.toasts.tryEmit("Voice typing tidak tersedia di HP ini")
        }
    }

    val wide = isWideLayout()
    val narrow = isNarrowPane()
    val compact = isCompactChrome()
    val landscape = isLandscape()
    val screenOn = isScreenActive()
    if (kb && !landscape && !screenOn) {
        // Portrait tanpa tampil layar: pertahankan trackpad & scroll strip di atas keyboard agar tidak ada ruang kosong.
        BoxWithConstraints(Modifier.fillMaxSize()) {
            if (maxHeight >= 230.dp) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        Modifier.weight(1f).fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        TouchArea(pad, Modifier.weight(1f).fillMaxHeight(), showLabel = true)
                        ScrollStrip(pad, Modifier.width(42.dp).fillMaxHeight())
                    }
                    KeyboardPanel(c, compact = false)
                    Row(
                        Modifier.fillMaxWidth().height(48.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        HoldButton("Klik kiri", Modifier.weight(1f).fillMaxHeight(), { pad.down("left") }, { pad.up("left") })
                        HoldButton("Klik kanan", Modifier.weight(1f).fillMaxHeight(), { pad.down("right") }, { pad.up("right") })
                        IconBox(Icons.Default.Mic, false, Modifier.width(52.dp).fillMaxHeight()) { startVoice() }
                        IconBox(Icons.Default.Keyboard, true, Modifier.width(52.dp).fillMaxHeight()) { kb = false }
                    }
                }
            } else {
                Column(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    KeyboardPanel(c, compact = true)
                    Row(
                        Modifier.fillMaxWidth().height(42.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        HoldButton("Klik kiri", Modifier.weight(1f).fillMaxHeight(), { pad.down("left") }, { pad.up("left") }, compact = true)
                        HoldButton("Klik kanan", Modifier.weight(1f).fillMaxHeight(), { pad.down("right") }, { pad.up("right") }, compact = true)
                        IconBox(Icons.Default.Mic, false, Modifier.width(46.dp).fillMaxHeight()) { startVoice() }
                        IconBox(Icons.Default.Keyboard, true, Modifier.width(46.dp).fillMaxHeight()) { kb = false }
                    }
                }
            }
        }
    } else if (kb) {
        // Mode mengetik aktif (landscape atau portrait + tampil layar): hilangkan trackpad & scroll strip agar tidak menumpuk.
        val tight = landscape
        val btnH = if (tight) 36.dp else 46.dp
        val iconW = if (narrow) 42.dp else if (compact) 46.dp else 52.dp
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = if (narrow) 10.dp else 12.dp, vertical = if (tight) 4.dp else 8.dp),
            verticalArrangement = Arrangement.spacedBy(if (tight) 5.dp else 8.dp),
        ) {
            KeyboardPanel(c, compact = tight || narrow)
            Row(
                Modifier.fillMaxWidth().height(btnH),
                horizontalArrangement = Arrangement.spacedBy(if (narrow) 6.dp else 8.dp),
            ) {
                HoldButton(if (narrow) "Kiri" else "Klik kiri", Modifier.weight(1f).fillMaxHeight(), { pad.down("left") }, { pad.up("left") }, compact = compact || narrow)
                HoldButton(if (narrow) "Kanan" else "Klik kanan", Modifier.weight(1f).fillMaxHeight(), { pad.down("right") }, { pad.up("right") }, compact = compact || narrow)
                IconBox(Icons.Default.Mic, false, Modifier.width(iconW).fillMaxHeight()) { startVoice() }
                IconBox(Icons.Default.Keyboard, true, Modifier.width(iconW).fillMaxHeight()) { kb = false }
            }
        }
    } else if (wide) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 12.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            TouchArea(pad, Modifier.weight(1f).fillMaxHeight())
            ScrollStrip(pad, Modifier.width(42.dp).fillMaxHeight())
            Column(
                Modifier.width(124.dp).fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                HoldButton("Klik kiri", Modifier.fillMaxWidth().weight(1f), { pad.down("left") }, { pad.up("left") })
                HoldButton("Klik kanan", Modifier.fillMaxWidth().weight(1f), { pad.down("right") }, { pad.up("right") })
                Row(Modifier.fillMaxWidth().height(50.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    IconBox(Icons.Default.Mic, false, Modifier.weight(1f).fillMaxHeight()) { startVoice() }
                    IconBox(Icons.Default.Keyboard, false, Modifier.weight(1f).fillMaxHeight()) { kb = true }
                }
            }
        }
    } else {
        val btnH = if (narrow) 48.dp else if (compact) 52.dp else 64.dp
        val iconW = if (narrow) 42.dp else if (compact) 48.dp else 54.dp
        Column(
            Modifier.fillMaxSize().padding(horizontal = if (narrow) 10.dp else 12.dp, vertical = if (compact) 6.dp else 12.dp),
            verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 10.dp),
        ) {
            Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(if (narrow) 8.dp else 10.dp)) {
                TouchArea(pad, Modifier.weight(1f).fillMaxHeight(), showLabel = !isScreenActive())
                ScrollStrip(pad, Modifier.width(if (narrow) 34.dp else if (compact) 38.dp else 42.dp).fillMaxHeight())
            }
            Row(
                Modifier.fillMaxWidth().height(btnH),
                horizontalArrangement = Arrangement.spacedBy(if (narrow) 5.dp else if (compact) 6.dp else 8.dp),
            ) {
                HoldButton(if (narrow) "Kiri" else "Klik kiri", Modifier.weight(1f).fillMaxHeight(), { pad.down("left") }, { pad.up("left") }, compact = compact || narrow)
                HoldButton(if (narrow) "Kanan" else "Klik kanan", Modifier.weight(1f).fillMaxHeight(), { pad.down("right") }, { pad.up("right") }, compact = compact || narrow)
                IconBox(Icons.Default.Mic, false, Modifier.width(iconW).fillMaxHeight()) { startVoice() }
                IconBox(Icons.Default.Keyboard, false, Modifier.width(iconW).fillMaxHeight()) { kb = true }
            }
        }
    }
}

@Composable
private fun IconBox(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    active: Boolean,
    modifier: Modifier = Modifier.width(54.dp).fillMaxHeight(),
    onClick: () -> Unit,
) {
    val hf = LocalHapticFeedback.current
    Box(
        modifier.surfaceCard(18.dp, bg = if (active) Ink else Surf, showBorder = !active)
            .pointerInput(Unit) {
                detectTapGestures {
                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onClick()
                }
            },
        contentAlignment = Alignment.Center,
    ) { Icon(icon, null, tint = if (active) Bg else Ink) }
}

/** Area sentuh: geser = gerak, ketuk = klik kiri, ketuk 2 jari = klik kanan, geser 2 jari = scroll, ketuk-tahan-geser = drag. */
@Composable
private fun TouchArea(pad: PadSender, modifier: Modifier, showLabel: Boolean = true) {
    Box(
        modifier
            .surfaceCard(22.dp)
            .pointerInput(Unit) {
                val slop = viewConfiguration.touchSlop
                val moveSlop = slop * 0.55f
                var lastTapUp = 0L
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = false)
                    val t0 = SystemClock.uptimeMillis()
                    val dragCandidate = t0 - lastTapUp < 300
                    var maxPtr = 1
                    var moved = false
                    var scrolled = false
                    var dragging = false
                    var total = Offset.Zero
                    var sTotal = Offset.Zero
                    var lastT = t0
                    try {
                        while (true) {
                            val ev = awaitPointerEvent()
                            val pressed = ev.changes.filter { it.pressed }
                            if (pressed.isEmpty()) break
                            lastT = SystemClock.uptimeMillis()
                            if (pressed.size > maxPtr) maxPtr = pressed.size
                            if (pressed.size >= 2) {
                                var dx = 0f
                                var dy = 0f
                                for (p in pressed) {
                                    val d = p.positionChange()
                                    dx += d.x; dy += d.y
                                }
                                dx /= pressed.size; dy /= pressed.size
                                sTotal += Offset(dx, dy)
                                if (!scrolled && sTotal.getDistance() > slop) scrolled = true
                                if (scrolled) {
                                    pad.scroll(dx, dy)
                                    pad.flush(force = false)
                                }
                            } else if (maxPtr == 1) {
                                val d = pressed[0].positionChange()
                                total += d
                                if (!moved && total.getDistance() > moveSlop) {
                                    moved = true
                                    if (dragCandidate) {
                                        dragging = true
                                        pad.down("left")
                                    }
                                    pad.move(total.x * 0.5f, total.y * 0.5f)
                                    pad.flush(force = true)
                                } else if (moved && (d.x != 0f || d.y != 0f)) {
                                    pad.move(d.x, d.y)
                                    pad.flush(force = false)
                                }
                            }
                            ev.changes.forEach { it.consume() }
                        }
                    } finally {
                        pad.flush()
                        pad.resetStroke()
                        if (dragging) pad.up("left")
                    }
                    val dur = lastT - t0
                    if (!dragging && maxPtr == 1 && !moved && dur < 260) {
                        pad.click("left")
                        lastTapUp = SystemClock.uptimeMillis()
                    } else if (maxPtr == 2 && !scrolled && dur < 320) {
                        pad.click("right")
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        if (showLabel) {
            // Pola titik taktil minimalis (bersih tanpa teks ramai)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                repeat(3) {
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        repeat(3) {
                            Box(Modifier.size(3.5.dp).clip(CircleShape).background(Line.copy(alpha = 0.55f)))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ScrollStrip(pad: PadSender, modifier: Modifier) {
    Column(
        modifier
            .surfaceCard(18.dp)
            .pointerInput(Unit) {
                detectVerticalDragGestures(
                    onDragEnd = { pad.flush() },
                    onDragCancel = { pad.flush() },
                ) { change, dy ->
                    change.consume()
                    pad.scroll(0f, dy)
                    pad.flush(force = false)
                }
            },
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(Icons.Default.KeyboardArrowUp, null, tint = Muted)
        Icon(Icons.Default.KeyboardArrowDown, null, tint = Muted)
    }
}

@Composable
private fun HoldButton(label: String, modifier: Modifier, onDown: () -> Unit, onUp: () -> Unit, compact: Boolean = false) {
    val hf = LocalHapticFeedback.current
    var pressed by remember { mutableStateOf(false) }
    Box(
        modifier.surfaceCard(18.dp, bg = if (pressed) Ink else Surf, showBorder = !pressed)
            .pointerInput(Unit) {
                detectTapGestures(onPress = {
                    pressed = true
                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onDown()
                    try {
                        tryAwaitRelease()
                    } finally {
                        pressed = false
                        onUp()
                    }
                })
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (pressed) Bg else Ink,
            fontSize = if (compact) 12.sp else 14.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            softWrap = false,
        )
    }
}

private const val SENT = "\u200B"

/**
 * Keyboard realtime. Field berisi satu karakter "sentinel" tak terlihat supaya Backspace di field kosong
 * tetap terdeteksi. Setiap perubahan teks dihitung selisihnya (hapus N + ketik X) lalu langsung dikirim,
 * sehingga koreksi otomatis/prediksi keyboard HP tetap menghasilkan teks yang sama di PC.
 */
@OptIn(ExperimentalComposeUiApi::class)
@Composable
private fun KeyboardPanel(c: ConnectionManager, compact: Boolean = false) {
    var tf by remember { mutableStateOf(TextFieldValue(SENT, TextRange(1))) }
    var ctrl by remember { mutableStateOf(false) }
    var alt by remember { mutableStateOf(false) }
    var shift by remember { mutableStateOf(false) }
    var win by remember { mutableStateOf(false) }
    val focus = remember { FocusRequester() }
    val ime = LocalSoftwareKeyboardController.current

    LaunchedEffect(Unit) { focus.requestFocus() }
    DisposableEffect(Unit) { onDispose { ime?.hide() } }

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
        if (p == 0 && prev.length > 1 && bs > 0) bs = prev.length - 1     // sentinel bukan karakter nyata di PC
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

    val isEmptyPreview = tf.text.replace(SENT, "").isEmpty()
    Column(verticalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 7.dp)) {
        // Kotak teks selalu di paling atas agar preview ketikan selalu terlihat jelas di portrait maupun landscape
        BasicTextField(
            value = tf,
            onValueChange = { onChange(it) },
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(Surf)
                .border(1.dp, Line, RoundedCornerShape(14.dp))
                .padding(horizontal = 12.dp, vertical = if (compact) 8.dp else 11.dp)
                .focusRequester(focus),
            textStyle = TextStyle(color = Ink, fontSize = if (compact) 14.sp else 16.sp),
            cursorBrush = SolidColor(Ink),
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password, imeAction = ImeAction.Send, autoCorrectEnabled = false),
            keyboardActions = KeyboardActions(onSend = { key("Enter") }),
            decorationBox = { inner ->
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                    if (isEmptyPreview) {
                        Text("Ketik teks ke PC…", color = Muted, fontSize = if (compact) 14.sp else 15.sp, maxLines = 1)
                    }
                    inner()
                }
            },
        )
        LazyRow(horizontalArrangement = Arrangement.spacedBy(if (compact) 5.dp else 6.dp)) {
            item { Pill("Ctrl", ctrl, compact = compact) { ctrl = !ctrl } }
            item { Pill("Alt", alt, compact = compact) { alt = !alt } }
            item { Pill("Shift", shift, compact = compact) { shift = !shift } }
            item { Pill("Win", win, compact = compact) { win = !win } }
            items(listOf("Esc" to "Esc", "Tab" to "Tab", "⏎" to "Enter", "⌫" to "Backspace", "Del" to "Delete",
                "←" to "Left", "↑" to "Up", "↓" to "Down", "→" to "Right", "Home" to "Home", "End" to "End",
                "PgUp" to "PageUp", "PgDn" to "PageDown")) { (label, k) ->
                Pill(label, false, compact = compact) { key(k) }
            }
        }
    }
}
