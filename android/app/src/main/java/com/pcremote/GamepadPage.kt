package com.pcremote

import android.content.Context
import android.content.pm.ActivityInfo
import android.graphics.SurfaceTexture
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.view.Surface
import android.view.TextureView
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.FloatState
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.hypot
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sign

// Bitmask XInput standar (identik 1:1 dengan Windows GamepadManager & Xbox360Button)
private const val GP_UP = 0x0001
private const val GP_DOWN = 0x0002
private const val GP_LEFT = 0x0004
private const val GP_RIGHT = 0x0008
private const val GP_START = 0x0010
private const val GP_BACK = 0x0020
private const val GP_L3 = 0x0040
private const val GP_R3 = 0x0080
private const val GP_LB = 0x0100
private const val GP_RB = 0x0200
private const val GP_GUIDE = 0x0400
private const val GP_A = 0x1000
private const val GP_B = 0x2000
private const val GP_X = 0x4000
private const val GP_Y = 0x8000

private val XboxA = Color(0xFF30D158)
private val XboxB = Color(0xFFFF453A)
private val XboxX = Color(0xFF0A84FF)
private val XboxY = Color(0xFFFFD60A)
private val AmberWarn = Color(0xFFFF9F0A)

/** Pengelola state gamepad bebas-alokasi & bebas tabrakan hash dengan pengiriman UDP instan + keepalive ringan. */
private class GamepadStateHolder(private val conn: ConnectionManager) {
    private val lock = Object()
    private var buttons = 0
    private var lx = 0
    private var ly = 0
    private var rx = 0
    private var ry = 0
    private var lt = 0
    private var rt = 0
    private var ltLocked = false
    private var rtLocked = false

    private var hasSent = false
    private var lastButtons = 0
    private var lastLx = 0
    private var lastLy = 0
    private var lastRx = 0
    private var lastRy = 0
    private var lastLt = 0
    private var lastRt = 0

    fun setBit(mask: Int, down: Boolean) {
        synchronized(lock) {
            buttons = if (down) (buttons or mask) else (buttons and mask.inv())
            flushLocked(force = false)
        }
    }

    fun setDpadMask(dpadBits: Int) {
        val clear = (GP_UP or GP_DOWN or GP_LEFT or GP_RIGHT).inv()
        synchronized(lock) {
            buttons = (buttons and clear) or (dpadBits and (GP_UP or GP_DOWN or GP_LEFT or GP_RIGHT))
            flushLocked(force = false)
        }
    }

    fun setLeftStick(x: Float, y: Float) {
        synchronized(lock) {
            lx = (x.coerceIn(-1f, 1f) * 32767f).roundToInt()
            ly = (y.coerceIn(-1f, 1f) * 32767f).roundToInt()
            flushLocked(force = false)
        }
    }

    fun setLeftX(x: Float) {
        synchronized(lock) {
            lx = (x.coerceIn(-1f, 1f) * 32767f).roundToInt()
            flushLocked(force = false)
        }
    }

    fun setRightStick(x: Float, y: Float) {
        synchronized(lock) {
            rx = (x.coerceIn(-1f, 1f) * 32767f).roundToInt()
            ry = (y.coerceIn(-1f, 1f) * 32767f).roundToInt()
            flushLocked(force = false)
        }
    }

    fun setLeftTrigger(v: Float) {
        synchronized(lock) {
            val raw = (v.coerceIn(0f, 1f) * 255f).roundToInt()
            lt = if (ltLocked) 255 else raw
            flushLocked(force = false)
        }
    }

    fun setRightTrigger(v: Float) {
        synchronized(lock) {
            val raw = (v.coerceIn(0f, 1f) * 255f).roundToInt()
            rt = if (rtLocked) 255 else raw
            flushLocked(force = false)
        }
    }

    fun setTriggerLocks(left: Boolean, right: Boolean) {
        synchronized(lock) {
            ltLocked = left
            rtLocked = right
            lt = if (left) 255 else 0
            rt = if (right) 255 else 0
            flushLocked(force = true)
        }
    }

    fun resetAll() {
        synchronized(lock) {
            buttons = 0; lx = 0; ly = 0; rx = 0; ry = 0
            lt = 0; rt = 0; ltLocked = false; rtLocked = false
            flushLocked(force = true)
        }
    }

    fun keepaliveTick() {
        synchronized(lock) {
            if (buttons != 0 || lx != 0 || ly != 0 || rx != 0 || ry != 0 || lt != 0 || rt != 0) {
                flushLocked(force = true)
            }
        }
    }

    private fun flushLocked(force: Boolean) {
        if (!force && hasSent &&
            buttons == lastButtons && lx == lastLx && ly == lastLy &&
            rx == lastRx && ry == lastRy && lt == lastLt && rt == lastRt
        ) return
        hasSent = true
        lastButtons = buttons
        lastLx = lx
        lastLy = ly
        lastRx = rx
        lastRy = ry
        lastLt = lt
        lastRt = rt
        conn.sendGamepadState(buttons, lx, ly, rx, ry, lt, rt)
    }
}

/**
 * Mode Gamepad Fullscreen Landscape (v26.0):
 * - Controller Xbox 360 (ViGEmBus + XInput) asli + umpan balik getar (Rumble) real-time, dengan opsi pindah cepat ke mode KB/Mouse.
 * - Tata letak asimetris ergonomis ala controller Xbox asli khusus HP: Analog Kiri & ABXY lebih atas, D-Pad lebih ke kiri bawah, Analog Kanan lebih ke kanan bawah.
 * - Multi-touch penuh independen (4-5 jari serentak), ukuran responsif proporsional, preferensi kamera/getar/preset tersimpan otomatis.
 */
