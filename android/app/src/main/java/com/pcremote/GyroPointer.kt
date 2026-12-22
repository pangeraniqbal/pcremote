package com.pcremote

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.view.Display
import android.view.Surface
import kotlinx.coroutines.flow.MutableStateFlow
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Mengecek apakah perangkat Android memiliki sensor hardware Gyroscope. */
fun hasGyroscopeSensor(ctx: Context): Boolean {
    val sm = ctx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager ?: return false
    return sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null ||
        sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED) != null
}

/** Membaca rotasi layar fisik secara langsung (termasuk perubahan 90° <-> 270°) dengan aman pada API 26–35. */
fun readDisplayRotation(ctx: Context): Int = runCatching {
    val dm = ctx.getSystemService(Context.DISPLAY_SERVICE) as? DisplayManager
    dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
}.getOrDefault(Surface.ROTATION_0)

/**
 * Filter adaptif One-Euro (Casiez et al., CHI 2012):
 * - Saat tangan hampir diam membidik tombol kecil -> cutoff rendah, tremor 5–12 Hz hilang total.
 * - Saat pergelangan diayun cepat -> cutoff naik otomatis, nol rasa berat / nol lag.
 */
private class OneEuroFilter(
    private val minCutoff: Float = 1.6f,
    private val beta: Float = 0.35f,
    private val dCutoff: Float = 1.0f,
) {
    private var xPrev = 0f
    private var dxPrev = 0f
    private var initialized = false

    fun reset() {
        initialized = false
        xPrev = 0f
        dxPrev = 0f
    }

    private fun smoothingFactor(cutoff: Float, dt: Float): Float {
        val tau = 1f / (2f * PI.toFloat() * cutoff.coerceAtLeast(0.01f))
        return 1f / (1f + tau / dt)
    }

    fun filter(x: Float, dt: Float): Float {
        if (!initialized) {
            initialized = true
            xPrev = x
            dxPrev = 0f
            return x
        }
        val dx = (x - xPrev) / dt
        val aD = smoothingFactor(dCutoff, dt)
        val dxHat = aD * dx + (1f - aD) * dxPrev
        val cutoff = minCutoff + beta * abs(dxHat)
        val aX = smoothingFactor(cutoff, dt)
        val xHat = aX * x + (1f - aX) * xPrev
        xPrev = xHat
        dxPrev = dxHat
        return xHat
    }
}

/**
 * Engine Gyro Air Mouse / Laser Pointer presisi tinggi:
 * - Proyeksi kecepatan sudut berbasis gravitasi (TYPE_GYROSCOPE + TYPE_GRAVITY / fallback Accelerometer):
 *   gerakan horizontal/vertikal tetap lurus di segala sudut genggam, rotasi Portrait/Landscape,
 *   serta dilindungi saat dipakai sambil rebahan telentang agar arah kiri-kanan tidak terbalik.
 * - Auto-bias calibration cepat (~180 ms) + pelacakan drift saat diam -> nol kursor merayap.
 * - One-Euro Filter + soft radial deadzone + kurva akselerasi dual-zone untuk layar 1080p+.
 * - Click Freeze (~135 ms saat menekan klik + 60 ms saat melepas) agar hentakan ibu jari tidak bikin miss,
 *   namun otomatis lepas bila pengguna menahan klik sambil mengayun pergelangan untuk Drag & Drop.
 * - Mengirim delta sub-pixel (0.25 px) langsung lewat jalur UDP cepat di thread sensor khusus.
 */
