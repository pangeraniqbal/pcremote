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
 * Filter One-Euro ultra-cepat khusus kecepatan sudut (Magic Remote tuning):
 * - Cutoff dasar tinggi (12 Hz -> jeda hanya ~13 ms) dan naik instan ke > 60 Hz saat pergelangan bergerak.
 * - Dilengkapi snap instan saat berhenti / berbalik arah agar nol rasa kenyal dan nol overshoot.
 */
private class FastGyroFilter(
    private val minCutoff: Float = 12.0f,
    private val beta: Float = 6.0f,
    private val dCutoff: Float = 8.0f,
) {
    private var xPrev = 0f
    private var dxPrev = 0f
    private var initialized = false

    fun reset() {
        initialized = false
        xPrev = 0f
        dxPrev = 0f
    }

    fun snap(x: Float) {
        initialized = true
        xPrev = x
        dxPrev = 0f
    }

    private fun smoothingFactor(cutoff: Float, dt: Float): Float {
        val tau = 1f / (2f * PI.toFloat() * cutoff.coerceAtLeast(0.1f))
        return 1f / (1f + tau / dt)
    }

    fun filter(x: Float, dt: Float): Float {
        if (!initialized) {
            initialized = true
            xPrev = x
            dxPrev = 0f
            return x
        }
        // Snap instan saat berbalik arah cukup tegas agar tidak ada sisa ekor inersia
        if (x * xPrev < -0.0004f) {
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
 * Engine Gyro Air Mouse / Pointer gaya Magic Remote TV (v22.5):
 * - Polling Gyro 200 Hz + Gravity 100 Hz di thread sensor khusus dengan sinkronisasi hardware timestamp (nol beat-jitter).
 * - Pemetaan sudut 1:1 LINEAR murni (tanpa akselerasi non-linear yang merusak muscle memory) + jalur linear Windows
 *   yang melewati Enhance Pointer Precision -> putar kanan lalu balik kiri selalu kembali ke titik yang sama persis.
 * - Respons instan (< 8 ms lag, nol overshoot) dengan Precision Tightening tanpa jeda untuk meredam getaran mikro
 *   saat membidik tombol kecil Windows (16–24 px).
 * - Mempercayai kalibrasi hardware TYPE_GYROSCOPE Android agar tidak pernah "melawan" bidikan pelan;
 *   kalibrasi & drift tracker hanya aktif pada fallback TYPE_GYROSCOPE_UNCALIBRATED.
 * - Mode bawaan Tahan Bidik dilengkapi grace-window 55 ms & ambang gerak 8 px agar ketuk cepat selalu jadi klik kiri
 *   tanpa goyang, plus Click Freeze & Drag-and-Drop 1 tangan yang mulus.
 */
class GyroPointerEngine(
    context: Context,
    private val conn: ConnectionManager,
) : SensorEventListener {

    private val appCtx = context.applicationContext
    private val sm = appCtx.getSystemService(Context.SENSOR_SERVICE) as? SensorManager

    @Volatile var sensitivity: Float = 1.2f
    @Volatile var holdToAim: Boolean = true
    @Volatile var displayRotation: Int = Surface.ROTATION_0
    @Volatile var movedSinceClutch: Boolean = false
        private set
    @Volatile private var clutchTouching: Boolean = false
    @Volatile private var clutchDownAtMs: Long = 0L
    @Volatile private var scrollPaused: Boolean = false
    @Volatile private var heldMask: Int = 0
    @Volatile private var freezeUntilMs: Long = 0L
    @Volatile private var pendingReset: Boolean = false

    val calibrating = MutableStateFlow(false)

    private val lock = Any()
    private var running = false
    private var usingUncalibrated = false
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
    private var lastEmitNs = 0L
    private var wasAiming = false
    private var remX = 0f
    private var remY = 0f
    private var clutchTravelPx = 0f

    private val filterX = FastGyroFilter()
    private val filterY = FastGyroFilter()

    fun setClutchTouching(touching: Boolean) {
        if (touching) {
            movedSinceClutch = false
            clutchDownAtMs = SystemClock.uptimeMillis()
        }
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
        freezeForTap(120L)
        conn.mouseCenter()
    }

    fun start(): Boolean {
        val manager = sm ?: return false
        val calGyro = manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
        val gyro = calGyro ?: manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE_UNCALIBRATED) ?: return false
        val uncal = calGyro == null
        val gravity = manager.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        synchronized(lock) {
            if (running) return true
            running = true
            usingUncalibrated = uncal
            hasGravitySample = false
            biasX = 0f; biasY = 0f; biasZ = 0f
            calibSumX = 0f; calibSumY = 0f; calibSumZ = 0f
            calibCount = 0
            calibStartMs = SystemClock.uptimeMillis()
            stillSinceMs = 0L
            lastGyroTsNs = 0L
            lastEmitNs = 0L
            lastRotCheckMs = 0L
            wasAiming = false
            pendingReset = false
            movedSinceClutch = false
            clutchTouching = false
            clutchDownAtMs = 0L
            scrollPaused = false
            heldMask = 0
            freezeUntilMs = 0L
            displayRotation = readDisplayRotation(appCtx)
            remX = 0f
            remY = 0f
            clutchTravelPx = 0f
            filterX.reset()
            filterY.reset()
            calibrating.value = true

            val ht = HandlerThread("pcremote-gyro", android.os.Process.THREAD_PRIORITY_DISPLAY).apply { start() }
            val h = Handler(ht.looper)
            thread = ht
            handler = h

            // 5.000 us = 200 Hz (aman di Android 12–16 tanpa izin ekstra) + Gravity 100 Hz
            manager.registerListener(this, gyro, 5_000, h)
            if (gravity != null) {
                manager.registerListener(this, gravity, 10_000, h)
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
            clutchTravelPx = 0f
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
                    gravX = gravX * 0.90f + event.values[0] * 0.10f
                    gravY = gravY * 0.90f + event.values[1] * 0.10f
                    gravZ = gravZ * 0.90f + event.values[2] * 0.10f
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
            lastEmitNs = 0L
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

        // Fase 1: Stabilisasi singkat saat baru aktif
        // - TYPE_GYROSCOPE sudah dikalibrasi hardware OS -> cukup 90 ms meredam hentakan tap tombol Gyro.
        // - TYPE_GYROSCOPE_UNCALIBRATED -> ukur bias nol selama ~210 ms.
        if (calibrating.value) {
            val elapsed = nowMs - calibStartMs
            if (!usingUncalibrated) {
                if (elapsed >= 90L) calibrating.value = false
                return
            }
            if (elapsed >= 50L && rawMag < 0.12f) {
                calibSumX += rawX
                calibSumY += rawY
                calibSumZ += rawZ
                calibCount++
            }
            if (elapsed >= 210L || calibCount >= 20) {
                if (calibCount >= 6) {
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

        // Drift tracker konservatif HANYA untuk sensor uncalibrated agar tidak pernah "melawan" bidikan pelan
        if (usingUncalibrated) {
            if (mag < 0.010f) {
                if (stillSinceMs == 0L) {
                    stillSinceMs = nowMs
                } else if (nowMs - stillSinceMs > 1500L) {
                    biasX = (biasX * 0.996f + rawX * 0.004f).coerceIn(-0.15f, 0.15f)
                    biasY = (biasY * 0.996f + rawY * 0.004f).coerceIn(-0.15f, 0.15f)
                    biasZ = (biasZ * 0.996f + rawZ * 0.004f).coerceIn(-0.15f, 0.15f)
                }
            } else {
                stillSinceMs = 0L
            }
        }

        val anyBtnHeld = heldMask != 0
        val modeAllows = if (holdToAim) (clutchTouching || anyBtnHeld) else !clutchTouching
        val frozenByClick = if (nowMs < freezeUntilMs) {
            if (anyBtnHeld && mag > 0.45f) {
                freezeUntilMs = 0L
                false
            } else {
                true
            }
        } else {
            false
        }

        // Di mode Tahan Bidik: grace-window 55 ms saat jari baru mendarat di pad
        // agar ketuk cepat menjadi klik kiri bersih tanpa goyang (otomatis lepas bila pergelangan langsung diayun >= 0.35 rad/s)
        val inTapGrace = holdToAim && clutchTouching && !anyBtnHeld &&
            (nowMs - clutchDownAtMs < 55L) && mag < 0.35f

        val shouldAim = modeAllows && !scrollPaused && !frozenByClick && !inTapGrace
        if (!shouldAim) {
            if (wasAiming) {
                wasAiming = false
                remX = 0f
                remY = 0f
                lastEmitNs = 0L
                filterX.reset()
                filterY.reset()
            }
            return
        }
        if (!wasAiming) {
            wasAiming = true
            remX = 0f
            remY = 0f
            clutchTravelPx = 0f
            lastEmitNs = 0L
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

                val bx = nx * w + sx * (1f - w)
                val by = ny * w + sy * (1f - w)
                val bz = nzEff * w + sz * (1f - w)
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

        // Snap instan saat tangan berhenti -> nol ekor inersia / nol overshoot
        val rawSpeed = hypot(rawWx, rawWy)
        if (rawSpeed < 0.006f) {
            filterX.snap(0f)
            filterY.snap(0f)
            return
        }

        val fx = filterX.filter(rawWx, dt)
        val fy = filterY.filter(rawWy, dt)

        // Precision Tightening kontinu (nol lag & nol lonjakan di ambang deadzone):
        // - 0.006..0.090 rad/s (~0.3°–5.2°/s): getaran mikro tangan diredam mulus dari 0× ke 1× agar bidik ikon kecil mantap.
        // - >= 0.090 rad/s: 100% 1:1 LINEAR murni gaya Magic Remote (nol distorsi akselerasi).
        val speed = hypot(fx, fy)
        val deadzone = 0.006f
        if (speed <= deadzone) return
        val tightZone = 0.090f
        val gainMul = if (speed >= tightZone) {
            1.0f
        } else {
            val t = ((speed - deadzone) / (tightZone - deadzone)).coerceIn(0f, 1f)
            t * (0.45f + 0.55f * t)
        }
        val vx = fx * gainMul
        val vy = fy * gainMul

        // Skala linear 1:1 ergonomis untuk layar 16:9 (45° putar horizontal ≈ lebar layar penuh di sens 1.2×)
        val sens = sensitivity.coerceIn(0.4f, 3.0f)
        val pxPerRadX = 2050f * sens
        val pxPerRadY = 1750f * sens
        val stepX = vx * dt * pxPerRadX
        val stepY = vy * dt * pxPerRadY
        remX += stepX
        remY += stepY
        if (clutchTouching) {
            clutchTravelPx += hypot(stepX, stepY)
            if (clutchTravelPx >= 8f) movedSinceClutch = true
        }

        // Sinkronisasi interval kirim ke hardware clock (7 ms -> tepat 100 Hz di sensor 200 Hz & 100 Hz tanpa beat-stutter)
        if (lastEmitNs != 0L && tsNs - lastEmitNs < 7_000_000L) return
        lastEmitNs = tsNs

        if (conn.supportsSubPixel()) {
            val ix4 = (remX * 4f).roundToInt()
            val iy4 = (remY * 4f).roundToInt()
            if (ix4 != 0 || iy4 != 0) {
                remX -= ix4 / 4f
                remY -= iy4 / 4f
                conn.mouseMoveLinear(ix4, iy4)
            }
        } else {
            val ix = remX.roundToInt()
            val iy = remY.roundToInt()
            if (ix != 0 || iy != 0) {
                remX -= ix
                remY -= iy
                conn.mouseMoveLinear(ix * 4, iy * 4)
            }
        }
    }
}