@Composable
fun GamepadPage(onExit: () -> Unit) {
    val ctx = LocalContext.current
    val hf = LocalHapticFeedback.current
    val connState by Core.conn.state.collectAsStateWithLifecycle()
    val gpStatus by Core.conn.gamepadStatus.collectAsStateWithLifecycle()
    val keepAlive by Core.conn.gamepadKeepAlive.collectAsStateWithLifecycle()

    val state = remember { GamepadStateHolder(Core.conn) }
    var prefsReady by remember { mutableStateOf(false) }
    var preset by remember { mutableIntStateOf(0) } // 0 = Xbox, 1 = Retro, 2 = Racing
    var preferXbox by remember { mutableStateOf(true) }
    var openNonce by remember { mutableIntStateOf(0) }
    var kbRmbLook by remember { mutableStateOf(true) } // Default ON untuk mode KB/Mouse agar kamera Roblox 3rd-person langsung jalan
    var camSensPreset by remember { mutableIntStateOf(1) } // 0 = Halus, 1 = Normal, 2 = Cepat
    var invertY by remember { mutableStateOf(false) }
    var showOptions by remember { mutableStateOf(false) }
    var gyroSteer by remember { mutableStateOf(true) }
    val gyroAngleState = remember { mutableFloatStateOf(0f) }
    var rumbleOn by remember { mutableStateOf(true) }
    var ltLock by remember { mutableStateOf(false) }
    var rtLock by remember { mutableStateOf(false) }

    fun savePrefs(
        p: Int = preset,
        cs: Int = camSensPreset,
        inv: Boolean = invertY,
        rmb: Boolean = rumbleOn,
        kbR: Boolean = kbRmbLook,
    ) {
        Core.scope.launch { Core.store.setGamepadPrefs(p, cs, inv, rmb, kbR) }
    }

    LaunchedEffect(Unit) {
        val saved = Core.store.gamepadPrefs.first()
        preset = saved.preset
        camSensPreset = saved.camSens
        invertY = saved.invertY
        rumbleOn = saved.rumble
        kbRmbLook = saved.kbRmb
        prefsReady = true
    }

    val screenWasOnBefore = remember { Core.conn.screenStream.value }
    var overlayScreen by remember { mutableStateOf(false) }
    val latestKeepAlive = rememberUpdatedState(keepAlive)
    val latestOverlay = rememberUpdatedState(overlayScreen)
    var leftViaButton by remember { mutableStateOf(false) }

    fun leave() {
        leftViaButton = true
        state.resetAll()
        if (overlayScreen && !screenWasOnBefore) {
            Core.conn.setScreenStream(false)
        }
        if (!keepAlive) {
            Core.conn.closeGamepad()
        } else {
            Core.toasts.tryEmit("Xbox 360 stays connected in background")
        }
        onExit()
    }

    BackHandler {
        if (showOptions) showOptions = false
        else leave()
    }

    // Kunci Landscape selama bermain & lepaskan otomatis saat keluar (system bar imersif dikelola terpusat oleh App.kt)
    DisposableEffect(ctx) {
        val act = ctx.findActivity()
        val prevOrient = act?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        act?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        onDispose {
            state.resetAll()
            if (!leftViaButton) {
                if (latestOverlay.value && !screenWasOnBefore) {
                    Core.conn.setScreenStream(false)
                }
                if (!latestKeepAlive.value) {
                    Core.conn.closeGamepad()
                }
            }
            act?.requestedOrientation = prevOrient
        }
    }

    // Buka / sinkronkan controller virtual di Windows saat masuk, ganti mode, atau saat koneksi pulih
    LaunchedEffect(connState, preferXbox, openNonce, prefsReady) {
        if (prefsReady && connState is Conn.Online) {
            Core.conn.openGamepad(preferXbox = preferXbox, kbRmb = kbRmbLook)
        }
    }

    // Keepalive ringan 10 Hz hanya saat tombol/stick sedang ditahan (mencegah timeout watchdog 2.5 dtk)
    LaunchedEffect(Unit) {
        while (true) {
            delay(100L)
            state.keepaliveTick()
        }
    }

    // Reset netral saat ganti preset (skip saat pertama kali masuk agar tidak spam sebelum gamepad.open selesai)
    var prevPreset by remember { mutableIntStateOf(0) }
    LaunchedEffect(preset) {
        if (preset != prevPreset) {
            prevPreset = preset
            ltLock = false
            rtLock = false
            gyroAngleState.floatValue = 0f
            state.resetAll()
        }
    }

    // Real PC Game Rumble -> Android Vibrator
    val vibrator = remember(ctx) {
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                ctx.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            }
        }.getOrNull()
    }
    DisposableEffect(vibrator) {
        onDispose { runCatching { vibrator?.cancel() } }
    }
    LaunchedEffect(vibrator, rumbleOn) {
        Core.conn.gamepadRumble.collect { (lo, hi) ->
            if (!rumbleOn || vibrator == null || !vibrator.hasVibrator()) return@collect
            val strength = maxOf(lo, (hi * 0.72f).roundToInt()).coerceIn(0, 255)
            runCatching {
                if (strength < 12) {
                    vibrator.cancel()
                } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    vibrator.vibrate(VibrationEffect.createOneShot(180L, strength))
                } else {
                    @Suppress("DEPRECATION")
                    vibrator.vibrate(140L)
                }
            }
        }
    }

    // Sensor kemiringan (Gyro Setir) aktif HANYA di preset Racing + Gyro ON (0% baterai saat tidak dipakai)
    DisposableEffect(ctx, preset, gyroSteer) {
        if (preset != 2 || !gyroSteer) {
            onDispose {}
        } else {
            val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            val sensor = sm?.getDefaultSensor(Sensor.TYPE_GRAVITY)
                ?: sm?.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
            var filtered = 0f
            val listener = object : SensorEventListener {
                override fun onSensorChanged(ev: SensorEvent) {
                    val gy = ev.values[1]
                    val rot = runCatching {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) ctx.display?.rotation
                        else @Suppress("DEPRECATION") (ctx.getSystemService(Context.WINDOW_SERVICE) as? WindowManager)?.defaultDisplay?.rotation
                    }.getOrNull() ?: Surface.ROTATION_90
                    val signedGy = if (rot == Surface.ROTATION_270) -gy else gy
                    val tiltRad = asin((signedGy / 9.81f).coerceIn(-1f, 1f))
                    val maxAngle = 0.72f
                    val raw = (tiltRad / maxAngle).coerceIn(-1f, 1f)
                    val dead = 0.08f
                    val shaped = if (abs(raw) < dead) 0f else sign(raw) * ((abs(raw) - dead) / (1f - dead))
                    filtered = filtered * 0.55f + shaped * 0.45f
                    gyroAngleState.floatValue = filtered
                    state.setLeftX(filtered)
                }
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
            }
            if (sm != null && sensor != null) {
                sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME)
            }
            onDispose {
                sm?.unregisterListener(listener)
                gyroAngleState.floatValue = 0f
                state.setLeftX(0f)
            }
        }
    }

    val ctrlAlpha = if (overlayScreen) 0.65f else 1f
    val camScale = when (camSensPreset) {
        0 -> 0.75f
        2 -> 1.35f
        else -> 1.0f
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        if (overlayScreen) {
            GamepadScreenBackdrop(Modifier.fillMaxSize())
            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.22f)))
        }

        // Lapisan kontrol utama (hormat area kamera/cutout)
        BoxWithConstraints(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.displayCutout)
                .padding(horizontal = 12.dp, vertical = 8.dp),
        ) {
            // Tunggu transisi rotasi Portrait -> Landscape selesai (~120 ms) agar stick/D-pad TIDAK PERNAH terukur 0 px!
            if (maxWidth < maxHeight) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(color = Accent, strokeWidth = 2.5.dp, modifier = Modifier.size(26.dp))
                        Text("Preparing Gamepad Mode…", color = Muted, fontSize = 13.sp)
                    }
                }
                return@BoxWithConstraints
            }

            // Skala proporsional dijamin muat lega di semua lebar/tinggi layar landscape tanpa pernah memotong atau menumpuk kontrol!
            val baseScale = minOf(maxWidth.value / 780f, maxHeight.value / 370f).coerceIn(0.72f, 1.08f)
            // Tombol bahu & trigger (LT/LB/RB/RT) besar & ergonomis di bagian atas
            val triggerW = (118f * baseScale).dp.coerceIn(92.dp, 132.dp)
            val triggerH = (52f * baseScale).dp.coerceIn(44.dp, 58.dp)
            val bumperW = (94f * baseScale).dp.coerceIn(74.dp, 106.dp)
            val bumperH = (48f * baseScale).dp.coerceIn(40.dp, 54.dp)
            val singleShoulderW = (126f * baseScale).dp.coerceIn(98.dp, 140.dp)

            val availH = (maxHeight - triggerH - 6.dp).coerceAtLeast(208.dp)
            val scaleF = minOf(maxWidth.value / 780f, availH.value / 304f).coerceIn(0.68f, 1.08f)
            val stickSize = (138f * scaleF).dp
            val rightStickSize = (134f * scaleF).dp
            val dpadSize = (124f * scaleF).dp
            val abxySize = (144f * scaleF).dp
            val clickStickW = (46f * scaleF).dp.coerceIn(40.dp, 52.dp)
            val clickStickH = (28f * scaleF).dp.coerceIn(24.dp, 30.dp)
            val centerBtnW = (52f * scaleF).dp.coerceIn(44.dp, 58.dp)

            val isXboxLive = gpStatus.active && gpStatus.mode == "xbox"
            val dotColor = when {
                connState !is Conn.Online -> Danger
                isXboxLive -> Good
                gpStatus.active -> AmberWarn
                else -> Muted
            }
            val modeText = when {
                connState !is Conn.Online -> "Offline"
                isXboxLive -> if (gpStatus.slot >= 0) "Xbox #${gpStatus.slot + 1}" else "Xbox 360"
                gpStatus.active -> "KB/Mouse"
                else -> "Ready…"
            }

            // Scrim halus di belakang menu pengaturan saat dibuka: ketuk area kosong langsung menutup menu
            if (showOptions) {
                Box(
                    Modifier
                        .fillMaxSize()
                        .zIndex(9f)
                        .background(Color.Black.copy(alpha = 0.35f))
                        .clickable { showOptions = false },
                )
            }

            // ---- Baris atas super bersih: LT/LB besar · Pil status mungil (ketuk untuk buka/sembunyikan setting) · RB/RT besar ----
            Column(
                Modifier
                    .align(Alignment.TopCenter)
                    .zIndex(10f)
                    .fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    // Bahu Kiri (LT & LB besar)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.alpha(ctrlAlpha),
                    ) {
                        if (preset == 0) {
                            GpShoulderButton(
                                label = "LT",
                                width = triggerW,
                                height = triggerH,
                                fontSize = 16f,
                                primary = true,
                                locked = ltLock,
                                onStateChange = { d ->
                                    if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    state.setLeftTrigger(if (d) 1f else 0f)
                                },
                            )
                            GpShoulderButton(
                                label = "LB",
                                width = bumperW,
                                height = bumperH,
                                fontSize = 14.5f,
                                primary = false,
                                onStateChange = { d ->
                                    if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    state.setBit(GP_LB, d)
                                },
                            )
                        } else {
                            GpShoulderButton(
                                label = if (preset == 2) "Gear -" else "LB",
                                width = singleShoulderW,
                                height = triggerH,
                                fontSize = 15.5f,
                                primary = true,
                                onStateChange = { d ->
                                    if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    state.setBit(GP_LB, d)
                                },
                            )
                        }
                    }

                    // Pil Tengah Minimalis (tersembunyi rapi; 1 ketuk untuk tampilkan/sembunyikan pengaturan Gamepad)
                    Row(
                        Modifier
                            .padding(horizontal = 6.dp, vertical = 4.dp)
                            .height(34.dp)
                            .clip(CircleShape)
                            .background(if (showOptions) Accent else Surf.copy(alpha = 0.88f))
                            .border(1.dp, if (showOptions) AccentTint else Line.copy(alpha = 0.7f), CircleShape)
                            .clickable {
                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                showOptions = !showOptions
                            }
                            .padding(horizontal = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(dotColor))
                        Text(
                            modeText,
                            color = Ink,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                        Icon(
                            if (showOptions) Icons.Default.KeyboardArrowUp else Icons.Default.Tune,
                            contentDescription = if (showOptions) "Hide settings" else "Gamepad Settings",
                            tint = Ink.copy(alpha = 0.9f),
                            modifier = Modifier.size(14.dp),
                        )
                    }

                    // Bahu Kanan (RB & RT besar)
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.alpha(ctrlAlpha),
                    ) {
                        if (preset == 0) {
                            GpShoulderButton(
                                label = "RB",
                                width = bumperW,
                                height = bumperH,
                                fontSize = 14.5f,
                                primary = false,
                                onStateChange = { d ->
                                    if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    state.setBit(GP_RB, d)
                                },
                            )
                            GpShoulderButton(
                                label = "RT",
                                width = triggerW,
                                height = triggerH,
                                fontSize = 16f,
                                primary = true,
                                locked = rtLock,
                                onStateChange = { d ->
                                    if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    state.setRightTrigger(if (d) 1f else 0f)
                                },
                            )
                        } else {
                            GpShoulderButton(
                                label = if (preset == 2) "Gear +" else "RB",
                                width = singleShoulderW,
                                height = triggerH,
                                fontSize = 15.5f,
                                primary = true,
                                onStateChange = { d ->
                                    if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    state.setBit(GP_RB, d)
                                },
                            )
                        }
                    }
                }

                // Panel Pengaturan Gamepad Tersembunyi (muncul rapi 2 baris saat pil tengah diketuk)
                AnimatedVisibility(visible = showOptions, enter = fadeIn(), exit = fadeOut()) {
                    Column(
                        Modifier
                            .clip(RoundedCornerShape(18.dp))
                            .background(Surf.copy(alpha = 0.97f))
                            .border(1.dp, Line, RoundedCornerShape(18.dp))
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(7.dp),
                    ) {
                        // Baris 1: Preset · Layar · Getar · Kunci LT/RT · Keluar
                        Row(
                            Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            listOf("Xbox", "Retro", "Racing").forEachIndexed { idx, name ->
                                GpOptionChip(label = name, active = preset == idx) {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    preset = idx
                                    savePrefs(p = idx)
                                }
                            }
                            if (preset == 2) {
                                GpOptionChip(label = "Gyro Steer", active = gyroSteer) {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    gyroSteer = !gyroSteer
                                    state.setLeftStick(0f, 0f)
                                }
                            }
                            Box(Modifier.width(1.dp).height(18.dp).background(Line))
                            GpOptionChip(label = "Screen", active = overlayScreen) {
                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                val next = !overlayScreen
                                overlayScreen = next
                                if (next) Core.conn.setScreenStream(true)
                                else if (!screenWasOnBefore) Core.conn.setScreenStream(false)
                            }
                            GpOptionChip(label = "Rumble", active = rumbleOn) {
                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                val next = !rumbleOn
                                rumbleOn = next
                                if (!next) runCatching { vibrator?.cancel() }
                                savePrefs(rmb = next)
                            }
                            if (preset == 0) {
                                GpOptionChip(label = "Lock LT", active = ltLock) {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    ltLock = !ltLock
                                    state.setTriggerLocks(ltLock, rtLock)
                                }
                                GpOptionChip(label = "Lock RT", active = rtLock) {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    rtLock = !rtLock
                                    state.setTriggerLocks(ltLock, rtLock)
                                }
                            }
                            Box(Modifier.width(1.dp).height(18.dp).background(Line))
                            Box(
                                Modifier
                                    .height(28.dp)
                                    .clip(RoundedCornerShape(9.dp))
                                    .background(Surf2)
                                    .clickable {
                                        hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        leave()
                                    }
                                    .padding(horizontal = 10.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text("Exit", color = Danger, fontSize = 11.5.sp, fontWeight = FontWeight.Bold)
                            }
                        }

                        // Baris 2: Mode Xbox/KB · Sensitivitas Kamera · Invert Y · Tahan Xbox / Kamera RMB
                        Row(
                            Modifier.horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            GpOptionChip(label = "Xbox 360", active = isXboxLive, activeColor = Good) {
                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                preferXbox = true
                                openNonce++
                            }
                            GpOptionChip(label = "KB/Mouse", active = gpStatus.active && !isXboxLive, activeColor = AmberWarn) {
                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                preferXbox = false
                                openNonce++
                            }
                            Box(Modifier.width(1.dp).height(18.dp).background(Line))
                            Text("Camera:", color = Muted, fontSize = 11.sp, fontWeight = FontWeight.Medium)
                            listOf("Smooth", "Normal", "Fast").forEachIndexed { idx, lbl ->
                                GpOptionChip(label = lbl, active = camSensPreset == idx) {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    camSensPreset = idx
                                    savePrefs(cs = idx)
                                }
                            }
                            GpOptionChip(label = "Invert Y", active = invertY) {
                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                val next = !invertY
                                invertY = next
                                savePrefs(inv = next)
                            }
                            Box(Modifier.width(1.dp).height(18.dp).background(Line))
                            if (isXboxLive) {
                                GpOptionChip(label = "Keep Xbox", active = keepAlive) {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    val next = !keepAlive
                                    Core.conn.gamepadKeepAlive.value = next
                                    Core.toasts.tryEmit(
                                        if (next) "Xbox 360 stays connected after leaving Gamepad Mode"
                                        else "Xbox 360 will disconnect after leaving Gamepad Mode"
                                    )
                                }
                            } else {
                                GpOptionChip(label = "RMB Look", active = kbRmbLook) {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    val next = !kbRmbLook
                                    kbRmbLook = next
                                    Core.conn.configGamepad(kbRmb = next)
                                    savePrefs(kbR = next)
                                }
                            }
                        }
                    }
                }
            }

            val shoulderH = triggerH

            // ---- Area Kontrol Bawah sesuai Preset ----
            when (preset) {
                0 -> {
                    // XBOX PENUH — Tata letak asimetris ergonomis ala Xbox asli khusus HP:
                    // • Sisi Kiri: Analog Kiri (L) lebih ke atas + D-Pad (Arrow) lebih ke kiri bawah + L3 rapi di pojok kiri bawah.
                    // • Sisi Kanan: ABXY lebih ke atas + Analog Kanan (R) lebih ke kanan bawah + R3 rapi di pojok kanan bawah.
                    // • Tengah Bawah: BACK · Guide · START lega tanpa tabrakan.
                    Box(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .fillMaxHeight()
                            .padding(top = shoulderH + 4.dp)
                            .alpha(ctrlAlpha),
                    ) {
                        // Sisi Kiri Atas: Floating Left Analog Stick (sedikit turun & sedikit ke kanan untuk ergonomi jempol HP)
                        Box(
                            Modifier
                                .align(Alignment.TopStart)
                                .padding(start = (28f * scaleF).dp, top = (18f * scaleF).dp),
                        ) {
                            GpAnalogStick(
                                label = "L",
                                size = stickSize,
                                antiDeadzone = 0.12f,
                                curveExp = 1.15f,
                                onMove = { x, y -> state.setLeftStick(x, y) },
                            )
                        }

                        // Sisi Kiri Bawah-Luar: L3 rapi di bawah stick kiri
                        Box(
                            Modifier
                                .align(Alignment.BottomStart)
                                .padding(start = (24f * scaleF).dp, bottom = (12f * scaleF).dp),
                        ) {
                            GpHoldButton("L3", width = clickStickW, height = clickStickH, fontSize = 11f, onStateChange = { d ->
                                if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                state.setBit(GP_L3, d)
                            })
                        }

                        // Sisi Kiri Bawah-Dalam (dibesarkan sedikit & naik sedikit agar nyaman dijangkau ibu jari kiri): D-Pad 8-arah
                        Box(
                            Modifier
                                .align(Alignment.BottomStart)
                                .padding(start = (96f * scaleF).dp, bottom = (16f * scaleF).dp),
                        ) {
                            GpDpad(size = dpadSize, onChange = { mask -> state.setDpadMask(mask) })
                        }

                        // Tengah Bawah: BACK · Guide · START
                        Row(
                            Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            GpHoldButton("BACK", width = centerBtnW, height = 32.dp, fontSize = 10f, onStateChange = { d ->
                                if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                state.setBit(GP_BACK, d)
                            })
                            GpCenterIconButton(onStateChange = { d ->
                                if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                state.setBit(GP_GUIDE, d)
                            })
                            GpHoldButton("START", width = centerBtnW + 2.dp, height = 32.dp, fontSize = 10f, onStateChange = { d ->
                                if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                state.setBit(GP_START, d)
                            })
                        }

                        // Sisi Kanan Atas: ABXY Diamond (geser ke kiri sedikit agar lebih nyaman dijangkau ibu jari kanan)
                        Box(
                            Modifier
                                .align(Alignment.TopEnd)
                                .padding(end = (46f * scaleF).dp, top = (16f * scaleF).dp),
                        ) {
                            GpAbxyCluster(
                                size = abxySize,
                                onButton = { bit, d ->
                                    if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    state.setBit(bit, d)
                                },
                            )
                        }

                        // Sisi Kanan Bawah-Luar: R3 simetris dengan L3 di bawah ABXY
                        Box(
                            Modifier
                                .align(Alignment.BottomEnd)
                                .padding(end = (24f * scaleF).dp, bottom = (12f * scaleF).dp),
                        ) {
                            GpHoldButton("R3", width = clickStickW, height = clickStickH, fontSize = 11f, onStateChange = { d ->
                                if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                state.setBit(GP_R3, d)
                            })
                        }

                        // Sisi Kanan Bawah (sedikit ke kiri selaras ABXY sehingga ibu jari kanan nyaman menggeser kamera): Right Analog Stick
                        Box(
                            Modifier
                                .align(Alignment.BottomEnd)
                                .padding(end = (94f * scaleF).dp, bottom = (2f * scaleF).dp),
                        ) {
                            GpAnalogStick(
                                label = "R",
                                size = rightStickSize,
                                antiDeadzone = 0.16f, // Menembus deadzone bawaan Roblox (~20%) secara halus tanpa tersendat
                                curveExp = 1.25f,
                                gain = camScale,
                                invertY = invertY,
                                onMove = { x, y -> state.setRightStick(x, y) },
                            )
                        }
                    }
                }

                1 -> {
                    // RETRO / SIMPEL (D-Pad besar + ABXY besar)
                    val bigSize = (176f * scaleF).dp.coerceIn(144.dp, 192.dp)
                    Row(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .fillMaxHeight()
                            .padding(top = shoulderH + 14.dp, start = 18.dp, end = 18.dp, bottom = 14.dp)
                            .alpha(ctrlAlpha),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        GpDpad(size = bigSize, onChange = { mask -> state.setDpadMask(mask) })
                        Column(
                            Modifier.align(Alignment.Bottom),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                GpHoldButton("SELECT", width = 76.dp, height = 38.dp, fontSize = 11.5f, onStateChange = { d ->
                                    if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    state.setBit(GP_BACK, d)
                                })
                                GpHoldButton("START", width = 76.dp, height = 38.dp, fontSize = 11.5f, onStateChange = { d ->
                                    if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    state.setBit(GP_START, d)
                                })
                            }
                        }
                        GpAbxyCluster(
                            size = bigSize,
                            onButton = { bit, d ->
                                if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                state.setBit(bit, d)
                            },
                        )
                    }
                }

                else -> {
                    // RACING (Ergonomi pro ala CarX Drift / Real Racing 3 / GRID Autosport):
                    // • Gyro OFF (Joystick): Kiri 100% khusus STEER Joystick besar agar jempol kiri bebas mengarahkan & counter-steer;
                    //   Kanan = klaster pedal mobil asli (BRAKE LT kiri + GAS RT kanan) + E-Brake (A) & Nitro (X) tepat di atasnya
                    //   sehingga rem/drift + setir bersamaan berjalan mulus tanpa tabrakan jari!
                    // • Gyro ON (Tilt Steer): Kiri = BRAKE (LT) besar + E-Brake (A); Kanan = Nitro (X) + GAS (RT) besar;
                    //   Tengah = Indikator Kemudi Gyro (Canvas zero-recomposition) + BACK · CAM (Y) · START.
                    val ebrakeSz = (64f * scaleF).dp.coerceIn(52.dp, 68.dp)
                    val nitroSz = (54f * scaleF).dp.coerceIn(46.dp, 60.dp)
                    val utilBtnW = (54f * scaleF).dp.coerceIn(46.dp, 62.dp)
                    val utilBtnH = (34f * scaleF).dp.coerceIn(30.dp, 38.dp)
                    val pedalGap = (10f * scaleF).dp.coerceIn(8.dp, 12.dp)
                    val rowGap = (10f * scaleF).dp.coerceIn(7.dp, 12.dp)

                    Box(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .fillMaxHeight()
                            .padding(top = shoulderH + 6.dp)
                            .alpha(ctrlAlpha),
                    ) {
                        if (!gyroSteer) {
                            // ---- Mode Joystick (Gyro OFF) ----
                            val steerSize = (168f * scaleF).dp.coerceIn(132.dp, (availH - 22.dp).coerceAtMost(182.dp))
                            val maxRightPedalH = (availH - ebrakeSz - rowGap - 20.dp).coerceIn(116.dp, 184.dp)
                            val gasH = (172f * scaleF).dp.coerceIn(120.dp, maxRightPedalH)
                            val brakeH = (gasH * 0.88f).coerceAtLeast(108.dp)
                            val gasW = (100f * scaleF).dp.coerceIn(80.dp, 112.dp)
                            val brakeW = (90f * scaleF).dp.coerceIn(74.dp, 102.dp)

                            // Sisi Kiri Bawah: Dedicated Floating Steering Joystick (100% bebas untuk jempol kiri)
                            Box(
                                Modifier
                                    .align(Alignment.BottomStart)
                                    .padding(start = (18f * scaleF).dp, bottom = (10f * scaleF).dp),
                            ) {
                                GpAnalogStick(
                                    label = "STEER",
                                    size = steerSize,
                                    antiDeadzone = 0.06f,
                                    curveExp = 1.15f,
                                    onMove = { x, y -> state.setLeftStick(x, y) },
                                )
                            }

                            // Sisi Kanan Bawah: Klaster Pedal Mobil Asli (BRAKE kiri, GAS kanan) + Drift Arc (Nitro & E-Brake)
                            Row(
                                Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(end = (10f * scaleF).dp, bottom = (8f * scaleF).dp),
                                verticalAlignment = Alignment.Bottom,
                                horizontalArrangement = Arrangement.spacedBy(pedalGap),
                            ) {
                                // Kolom Kiri-Kanan: Nitro (X) di atas + Pedal BRAKE (LT) di bawah
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(rowGap),
                                ) {
                                    GpColorCircleButton("X", "Nitro", XboxX, nitroSz) { d ->
                                        if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        state.setBit(GP_X, d)
                                    }
                                    GpAnalogPedal(
                                        label = "BRAKE",
                                        sub = "LT",
                                        fillColor = XboxB,
                                        width = brakeW,
                                        height = brakeH,
                                        onValue = { v -> state.setLeftTrigger(v) },
                                    )
                                }
                                // Kolom Kanan-Luar: E-Brake / Drift (A) di busur jempol kanan atas + Pedal GAS (RT) utama
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(rowGap),
                                ) {
                                    GpColorCircleButton("A", "Drift", XboxA, ebrakeSz) { d ->
                                        if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        state.setBit(GP_A, d)
                                    }
                                    GpAnalogPedal(
                                        label = "GAS",
                                        sub = "RT",
                                        fillColor = XboxA,
                                        width = gasW,
                                        height = gasH,
                                        onValue = { v -> state.setRightTrigger(v) },
                                    )
                                }
                            }
                        } else {
                            // ---- Mode Gyro Steer (Tilt-to-Steer, seimbang kiri-kanan) ----
                            val maxGyroPedalH = (availH - 22.dp).coerceIn(140.dp, 214.dp)
                            val gasH = (200f * scaleF).dp.coerceIn(146.dp, maxGyroPedalH)
                            val brakeH = (188f * scaleF).dp.coerceIn(138.dp, maxGyroPedalH)
                            val pedalW = (102f * scaleF).dp.coerceIn(80.dp, 114.dp)

                            // Kiri: Pedal BRAKE (LT) utama + E-Brake / Drift (A) tepat di sisi dalam jempol kiri
                            Row(
                                Modifier
                                    .align(Alignment.BottomStart)
                                    .padding(start = (10f * scaleF).dp, bottom = (8f * scaleF).dp),
                                verticalAlignment = Alignment.Bottom,
                                horizontalArrangement = Arrangement.spacedBy(pedalGap),
                            ) {
                                GpAnalogPedal(
                                    label = "BRAKE",
                                    sub = "LT",
                                    fillColor = XboxB,
                                    width = pedalW,
                                    height = brakeH,
                                    onValue = { v -> state.setLeftTrigger(v) },
                                )
                                Box(Modifier.padding(bottom = (10f * scaleF).dp)) {
                                    GpColorCircleButton("A", "Drift", XboxA, ebrakeSz) { d ->
                                        if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        state.setBit(GP_A, d)
                                    }
                                }
                            }

                            // Tengah Atas: Indikator sudut kemudi Gyro (zero-recomposition Canvas)
                            Box(
                                Modifier
                                    .align(Alignment.TopCenter)
                                    .padding(top = (14f * scaleF).dp),
                            ) {
                                GpSteeringIndicator(
                                    normProvider = { gyroAngleState.floatValue },
                                    width = (204f * scaleF).dp.coerceIn(148.dp, 224.dp),
                                )
                            }

                            // Kanan: Nitro (X) di sisi dalam jempol kanan + Pedal GAS (RT) utama
                            Row(
                                Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(end = (10f * scaleF).dp, bottom = (8f * scaleF).dp),
                                verticalAlignment = Alignment.Bottom,
                                horizontalArrangement = Arrangement.spacedBy(pedalGap),
                            ) {
                                Box(Modifier.padding(bottom = (10f * scaleF).dp)) {
                                    GpColorCircleButton("X", "Nitro", XboxX, nitroSz) { d ->
                                        if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        state.setBit(GP_X, d)
                                    }
                                }
                                GpAnalogPedal(
                                    label = "GAS",
                                    sub = "RT",
                                    fillColor = XboxA,
                                    width = pedalW,
                                    height = gasH,
                                    onValue = { v -> state.setRightTrigger(v) },
                                )
                            }
                        }

                        // Tengah Bawah (bersih di kedua mode): BACK · CAM (Y) · START
                        Row(
                            Modifier
                                .align(Alignment.BottomCenter)
                                .padding(bottom = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(7.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            GpHoldButton("BACK", width = utilBtnW, height = utilBtnH, fontSize = 10.5f, onStateChange = { d ->
                                if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                state.setBit(GP_BACK, d)
                            })
                            GpHoldButton("CAM", width = utilBtnW + 4.dp, height = utilBtnH, fontSize = 10.5f, onStateChange = { d ->
                                if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                state.setBit(GP_Y, d)
                            })
                            GpHoldButton("START", width = utilBtnW + 2.dp, height = utilBtnH, fontSize = 10.5f, onStateChange = { d ->
                                if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                state.setBit(GP_START, d)
                            })
                        }
                    }
                }
            }
        }
    }
}