class GyroPointerEngine(
    context: Context,
    private val conn: ConnectionManager,
) : SensorEventListener {

    private val appCtx = context.applicationContext
    private val sm = appCtx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    @Volatile var sensitivity: Float = 1.2f
    @Volatile var holdToAim: Boolean = false
    @Volatile var displayRotation: Int = Surface.ROTATION_0
    @Volatile var movedSinceClutch: Boolean = false
        private set
    @Volatile private var clutchTouching: Boolean = false
    @Volatile private var scrollPaused: Boolean = false
    @Volatile private var heldMask: Int = 0
    @Volatile private var freezeUntilMs: Long = 0L
    @Volatile private var pendingReset: Boolean = false

    val calibrating = MutableStateFlow(false)

    private val lock = Any()
    private var running = false
    private var thread: HandlerThread? = null
    private var handler: Handler? = null
    private var lastRotCheckMs = 0L

    private var hasGravitySample = false
    private var gravX = 0f
    private var gravY = 9.81f
    private var gravZ = 0f

    private var biasX = 0f
    private var biasY = 0f
    private var biasZ = 0f
    private var calibSumX = 0f
    private var calibSumY = 0f
    private var calibSumZ = 0f
    private var calibCount = 0
    private var calibStartMs = 0L
    private var stillSinceMs = 0L

    private var lastGyroTsNs = 0L
    private var lastEmitMs = 0L
    private var wasAiming = false
    private var remX = 0f
    private var remY = 0f

    private val filterX = OneEuroFilter(minCutoff = 1.6f, beta = 0.35f, dCutoff = 1.0f)
    private val filterY = OneEuroFilter(minCutoff = 1.6f, beta = 0.35f, dCutoff = 1.0f)

    fun setClutchTouching(touching: Boolean) {
        if (touching) movedSinceClutch = false
        clutchTouching = touching
    }

    fun setScrollPaused(paused: Boolean) {
        scrollPaused = paused
    }

    private fun buttonBit(btn: String): Int = when (btn) {
        "left" -> 1
        "right" -> 2
        else -> 4
    }

    fun onButtonDown(btn: String) {
        heldMask = heldMask or buttonBit(btn)
        val until = SystemClock.uptimeMillis() + 135L
        if (until > freezeUntilMs) freezeUntilMs = until
    }

    fun onButtonUp(btn: String) {
        heldMask = heldMask and buttonBit(btn).inv()
        val until = SystemClock.uptimeMillis() + 65L
        if (until > freezeUntilMs) freezeUntilMs = until
    }

    fun freezeForTap(durationMs: Long = 135L) {
        val until = SystemClock.uptimeMillis() + durationMs
        if (until > freezeUntilMs) freezeUntilMs = until
    }

    /** Pindahkan kursor PC ke titik tengah layar utama & stabilkan filter sesaat agar tidak bergeser (thread-safe). */
    fun recenter() {
        pendingReset = true
        freezeForTap(130L)
        conn.mouseCenter()
    }

    fun start(): Boolean {
        val manager = sm ?: return false
        val gyro = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
            ?: manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED)
            ?: return false
        val gravity = manager.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        synchronized(lock) {
            if (running) return true
            running = true
            hasGravitySample = false
            biasX = 0f; biasY = 0f; biasZ = 0f
            calibSumX = 0f; calibSumY = 0f; calibSumZ = 0f
            calibCount = 0
            calibStartMs = SystemClock.uptimeMillis()
            stillSinceMs = 0L
            lastGyroTsNs = 0L
            lastEmitMs = 0L
            lastRotCheckMs = 0L
            wasAiming = false
            pendingReset = false
            movedSinceClutch = false
            clutchTouching = false
            scrollPaused = false
            heldMask = 0
            freezeUntilMs = 0L
            displayRotation = readDisplayRotation(appCtx)
            remX = 0f
            remY = 0f
            filterX.reset()
            filterY.reset()
            calibrating.value = true

            val ht = HandlerThread("pcremote-gyro", android.os.Process.THREAD_PRIORITY_DISPLAY).apply { start() }
            val h = Handler(ht.looper)
            thread = ht
            handler = h

            // 10.000 us = ~100 Hz untuk gyroscope (sinkron dengan UDP mouse 10 ms & smoother Windows 250 Hz)
            manager.registerListener(this, gyro, 10_000, h)
            if (gravity != null) {
                manager.registerListener(this, gravity, 20_000, h)
            }
        }
        return true
    }

    fun stop() {
        val manager = sm
        val ht: HandlerThread?
        synchronized(lock) {
            if (!running) return
            running = false
            calibrating.value = false
            remX = 0f
            remY = 0f
            wasAiming = false
            clutchTouching = false
            scrollPaused = false
            heldMask = 0
            freezeUntilMs = 0L
            filterX.reset()
            filterY.reset()
            ht = thread
            thread = null
            handler = null
        }
        runCatching { manager?.unregisterListener(this) }
        runCatching { ht?.quitSafely() }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onSensorChanged(event: SensorEvent) {
        if (!running) return
        when (event.sensor.type) {
            Sensor.TYPE_GRAVITY -> {
                gravX = event.values[0]
                gravY = event.values[1]
                gravZ = event.values[2]
                hasGravitySample = true
            }
            Sensor.TYPE_ACCELEROMETER -> {
                if (!hasGravitySample) {
                    gravX = event.values[0]
                    gravY = event.values[1]
                    gravZ = event.values[2]
                    hasGravitySample = true
                } else {
                    gravX = gravX * 0.85f + event.values[0] * 0.15f
                    gravY = gravY * 0.85f + event.values[1] * 0.15f
                    gravZ = gravZ * 0.85f + event.values[2] * 0.15f
                }
            }
            Sensor.TYPE_GYROSCOPE, Sensor.TYPE_GYROSCOPE_UNCALIBRATED -> {
                handleGyro(event.values[0], event.values[1], event.values[2], event.timestamp)
            }
        }
    }

    private fun handleGyro(rawX: Float, rawY: Float, rawZ: Float, tsNs: Long) {
        val nowMs = SystemClock.uptimeMillis()
        if (nowMs - lastRotCheckMs >= 250L) {
            lastRotCheckMs = nowMs
            displayRotation = readDisplayRotation(appCtx)
        }
        if (pendingReset) {
            pendingReset = false
            remX = 0f
            remY = 0f
            filterX.reset()
            filterY.reset()
        }
        val dt = if (lastGyroTsNs == 0L) {
            lastGyroTsNs = tsNs
            return
        } else {
            val sec = (tsNs - lastGyroTsNs) / 1_000_000_000f
            lastGyroTsNs = tsNs
            sec.coerceIn(0.001f, 0.05f)
        }

        val rawMag = sqrt(rawX * rawX + rawY * rawY + rawZ * rawZ)

        // Fase 1: Kalibrasi bias cepat awal (~210 ms; abaikan 50 ms pertama dari hentakan tap tombol Gyro)
        if (calibrating.value) {
            val elapsed = nowMs - calibStartMs
            if (elapsed >= 50L && rawMag < 0.12f) {
                calibSumX += rawX
                calibSumY += rawY
                calibSumZ += rawZ
                calibCount++
            }
            if (elapsed >= 210L || calibCount >= 14) {
                if (calibCount >= 4) {
                    biasX = (calibSumX / calibCount).coerceIn(-0.15f, 0.15f)
                    biasY = (calibSumY / calibCount).coerceIn(-0.15f, 0.15f)
                    biasZ = (calibSumZ / calibCount).coerceIn(-0.15f, 0.15f)
                }
                calibrating.value = false
            }
            return
        }

        val gx = rawX - biasX
        val gy = rawY - biasY
        val gz = rawZ - biasZ
        val mag = sqrt(gx * gx + gy * gy + gz * gz)

        // Pelacakan drift sangat lembut saat HP benar-benar diam (> 280 ms) dengan batas aman
        if (mag < 0.028f) {
            if (stillSinceMs == 0L) {
                stillSinceMs = nowMs
            } else if (nowMs - stillSinceMs > 280L) {
                biasX = (biasX * 0.992f + rawX * 0.008f).coerceIn(-0.15f, 0.15f)
                biasY = (biasY * 0.992f + rawY * 0.008f).coerceIn(-0.15f, 0.15f)
                biasZ = (biasZ * 0.992f + rawZ * 0.008f).coerceIn(-0.15f, 0.15f)
            }
        } else {
            stillSinceMs = 0L
        }

        // Cek apakah mode saat ini memperbolehkan kursor bergerak (termasuk Drag & Drop 1 tangan di Tahan Bidik)
        val anyBtnHeld = heldMask != 0
        val modeAllows = if (holdToAim) (clutchTouching || anyBtnHeld) else !clutchTouching
        val frozenByClick = if (nowMs < freezeUntilMs) {
            // Jika pengguna menahan tombol klik & sengaja mengayun pergelangan untuk Drag & Drop -> langsung cairkan beku
            if (anyBtnHeld && mag > 0.50f) {
                freezeUntilMs = 0L
                false
            } else {
                true
            }
        } else {
            false
        }

        val shouldAim = modeAllows && !scrollPaused && !frozenByClick
        if (!shouldAim) {
            if (wasAiming) {
                wasAiming = false
                remX = 0f
                remY = 0f
                filterX.reset()
                filterY.reset()
            }
            return
        }
        if (!wasAiming) {
            wasAiming = true
            remX = 0f
            remY = 0f
            filterX.reset()
            filterY.reset()
        }

        // Vektor kanan & atas layar sesuai rotasi Display aktif
        val rot = displayRotation
        val rScrX: Float; val rScrY: Float
        val uScrX: Float; val uScrY: Float
        when (rot) {
            Surface.ROTATION_90 -> {
                rScrX = 0f; rScrY = -1f
                uScrX = 1f; uScrY = 0f
            }
            Surface.ROTATION_180 -> {
                rScrX = -1f; rScrY = 0f
                uScrX = 0f; uScrY = -1f
            }
            Surface.ROTATION_270 -> {
                rScrX = 0f; rScrY = 1f
                uScrX = -1f; uScrY = 0f
            }
            else -> {
                rScrX = 1f; rScrY = 0f
                uScrX = 0f; uScrY = 1f
            }
        }

        // Vektor atas dunia (gravitasi ternormalisasi) dengan transisi kontinu:
        // - abs(nz) mencegah inversi kiri-kanan saat rebahan telentang tanpa lonjakan sudut.
        // - Blend halus ke basis layar jika kunci rotasi aktif saat rebahan menyamping/terbalik agar X-Y selalu ortogonal.
        var ux = uScrX
        var uy = uScrY
        var uz = 0f
        if (hasGravitySample) {
            val gLen = sqrt(gravX * gravX + gravY * gravY + gravZ * gravZ)
            if (gLen > 1.0f) {
                val nx = gravX / gLen
                val ny = gravY / gLen
                val nzEff = abs(gravZ / gLen)
                val dotRU0 = rScrX * nx + rScrY * ny
                val rLen0 = sqrt((1f - dotRU0 * dotRU0).coerceAtLeast(0f))
                val uDotScr = nx * uScrX + ny * uScrY
                val wR = ((rLen0 - 0.25f) / 0.25f).coerceIn(0f, 1f)
                val wU = ((uDotScr + 0.15f) / 0.25f).coerceIn(0f, 1f)
                val w = min(wR, wU)

                val scrNorm = sqrt(0.49f + nzEff * nzEff).coerceAtLeast(0.001f)
                val sx = (uScrX * 0.7f) / scrNorm
                val sy = (uScrY * 0.7f) / scrNorm
                val sz = nzEff / scrNorm

                var bx = nx * w + sx * (1f - w)
                var by = ny * w + sy * (1f - w)
                var bz = nzEff * w + sz * (1f - w)
                val bLen = sqrt(bx * bx + by * by + bz * bz).coerceAtLeast(0.001f)
                ux = bx / bLen
                uy = by / bLen
                uz = bz / bLen
            }
        }

        // Proyeksi sumbu kanan layar agar tegak lurus gravitasi -> gerak atas/bawah lurus walau HP miring di tangan
        val dotRU = rScrX * ux + rScrY * uy
        var rx = rScrX - ux * dotRU
        var ry = rScrY - uy * dotRU
        var rz = -uz * dotRU
        val rLen = sqrt(rx * rx + ry * ry + rz * rz)
        if (rLen > 0.15f) {
            rx /= rLen; ry /= rLen; rz /= rLen
        } else {
            rx = rScrX; ry = rScrY; rz = 0f
        }

        // Kecepatan sudut layar: kanan (+wx), bawah (+wy)
        val rawWx = -(gx * ux + gy * uy + gz * uz)
        val rawWy = -(gx * rx + gy * ry + gz * rz)

        val fx = filterX.filter(rawWx, dt)
        val fy = filterY.filter(rawWy, dt)

        // Soft radial deadzone (hilangkan micro-jitter tanpa rasa lengket saat mulai bergerak)
        val speed = hypot(fx, fy)
        val deadzone = 0.014f
        if (speed <= deadzone) return
        val effSpeed = speed - deadzone
        val scale = effSpeed / speed
        val vx = fx * scale
        val vy = fy * scale

        // Kurva akselerasi dual-zone (presisi piksel saat pelan, gesit melintasi layar 1080p saat diayun cepat)
        val sens = sensitivity.coerceIn(0.4f, 3.0f)
        val accel = 0.55f + (effSpeed * 0.85f).coerceAtMost(1.85f)
        val pxPerRad = 1320f * sens * accel
        remX += vx * dt * pxPerRad
        remY += vy * dt * pxPerRad

        if (nowMs - lastEmitMs < 9L) return
        lastEmitMs = nowMs

        if (conn.supportsSubPixel()) {
            val ix4 = (remX * 4f).roundToInt()
            val iy4 = (remY * 4f).roundToInt()
            if (ix4 != 0 || iy4 != 0) {
                remX -= ix4 / 4f
                remY -= iy4 / 4f
                movedSinceClutch = true
                conn.mouseMove(ix4, iy4)
            }
        } else {
            val ix = remX.roundToInt()
            val iy = remY.roundToInt()
            if (ix != 0 || iy != 0) {
                remX -= ix
                remY -= iy
                movedSinceClutch = true
                conn.mouseMove(ix * 4, iy * 4)
            }
        }
    }
}
