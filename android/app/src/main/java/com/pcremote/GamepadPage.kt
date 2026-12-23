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
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.LockOpen
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Vibration
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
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
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.hypot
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

/** Pengelola state gamepad bebas-alokasi dengan pengiriman UDP instan + keepalive ringan saat tombol ditahan. */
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
    private var lastSentHash = 0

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
        val h = buttons xor (lx shl 1) xor (ly shl 3) xor (rx shl 5) xor (ry shl 7) xor (lt shl 9) xor (rt shl 17)
        if (!force && h == lastSentHash) return
        lastSentHash = h
        conn.sendGamepadState(buttons, lx, ly, rx, ry, lt, rt)
    }
}

/**
 * Mode Gamepad Fullscreen Landscape (v24.0):
 * - Controller Xbox 360 (ViGEmBus) asli + umpan balik getar (Rumble) real-time, dengan fallback otomatis Keyboard/Mouse.
 * - Multi-touch penuh independen (4-5 jari serentak tanpa bentrok).
 * - 3 Preset (Xbox Penuh, Retro/Simpel, Racing + Gyro Setir) & opsi Layar Overlay (Remote Play).
 */
@Composable
fun GamepadPage(onExit: () -> Unit) {
    val ctx = LocalContext.current
    val hf = LocalHapticFeedback.current
    val connState by Core.conn.state.collectAsStateWithLifecycle()
    val gpStatus by Core.conn.gamepadStatus.collectAsStateWithLifecycle()

    val state = remember { GamepadStateHolder(Core.conn) }
    var preset by remember { mutableIntStateOf(0) } // 0 = Xbox, 1 = Retro, 2 = Racing
    var gyroSteer by remember { mutableStateOf(true) }
    var gyroAngleNorm by remember { mutableFloatStateOf(0f) }
    var rumbleOn by remember { mutableStateOf(true) }
    var ltLock by remember { mutableStateOf(false) }
    var rtLock by remember { mutableStateOf(false) }

    val screenWasOnBefore = remember { Core.conn.screenStream.value }
    var overlayScreen by remember { mutableStateOf(false) }

    fun leave() {
        state.resetAll()
        if (overlayScreen && !screenWasOnBefore) {
            Core.conn.setScreenStream(false)
        }
        Core.conn.closeGamepad()
        onExit()
    }

    BackHandler { leave() }

    // Kunci Landscape selama bermain & lepaskan otomatis saat keluar (system bar imersif dikelola terpusat oleh App.kt)
    DisposableEffect(ctx) {
        val act = ctx.findActivity()
        val prevOrient = act?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        act?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        onDispose {
            state.resetAll()
            Core.conn.closeGamepad()
            act?.requestedOrientation = prevOrient
        }
    }

    // Buka controller virtual di Windows saat masuk / saat koneksi pulih
    LaunchedEffect(connState) {
        if (connState is Conn.Online) {
            Core.conn.openGamepad(preferXbox = true)
        }
    }

    // Keepalive ringan 10 Hz hanya saat tombol/stick sedang ditahan (mencegah timeout watchdog 2.5 dtk)
    LaunchedEffect(Unit) {
        while (true) {
            delay(100L)
            state.keepaliveTick()
        }
    }

    // Reset netral saat ganti preset agar tidak ada tombol/trigger tertinggal
    LaunchedEffect(preset) {
        ltLock = false
        rtLock = false
        gyroAngleNorm = 0f
        state.resetAll()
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
                    // Komponen gravitasi sepanjang sumbu panjang HP (gy = g * sin(theta)) bebas pengaruh sudut dongak/rebahan!
                    val signedGy = if (rot == Surface.ROTATION_270) -gy else gy
                    val tiltRad = asin((signedGy / 9.81f).coerceIn(-1f, 1f))
                    val maxAngle = 0.72f // ~41 derajat untuk belok penuh
                    val raw = (tiltRad / maxAngle).coerceIn(-1f, 1f)
                    val dead = 0.08f
                    val shaped = if (abs(raw) < dead) 0f else sign(raw) * ((abs(raw) - dead) / (1f - dead))
                    filtered = filtered * 0.55f + shaped * 0.45f
                    gyroAngleNorm = filtered
                    state.setLeftX(filtered)
                }
                override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
            }
            if (sm != null && sensor != null) {
                sm.registerListener(listener, sensor, SensorManager.SENSOR_DELAY_GAME)
            }
            onDispose {
                sm?.unregisterListener(listener)
                gyroAngleNorm = 0f
                state.setLeftX(0f)
            }
        }
    }

    val ctrlAlpha = if (overlayScreen) 0.62f else 1f

    Box(
        Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        // Opsional: latar layar PC real-time (mode Remote Play handheld)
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
            val compactW = maxWidth < 740.dp
            val compactH = maxHeight < 350.dp
            val stickSize = if (compactW || compactH) 128.dp else 150.dp
            val rightStickSize = if (compactW || compactH) 114.dp else 132.dp
            val dpadSize = if (compactW || compactH) 104.dp else 120.dp
            val abxySize = if (compactW || compactH) 136.dp else 156.dp
            val shoulderW = if (compactW) 80.dp else 94.dp
            val shoulderH = if (compactH) 38.dp else 44.dp

            // ---- Baris atas: LT/LB kiri · HUD tengah · RB/RT kanan ----
            Row(
                Modifier
                    .align(Alignment.TopCenter)
                    .fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                // Bahu Kiri
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.alpha(ctrlAlpha),
                ) {
                    if (preset == 0) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            GpHoldButton(
                                label = "LT",
                                width = shoulderW,
                                height = shoulderH,
                                accentActive = ltLock,
                                onStateChange = { d ->
                                    if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    state.setLeftTrigger(if (d) 1f else 0f)
                                },
                            )
                            Box(
                                Modifier
                                    .size(30.dp)
                                    .clip(CircleShape)
                                    .background(if (ltLock) Accent else Surf2)
                                    .clickable {
                                        hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        ltLock = !ltLock
                                        state.setTriggerLocks(ltLock, rtLock)
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    if (ltLock) Icons.Default.Lock else Icons.Default.LockOpen,
                                    "Kunci LT",
                                    tint = Ink,
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                        }
                        GpHoldButton(
                            label = "LB",
                            width = shoulderW - 14.dp,
                            height = shoulderH,
                            onStateChange = { d ->
                                if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                state.setBit(GP_LB, d)
                            },
                        )
                    } else {
                        GpHoldButton(
                            label = if (preset == 2) "Gigi -" else "LB",
                            width = shoulderW + 10.dp,
                            height = shoulderH,
                            onStateChange = { d ->
                                if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                state.setBit(GP_LB, d)
                            },
                        )
                    }
                }

                // HUD Pil Mengambang Tengah
                Row(
                    Modifier
                        .clip(RoundedCornerShape(22.dp))
                        .background(Surf.copy(alpha = 0.92f))
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    // Status controller
                    val dotColor = when {
                        connState !is Conn.Online -> Danger
                        gpStatus.mode == "xbox" -> Good
                        gpStatus.active -> AmberWarn
                        else -> Muted
                    }
                    Row(
                        Modifier.padding(horizontal = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(dotColor))
                        if (!compactW) {
                            Text(
                                when {
                                    connState !is Conn.Online -> "Terputus"
                                    gpStatus.mode == "xbox" -> "Xbox 360"
                                    gpStatus.active -> "KB/Mouse"
                                    else -> "Siap…"
                                },
                                color = Ink,
                                fontSize = 11.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                            )
                        }
                    }

                    // 3 Preset
                    listOf("Xbox", "Retro", "Racing").forEachIndexed { idx, name ->
                        val sel = preset == idx
                        Box(
                            Modifier
                                .height(30.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (sel) Accent else Surf2)
                                .clickable {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    preset = idx
                                }
                                .padding(horizontal = if (compactW) 8.dp else 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(name, color = Ink, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        }
                    }

                    if (preset == 2) {
                        Box(
                            Modifier
                                .height(30.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(if (gyroSteer) Accent else Surf2)
                                .clickable {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    gyroSteer = !gyroSteer
                                    state.setLeftX(0f)
                                }
                                .padding(horizontal = 8.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                                Icon(Icons.Default.ScreenRotation, "Gyro Setir", tint = Ink, modifier = Modifier.size(14.dp))
                                Text("Gyro", color = Ink, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }

                    // Layar Overlay toggle
                    Box(
                        Modifier
                            .size(30.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (overlayScreen) Accent else Surf2)
                            .clickable {
                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                val next = !overlayScreen
                                overlayScreen = next
                                if (next) Core.conn.setScreenStream(true)
                                else if (!screenWasOnBefore) Core.conn.setScreenStream(false)
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Default.DesktopWindows, "Layar overlay", tint = Ink, modifier = Modifier.size(15.dp))
                    }

                    // Getar / Rumble toggle
                    Box(
                        Modifier
                            .size(30.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (rumbleOn) Accent else Surf2)
                            .clickable {
                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                rumbleOn = !rumbleOn
                                if (!rumbleOn) runCatching { vibrator?.cancel() }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Default.Vibration, "Getar Rumble", tint = Ink, modifier = Modifier.size(15.dp))
                    }

                    // Keluar
                    Box(
                        Modifier
                            .height(30.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Surf2)
                            .clickable {
                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                leave()
                            }
                            .padding(horizontal = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Keluar", color = Danger, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                }

                // Bahu Kanan
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.alpha(ctrlAlpha),
                ) {
                    if (preset == 0) {
                        GpHoldButton(
                            label = "RB",
                            width = shoulderW - 14.dp,
                            height = shoulderH,
                            onStateChange = { d ->
                                if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                state.setBit(GP_RB, d)
                            },
                        )
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                            Box(
                                Modifier
                                    .size(30.dp)
                                    .clip(CircleShape)
                                    .background(if (rtLock) Accent else Surf2)
                                    .clickable {
                                        hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        rtLock = !rtLock
                                        state.setTriggerLocks(ltLock, rtLock)
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    if (rtLock) Icons.Default.Lock else Icons.Default.LockOpen,
                                    "Kunci RT",
                                    tint = Ink,
                                    modifier = Modifier.size(14.dp),
                                )
                            }
                            GpHoldButton(
                                label = "RT",
                                width = shoulderW,
                                height = shoulderH,
                                accentActive = rtLock,
                                onStateChange = { d ->
                                    if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    state.setRightTrigger(if (d) 1f else 0f)
                                },
                            )
                        }
                    } else {
                        GpHoldButton(
                            label = if (preset == 2) "Gigi +" else "RB",
                            width = shoulderW + 10.dp,
                            height = shoulderH,
                            onStateChange = { d ->
                                if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                state.setBit(GP_RB, d)
                            },
                        )
                    }
                }
            }

            // ---- Area Kontrol Bawah sesuai Preset ----
            when (preset) {
                0 -> {
                    // XBOX PENUH
                    Row(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .fillMaxHeight()
                            .padding(top = shoulderH + 10.dp)
                            .alpha(ctrlAlpha),
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        // Sisi Kiri: Floating Left Stick + D-Pad & L3
                        Row(
                            verticalAlignment = Alignment.Bottom,
                            horizontalArrangement = Arrangement.spacedBy(if (compactW) 8.dp else 14.dp),
                        ) {
                            Box(Modifier.padding(bottom = if (compactH) 12.dp else 26.dp)) {
                                GpAnalogStick(
                                    label = "L",
                                    size = stickSize,
                                    onMove = { x, y -> state.setLeftStick(x, y) },
                                )
                            }
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.padding(bottom = 4.dp),
                            ) {
                                GpHoldButton("L3", width = 52.dp, height = 30.dp, onStateChange = { d ->
                                    if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    state.setBit(GP_L3, d)
                                })
                                GpDpad(size = dpadSize, onChange = { mask -> state.setDpadMask(mask) })
                            }
                        }

                        // Tengah Bawah: Back · Guide · Start
                        Row(
                            Modifier.padding(bottom = 8.dp),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            GpHoldButton("BACK", width = 56.dp, height = 34.dp, fontSize = 10.5f, onStateChange = { d ->
                                if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                state.setBit(GP_BACK, d)
                            })
                            GpCenterIconButton(onStateChange = { d ->
                                if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                state.setBit(GP_GUIDE, d)
                            })
                            GpHoldButton("START", width = 58.dp, height = 34.dp, fontSize = 10.5f, onStateChange = { d ->
                                if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                state.setBit(GP_START, d)
                            })
                        }

                        // Sisi Kanan: Right Stick & R3 + ABXY Diamond
                        Row(
                            verticalAlignment = Alignment.Bottom,
                            horizontalArrangement = Arrangement.spacedBy(if (compactW) 8.dp else 14.dp),
                        ) {
                            Column(
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                modifier = Modifier.padding(bottom = 4.dp),
                            ) {
                                GpHoldButton("R3", width = 52.dp, height = 30.dp, onStateChange = { d ->
                                    if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    state.setBit(GP_R3, d)
                                })
                                GpAnalogStick(
                                    label = "R",
                                    size = rightStickSize,
                                    onMove = { x, y -> state.setRightStick(x, y) },
                                )
                            }
                            Box(Modifier.padding(bottom = if (compactH) 10.dp else 22.dp)) {
                                GpAbxyCluster(
                                    size = abxySize,
                                    onButton = { bit, d ->
                                        if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        state.setBit(bit, d)
                                    },
                                )
                            }
                        }
                    }
                }

                1 -> {
                    // RETRO / SIMPEL (D-Pad besar + ABXY besar)
                    val bigSize = if (compactH) 156.dp else 184.dp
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
                    // RACING (Balap + Gyro Setir & Pedal Gas/Rem Analog)
                    Row(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .fillMaxHeight()
                            .padding(top = shoulderH + 14.dp, start = 8.dp, end = 8.dp, bottom = 10.dp)
                            .alpha(ctrlAlpha),
                        verticalAlignment = Alignment.Bottom,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        // Kiri: Pedal REM (LT analog) + Setir Manual bila Gyro OFF + Kamera (Y)
                        Row(
                            verticalAlignment = Alignment.Bottom,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            GpAnalogPedal(
                                label = "REM",
                                sub = "LT",
                                fillColor = XboxB,
                                width = if (compactW) 86.dp else 102.dp,
                                height = if (compactH) 170.dp else 210.dp,
                                onValue = { v -> state.setLeftTrigger(v) },
                            )
                            Column(
                                verticalArrangement = Arrangement.spacedBy(10.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                GpHoldButton("Kamera", width = 78.dp, height = 42.dp, fontSize = 12f, onStateChange = { d ->
                                    if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    state.setBit(GP_Y, d)
                                })
                                if (!gyroSteer) {
                                    GpAnalogStick(
                                        label = "SETIR",
                                        size = if (compactH) 124.dp else 142.dp,
                                        onMove = { x, y -> state.setLeftStick(x, y) },
                                    )
                                }
                            }
                        }

                        // Tengah: Indikator Kemudi Gyro + Back/Start
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(14.dp),
                            modifier = Modifier.padding(bottom = 8.dp),
                        ) {
                            if (gyroSteer) {
                                GpSteeringIndicator(
                                    norm = gyroAngleNorm,
                                    width = if (compactW) 170.dp else 220.dp,
                                )
                            }
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                GpHoldButton("BACK", width = 66.dp, height = 36.dp, fontSize = 11f, onStateChange = { d ->
                                    if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    state.setBit(GP_BACK, d)
                                })
                                GpHoldButton("START", width = 66.dp, height = 36.dp, fontSize = 11f, onStateChange = { d ->
                                    if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    state.setBit(GP_START, d)
                                })
                            }
                        }

                        // Kanan: Handbrake (A) + Nitro (X) + Pedal GAS (RT analog)
                        Row(
                            verticalAlignment = Alignment.Bottom,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Column(
                                verticalArrangement = Arrangement.spacedBy(12.dp),
                                horizontalAlignment = Alignment.CenterHorizontally,
                            ) {
                                GpColorCircleButton("X", "Nitro", XboxX, 58.dp) { d ->
                                    if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    state.setBit(GP_X, d)
                                }
                                GpColorCircleButton("A", "Rem Tgn", XboxA, 64.dp) { d ->
                                    if (d) hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    state.setBit(GP_A, d)
                                }
                            }
                            GpAnalogPedal(
                                label = "GAS",
                                sub = "RT",
                                fillColor = XboxA,
                                width = if (compactW) 92.dp else 110.dp,
                                height = if (compactH) 186.dp else 226.dp,
                                onValue = { v -> state.setRightTrigger(v) },
                            )
                        }
                    }
                }
            }
        }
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
                            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) { invalidate() }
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

/** Floating Analog Stick responsif dengan deadzone radial & visual halus. */
@Composable
private fun GpAnalogStick(
    label: String,
    size: Dp,
    onMove: (Float, Float) -> Unit,
) {
    var active by remember { mutableStateOf(false) }
    var baseCenter by remember { mutableStateOf<Offset?>(null) }
    var knobOffset by remember { mutableStateOf(Offset.Zero) }

    Box(
        Modifier
            .size(size)
            .pointerInput(Unit) {
                val w = this.size.width.toFloat()
                val h = this.size.height.toFloat()
                val maxR = minOf(w, h) * 0.36f
                val defaultCenter = Offset(w / 2f, h / 2f)

                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val pid = down.id
                    // Floating base: jangkar lembut di dekat ibu jari namun tetap aman di dalam area
                    val anchor = Offset(
                        down.position.x.coerceIn(maxR * 0.85f, w - maxR * 0.85f),
                        down.position.y.coerceIn(maxR * 0.85f, h - maxR * 0.85f),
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
                            val dead = 0.08f
                            if (normDist <= dead) {
                                onMove(0f, 0f)
                            } else {
                                val rescaled = (normDist - dead) / (1f - dead)
                                val ux = delta.x / dist
                                val uy = delta.y / dist
                                // XInput +Y = atas, layar Android -Y = atas -> balik sumbu Y!
                                onMove((ux * rescaled).coerceIn(-1f, 1f), (-uy * rescaled).coerceIn(-1f, 1f))
                            }
                            ch.consume()
                        }
                    } finally {
                        active = false
                        baseCenter = defaultCenter
                        knobOffset = Offset.Zero
                        onMove(0f, 0f)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Canvas(Modifier.fillMaxSize()) {
            val c = if (active) (baseCenter ?: center) else center
            val outerR = minOf(this.size.width, this.size.height) * 0.44f
            val knobR = outerR * 0.44f
            drawCircle(
                color = if (active) Surf2.copy(alpha = 0.9f) else Surf.copy(alpha = 0.85f),
                radius = outerR,
                center = c,
            )
            drawCircle(
                color = if (active) AccentTint.copy(alpha = 0.8f) else Line,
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
                color = Ink.copy(alpha = if (active) 0.55f else 0.25f),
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

/** D-Pad 8-arah (mendukung diagonal mulus) berbasis posisi sentuh tunggal yang akurat. */
@Composable
private fun GpDpad(
    size: Dp,
    onChange: (Int) -> Unit,
) {
    var mask by remember { mutableIntStateOf(0) }

    Box(
        Modifier
            .size(size)
            .pointerInput(Unit) {
                val cx = this.size.width / 2f
                val cy = this.size.height / 2f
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

                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val pid = down.id
                    mask = evalMask(down.position)
                    onChange(mask)
                    down.consume()
                    try {
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == pid } ?: break
                            if (!ch.pressed) { ch.consume(); break }
                            val nm = evalMask(ch.position)
                            if (nm != mask) {
                                mask = nm
                                onChange(nm)
                            }
                            ch.consume()
                        }
                    } finally {
                        mask = 0
                        onChange(0)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        val arm = size * 0.34f
        val baseShape = RoundedCornerShape(10.dp)
        // Palang Vertikal & Horizontal
        Box(Modifier.width(arm).height(size).clip(baseShape).background(Surf).border(1.dp, Line, baseShape))
        Box(Modifier.width(size).height(arm).clip(baseShape).background(Surf).border(1.dp, Line, baseShape))
        // Sorotan arah aktif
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
    val btnSize = size * 0.34f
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
                    onStateChange(true)
                    down.consume()
                    try {
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == pid } ?: break
                            if (!ch.pressed) { ch.consume(); break }
                        }
                    } finally {
                        pressed = false
                        onStateChange(false)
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
                    onStateChange(true)
                    down.consume()
                    try {
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == pid } ?: break
                            if (!ch.pressed) { ch.consume(); break }
                        }
                    } finally {
                        pressed = false
                        onStateChange(false)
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
    Box(
        Modifier
            .size(38.dp)
            .clip(CircleShape)
            .background(if (pressed) Accent else Surf)
            .border(1.5.dp, if (pressed) AccentTint else Line, CircleShape)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val pid = down.id
                    pressed = true
                    onStateChange(true)
                    down.consume()
                    try {
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == pid } ?: break
                            if (!ch.pressed) { ch.consume(); break }
                        }
                    } finally {
                        pressed = false
                        onStateChange(false)
                    }
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Default.SportsEsports, "Guide", tint = Ink, modifier = Modifier.size(19.dp))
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
                    onStateChange(true)
                    down.consume()
                    try {
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == pid } ?: break
                            if (!ch.pressed) { ch.consume(); break }
                        }
                    } finally {
                        pressed = false
                        onStateChange(false)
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

/** Pedal Gas / Rem analog (geser vertikal untuk 0–100% progresif, tekan bagian atas langsung 100%). */
@Composable
private fun GpAnalogPedal(
    label: String,
    sub: String,
    fillColor: Color,
    width: Dp,
    height: Dp,
    onValue: (Float) -> Unit,
) {
    var level by remember { mutableFloatStateOf(0f) }
    val shape = RoundedCornerShape(18.dp)

    Box(
        Modifier
            .width(width)
            .height(height)
            .clip(shape)
            .background(Surf)
            .border(1.5.dp, if (level > 0.05f) fillColor else Line, shape)
            .pointerInput(Unit) {
                val h = this.size.height.toFloat().coerceAtLeast(1f)
                fun eval(y: Float): Float {
                    // Tekan di bagian atas = 100%, bawah = 25%..100% agar selalu responsif seperti pedal
                    val frac = 1f - (y / h).coerceIn(0f, 1f)
                    return (0.28f + frac * 0.72f).coerceIn(0f, 1f)
                }
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    val pid = down.id
                    level = eval(down.position.y)
                    onValue(level)
                    down.consume()
                    try {
                        while (true) {
                            val ev = awaitPointerEvent()
                            val ch = ev.changes.firstOrNull { it.id == pid } ?: break
                            if (!ch.pressed) { ch.consume(); break }
                            level = eval(ch.position.y)
                            onValue(level)
                            ch.consume()
                        }
                    } finally {
                        level = 0f
                        onValue(0f)
                    }
                }
            },
    ) {
        if (level > 0.01f) {
            Box(
                Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .fillMaxHeight(level)
                    .background(fillColor.copy(alpha = 0.45f)),
            )
        }
        Column(
            Modifier.align(Alignment.Center),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(label, color = Ink, fontSize = 15.sp, fontWeight = FontWeight.ExtraBold)
            Text(
                if (level > 0.01f) "${(level * 100).roundToInt()}%" else sub,
                color = if (level > 0.01f) fillColor else Muted,
                fontSize = 12.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }
    }
}

/** Indikator kemudi visual untuk mode Racing + Gyro Setir. */
@Composable
private fun GpSteeringIndicator(norm: Float, width: Dp) {
    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text("Gyro Setir", color = Muted, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold)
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
                val targetX = mid + norm.coerceIn(-1f, 1f) * (mid - 8f)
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