/** Tombol bahu/trigger besar & ergonomis (LT/RT/LB/RB) dengan indikator kunci opsional di dalam tombol. */
@Composable
private fun GpShoulderButton(
    label: String,
    width: Dp,
    height: Dp,
    fontSize: Float = 15.5f,
    primary: Boolean = true,
    locked: Boolean = false,
    onStateChange: (Boolean) -> Unit,
) {
    var pressed by remember { mutableStateOf(false) }
    val latestChange = rememberUpdatedState(onStateChange)
    val lit = pressed || locked
    val shape = RoundedCornerShape(if (primary) 18.dp else 15.dp)
    Box(
        Modifier
            .width(width)
            .height(height)
            .clip(shape)
            .background(if (lit) Accent else if (primary) Surf2 else Surf)
            .border(
                width = if (lit) 2.dp else 1.5.dp,
                color = if (lit) AccentTint else if (primary) Line.copy(alpha = 0.95f) else Line.copy(alpha = 0.75f),
                shape = shape,
            )
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val pid = down.id
                    pressed = true
                    latestChange.value(true)
                    down.consume()
                    try {
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == pid } ?: break
                            if (!ch.pressed) { ch.consume(); break }
                        }
                    } finally {
                        pressed = false
                        latestChange.value(false)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Text(label, color = Ink, fontSize = fontSize.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
            if (locked) {
                Icon(Icons.Default.Lock, "Locked", tint = Ink, modifier = Modifier.size(13.dp))
            }
        }
    }
}

@Composable
private fun GpOptionChip(
    label: String,
    active: Boolean,
    activeColor: Color = Accent,
    onClick: () -> Unit,
) {
    Box(
        Modifier
            .height(28.dp)
            .clip(RoundedCornerShape(9.dp))
            .background(if (active) activeColor else Surf2)
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (active && (activeColor == Good || activeColor == AmberWarn)) Color.Black else Ink,
            fontSize = 11.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
        )
    }
}

/** Latar layar PC non-interaktif untuk mode Remote Play di belakang kontrol Gamepad. */
@Composable
private fun GamepadScreenBackdrop(modifier: Modifier = Modifier) {
    val frame by Core.conn.screenFrame.collectAsStateWithLifecycle()
    val isH264 by Core.conn.screenIsH264.collectAsStateWithLifecycle()
    val videoSize by Core.conn.screenVideoSize.collectAsStateWithLifecycle()
    val aspect = remember(isH264, videoSize, frame?.width, frame?.height) {
        val w = if (isH264) videoSize.first else (frame?.width ?: 0)
        val h = if (isH264) videoSize.second else (frame?.height ?: 0)
        if (w > 0 && h > 0) (w.toFloat() / h.toFloat()).coerceIn(1.2f, 2.6f) else 16f / 9f
    }

    BoxWithConstraints(modifier.background(Color.Black).clipToBounds(), contentAlignment = Alignment.Center) {
        val boxW = constraints.maxWidth.toFloat().coerceAtLeast(1f)
        val boxH = constraints.maxHeight.toFloat().coerceAtLeast(1f)
        val (dw, dh) = if (boxW / boxH > aspect) (boxH * aspect) to boxH else boxW to (boxW / aspect)
        val sx = dw / boxW
        val sy = dh / boxH

        if (isH264) {
            val surfHolder = remember { arrayOfNulls<Surface>(1) }
            DisposableEffect(Unit) {
                onDispose {
                    surfHolder[0]?.let {
                        Core.conn.detachScreenSurface(it)
                        runCatching { it.release() }
                    }
                    surfHolder[0] = null
                }
            }
            AndroidView(
                factory = { c ->
                    TextureView(c).apply {
                        layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                        isOpaque = true
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                surfHolder[0]?.let { Core.conn.detachScreenSurface(it); runCatching { it.release() } }
                                val s = Surface(st)
                                surfHolder[0] = s
                                Core.conn.attachScreenSurface(s)
                            }
                            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {
                                surfHolder[0]?.let { Core.conn.refreshScreenSurfaceFrameRate(it) }
                                invalidate()
                            }
                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                surfHolder[0]?.let { Core.conn.detachScreenSurface(it); runCatching { it.release() } }
                                surfHolder[0] = null
                                return true
                            }
                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                        }
                    }
                },
                modifier = Modifier.fillMaxSize().graphicsLayer { scaleX = sx; scaleY = sy },
            )
        } else {
            val f = frame
            if (f != null) {
                Image(
                    bitmap = f.image,
                    contentDescription = null,
                    contentScale = ContentScale.FillBounds,
                    filterQuality = FilterQuality.Low,
                    modifier = Modifier.fillMaxSize().graphicsLayer { scaleX = sx; scaleY = sy },
                )
            }
        }
    }
}

/**
 * Floating Analog Stick responsif:
 * - Membaca ukuran live `this.size` di DALAM setiap gestur (100% bebas bug ukuran Portrait basi setelah rotasi!).
 * - Kurva anti-deadzone & sensitivitas halus agar kamera Roblox & game 3D langsung responsif tanpa area mati.
 */
@Composable
private fun GpAnalogStick(
    label: String,
    size: Dp,
    antiDeadzone: Float = 0.12f,
    curveExp: Float = 1.2f,
    gain: Float = 1f,
    invertY: Boolean = false,
    onMove: (Float, Float) -> Unit,
) {
    var active by remember { mutableStateOf(false) }
    var baseCenter by remember { mutableStateOf<Offset?>(null) }
    var knobOffset by remember { mutableStateOf(Offset.Zero) }

    val latestAntiDz = rememberUpdatedState(antiDeadzone)
    val latestCurve = rememberUpdatedState(curveExp)
    val latestGain = rememberUpdatedState(gain)
    val latestInvertY = rememberUpdatedState(invertY)
    val latestOnMove = rememberUpdatedState(onMove)

    Box(
        Modifier
            .size(size)
            .pointerInput(size) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val w = this.size.width.toFloat()
                    val h = this.size.height.toFloat()
                    if (w < 8f || h < 8f) return@awaitEachGesture

                    val pid = down.id
                    val maxR = (minOf(w, h) * 0.36f).coerceAtLeast(16f)
                    val defaultCenter = Offset(w / 2f, h / 2f)
                    val pad = (maxR * 0.85f).coerceAtMost(minOf(w, h) * 0.45f)
                    val anchor = Offset(
                        down.position.x.coerceIn(pad, (w - pad).coerceAtLeast(pad)),
                        down.position.y.coerceIn(pad, (h - pad).coerceAtLeast(pad)),
                    )
                    baseCenter = anchor
                    knobOffset = Offset.Zero
                    active = true
                    down.consume()

                    try {
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == pid } ?: break
                            if (!ch.pressed) {
                                ch.consume()
                                break
                            }
                            val delta = ch.position - anchor
                            val dist = hypot(delta.x, delta.y)
                            val clamped = if (dist > maxR && dist > 0.001f) {
                                Offset(delta.x * maxR / dist, delta.y * maxR / dist)
                            } else delta
                            knobOffset = clamped

                            val normDist = (dist / maxR).coerceIn(0f, 1f)
                            val dead = 0.06f
                            if (normDist <= dead || dist <= 0.001f) {
                                latestOnMove.value(0f, 0f)
                            } else {
                                val t = ((normDist - dead) / (1f - dead)).coerceIn(0f, 1f)
                                val boost = latestAntiDz.value.coerceIn(0f, 0.28f)
                                val curved = t.toDouble().pow(latestCurve.value.toDouble()).toFloat()
                                val mag = ((boost + (1f - boost) * curved) * latestGain.value).coerceIn(0f, 1f)
                                val ux = delta.x / dist
                                val uy = delta.y / dist
                                // XInput +Y = atas, layar Android -Y = atas -> balik sumbu Y (kecuali Invert Y aktif)
                                val outX = (ux * mag).coerceIn(-1f, 1f)
                                val outY = ((if (latestInvertY.value) uy else -uy) * mag).coerceIn(-1f, 1f)
                                latestOnMove.value(outX, outY)
                            }
                            ch.consume()
                        }
                    } finally {
                        active = false
                        baseCenter = defaultCenter
                        knobOffset = Offset.Zero
                        latestOnMove.value(0f, 0f)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val c = if (active) (baseCenter ?: center) else center
            val outerR = minOf(this.size.width, this.size.height) * 0.45f
            val knobR = outerR * 0.42f
            drawCircle(
                color = if (active) Surf2.copy(alpha = 0.92f) else Surf.copy(alpha = 0.86f),
                radius = outerR,
                center = c,
            )
            // Garis arah halus di dasar stick agar terasa presisi seperti controller asli
            val crossR = outerR * 0.24f
            val guideCol = Line.copy(alpha = if (active) 0.55f else 0.35f)
            drawLine(guideCol, Offset(c.x - crossR, c.y), Offset(c.x + crossR, c.y), strokeWidth = 1.5f)
            drawLine(guideCol, Offset(c.x, c.y - crossR), Offset(c.x, c.y + crossR), strokeWidth = 1.5f)
            drawCircle(
                color = if (active) AccentTint.copy(alpha = 0.85f) else Line,
                radius = outerR,
                center = c,
                style = Stroke(width = if (active) 3f else 2f),
            )
            val knobPos = c + knobOffset
            drawCircle(
                color = if (active) Accent else Color(0xFF3A3A3E),
                radius = knobR,
                center = knobPos,
            )
            drawCircle(
                color = Ink.copy(alpha = if (active) 0.6f else 0.25f),
                radius = knobR * 0.72f,
                center = knobPos,
                style = Stroke(width = 2f),
            )
        }
        if (!active) {
            Text(label, color = Muted, fontSize = 13.sp, fontWeight = FontWeight.Bold)
        }
    }
}

/** D-Pad 8-arah (mendukung diagonal mulus) membaca ukuran live di setiap sentuhan. */
@Composable
private fun GpDpad(
    size: Dp,
    onChange: (Int) -> Unit,
) {
    var mask by remember { mutableIntStateOf(0) }
    val latestOnChange = rememberUpdatedState(onChange)

    Box(
        Modifier
            .size(size)
            .pointerInput(size) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val cx = this.size.width / 2f
                    val cy = this.size.height / 2f
                    if (cx < 4f || cy < 4f) return@awaitEachGesture
                    val dead = minOf(cx, cy) * 0.18f

                    fun evalMask(pos: Offset): Int {
                        val dx = pos.x - cx
                        val dy = pos.y - cy
                        if (hypot(dx, dy) < dead) return 0
                        val deg = Math.toDegrees(atan2(dy.toDouble(), dx.toDouble()))
                        var m = 0
                        if (deg in -157.5..-22.5) m = m or GP_UP
                        if (deg in 22.5..157.5) m = m or GP_DOWN
                        if (deg in -67.5..67.5) m = m or GP_RIGHT
                        if (deg >= 112.5 || deg <= -112.5) m = m or GP_LEFT
                        return m
                    }

                    val pid = down.id
                    mask = evalMask(down.position)
                    latestOnChange.value(mask)
                    down.consume()
                    try {
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == pid } ?: break
                            if (!ch.pressed) { ch.consume(); break }
                            val nm = evalMask(ch.position)
                            if (nm != mask) {
                                mask = nm
                                latestOnChange.value(nm)
                            }
                            ch.consume()
                        }
                    } finally {
                        mask = 0
                        latestOnChange.value(0)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val arm = size * 0.34f
        val baseShape = RoundedCornerShape(10.dp)
        Box(Modifier.width(arm).height(size).clip(baseShape).background(Surf).border(1.dp, Line, baseShape))
        Box(Modifier.width(size).height(arm).clip(baseShape).background(Surf).border(1.dp, Line, baseShape))
        if ((mask and GP_UP) != 0) {
            Box(Modifier.align(Alignment.TopCenter).width(arm).height(size * 0.42f).clip(baseShape).background(Accent))
        }
        if ((mask and GP_DOWN) != 0) {
            Box(Modifier.align(Alignment.BottomCenter).width(arm).height(size * 0.42f).clip(baseShape).background(Accent))
        }
        if ((mask and GP_LEFT) != 0) {
            Box(Modifier.align(Alignment.CenterStart).width(size * 0.42f).height(arm).clip(baseShape).background(Accent))
        }
        if ((mask and GP_RIGHT) != 0) {
            Box(Modifier.align(Alignment.CenterEnd).width(size * 0.42f).height(arm).clip(baseShape).background(Accent))
        }
        Text("▲", color = if ((mask and GP_UP) != 0) Ink else Muted, fontSize = 11.sp, modifier = Modifier.align(Alignment.TopCenter).padding(top = 6.dp))
        Text("▼", color = if ((mask and GP_DOWN) != 0) Ink else Muted, fontSize = 11.sp, modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 6.dp))
        Text("◀", color = if ((mask and GP_LEFT) != 0) Ink else Muted, fontSize = 11.sp, modifier = Modifier.align(Alignment.CenterStart).padding(start = 7.dp))
        Text("▶", color = if ((mask and GP_RIGHT) != 0) Ink else Muted, fontSize = 11.sp, modifier = Modifier.align(Alignment.CenterEnd).padding(end = 7.dp))
    }
}

/** Cluster tombol Xbox ABXY (mendukung tekan 2 tombol bersamaan, mis. A + B atau X + A dengan 1 ibu jari!). */
@Composable
private fun GpAbxyCluster(
    size: Dp,
    onButton: (Int, Boolean) -> Unit,
) {
    val btnSize = size * 0.36f
    Box(Modifier.size(size)) {
        GpFaceButton("Y", XboxY, btnSize, Modifier.align(Alignment.TopCenter)) { onButton(GP_Y, it) }
        GpFaceButton("A", XboxA, btnSize, Modifier.align(Alignment.BottomCenter)) { onButton(GP_A, it) }
        GpFaceButton("X", XboxX, btnSize, Modifier.align(Alignment.CenterStart)) { onButton(GP_X, it) }
        GpFaceButton("B", XboxB, btnSize, Modifier.align(Alignment.CenterEnd)) { onButton(GP_B, it) }
    }
}

@Composable
private fun GpFaceButton(
    label: String,
    accent: Color,
    size: Dp,
    modifier: Modifier = Modifier,
    onStateChange: (Boolean) -> Unit,
) {
    var pressed by remember { mutableStateOf(false) }
    val latestChange = rememberUpdatedState(onStateChange)
    Box(
        modifier
            .size(size)
            .clip(CircleShape)
            .background(if (pressed) accent else Surf)
            .border(2.dp, if (pressed) Ink else accent.copy(alpha = 0.78f), CircleShape)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val pid = down.id
                    pressed = true
                    latestChange.value(true)
                    down.consume()
                    try {
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == pid } ?: break
                            if (!ch.pressed) { ch.consume(); break }
                        }
                    } finally {
                        pressed = false
                        latestChange.value(false)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (pressed) Color.Black else accent,
            fontSize = 19.sp,
            fontWeight = FontWeight.ExtraBold,
        )
    }
}

@Composable
private fun GpHoldButton(
    label: String,
    width: Dp,
    height: Dp,
    fontSize: Float = 13f,
    accentActive: Boolean = false,
    onStateChange: (Boolean) -> Unit,
) {
    var pressed by remember { mutableStateOf(false) }
    val latestChange = rememberUpdatedState(onStateChange)
    val lit = pressed || accentActive
    Box(
        Modifier
            .width(width)
            .height(height)
            .clip(RoundedCornerShape(12.dp))
            .background(if (lit) Accent else Surf)
            .border(1.5.dp, if (lit) AccentTint else Line, RoundedCornerShape(12.dp))
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val pid = down.id
                    pressed = true
                    latestChange.value(true)
                    down.consume()
                    try {
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == pid } ?: break
                            if (!ch.pressed) { ch.consume(); break }
                        }
                    } finally {
                        pressed = false
                        latestChange.value(false)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Text(label, color = Ink, fontSize = fontSize.sp, fontWeight = FontWeight.Bold, maxLines = 1)
    }
}

@Composable
private fun GpCenterIconButton(onStateChange: (Boolean) -> Unit) {
    var pressed by remember { mutableStateOf(false) }
    val latestChange = rememberUpdatedState(onStateChange)
    Box(
        Modifier
            .size(36.dp)
            .clip(CircleShape)
            .background(if (pressed) Accent else Surf)
            .border(1.5.dp, if (pressed) AccentTint else Line, CircleShape)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val pid = down.id
                    pressed = true
                    latestChange.value(true)
                    down.consume()
                    try {
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == pid } ?: break
                            if (!ch.pressed) { ch.consume(); break }
                        }
                    } finally {
                        pressed = false
                        latestChange.value(false)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Default.SportsEsports, "Guide", tint = Ink, modifier = Modifier.size(18.dp))
    }
}

@Composable
private fun GpColorCircleButton(
    label: String,
    sub: String,
    accent: Color,
    size: Dp,
    onStateChange: (Boolean) -> Unit,
) {
    var pressed by remember { mutableStateOf(false) }
    val latestChange = rememberUpdatedState(onStateChange)
    Box(
        Modifier
            .size(size)
            .clip(CircleShape)
            .background(if (pressed) accent else Surf)
            .border(2.dp, if (pressed) Ink else accent.copy(alpha = 0.8f), CircleShape)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val pid = down.id
                    pressed = true
                    latestChange.value(true)
                    down.consume()
                    try {
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == pid } ?: break
                            if (!ch.pressed) { ch.consume(); break }
                        }
                    } finally {
                        pressed = false
                        latestChange.value(false)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text(label, color = if (pressed) Color.Black else accent, fontSize = 16.sp, fontWeight = FontWeight.ExtraBold)
            Text(sub, color = if (pressed) Color.Black else Muted, fontSize = 9.5.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

/** Pedal Gas / Rem analog (Canvas draw-phase zero-relayout + kurva progresif mulus 26%..100%). */
@Composable
private fun GpAnalogPedal(
    label: String,
    sub: String,
    fillColor: Color,
    width: Dp,
    height: Dp,
    onValue: (Float) -> Unit,
) {
    val levelState = remember { mutableFloatStateOf(0f) }
    val latestOnValue = rememberUpdatedState(onValue)
    val shape = RoundedCornerShape(18.dp)

    Box(
        Modifier
            .width(width)
            .height(height)
            .clip(shape)
            .background(Surf)
            .pointerInput(height) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val h = this.size.height.toFloat().coerceAtLeast(1f)
                    fun eval(y: Float): Float {
                        // 12% bagian atas langsung 100% penuh agar mudah gas/rem maksimal tanpa jari meleset keluar
                        val frac = 1f - ((y - h * 0.12f) / (h * 0.80f)).coerceIn(0f, 1f)
                        return (0.26f + frac * 0.74f).coerceIn(0f, 1f)
                    }
                    val pid = down.id
                    val v0 = eval(down.position.y)
                    levelState.floatValue = v0
                    latestOnValue.value(v0)
                    down.consume()
                    try {
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == pid } ?: break
                            if (!ch.pressed) { ch.consume(); break }
                            val v = eval(ch.position.y)
                            levelState.floatValue = v
                            latestOnValue.value(v)
                            ch.consume()
                        }
                    } finally {
                        levelState.floatValue = 0f
                        latestOnValue.value(0f)
                    }
                }
            },
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val lvl = levelState.floatValue
            val rad = 18.dp.toPx()
            val strokeW = 1.5.dp.toPx()
            if (lvl > 0.01f) {
                val fillH = size.height * lvl.coerceIn(0f, 1f)
                drawRect(
                    color = fillColor.copy(alpha = 0.45f),
                    topLeft = Offset(0f, size.height - fillH),
                    size = Size(size.width, fillH),
                )
            }
            drawRoundRect(
                color = if (lvl > 0.05f) fillColor else Line,
                topLeft = Offset(strokeW * 0.5f, strokeW * 0.5f),
                size = Size(size.width - strokeW, size.height - strokeW),
                cornerRadius = CornerRadius(rad, rad),
                style = Stroke(width = strokeW),
            )
        }
        Column(
            Modifier.align(Alignment.Center),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(label, color = Ink, fontSize = 14.5.sp, fontWeight = FontWeight.ExtraBold, maxLines = 1)
            GpPedalPercentText(levelState = levelState, sub = sub, fillColor = fillColor)
        }
    }
}

@Composable
private fun GpPedalPercentText(
    levelState: FloatState,
    sub: String,
    fillColor: Color,
) {
    val pct by remember(levelState) { derivedStateOf { (levelState.floatValue * 100f).roundToInt() } }
    Text(
        if (pct > 1) "$pct%" else sub,
        color = if (pct > 1) fillColor else Muted,
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
    )
}

/** Indikator kemudi visual untuk mode Racing + Gyro Setir (draw-phase only, 0 recomposition saat miringkan HP!). */
@Composable
private fun GpSteeringIndicator(normProvider: () -> Float, width: Dp) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Gyro Steer", color = Muted, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
        Box(
            Modifier
                .width(width)
                .height(14.dp)
                .clip(CircleShape)
                .background(Surf)
                .border(1.dp, Line, CircleShape),
        ) {
            Canvas(Modifier.fillMaxSize()) {
                val mid = this.size.width / 2f
                val targetX = mid + normProvider().coerceIn(-1f, 1f) * (mid - 8f)
                drawLine(
                    color = AccentTint,
                    start = Offset(mid, this.size.height / 2f),
                    end = Offset(targetX, this.size.height / 2f),
                    strokeWidth = this.size.height * 0.55f,
                )
                drawCircle(color = Ink, radius = this.size.height * 0.42f, center = Offset(targetX, this.size.height / 2f))
            }
        }
    }
}
