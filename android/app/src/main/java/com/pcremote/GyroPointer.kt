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
import kotlin.math.hypot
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
 * Filter kecepatan sudut adaptif khusus Gyro Pointer (Magic Remote tuning v25.3):
 * - Memakai cutoff adaptif berbasis KECEPATAN sudut (bukan turunan/akselerasi) agar getaran mikro tangan
 *   (5–12 Hz, ±0.015–0.025 rad/s) teredam kuat di ~2.8 Hz (-11 dB) saat diam/membidik tombol kecil,
 *   lalu langsung terbuka mulus ke 13–250+ Hz (< 2 ms jeda) saat pergelangan digerakkan sengaja!
 * - Reversal snap aktif hanya di atas 0.08 rad/s (x*xPrev < -0.0064f) sehingga getaran bolak-balik mikro
 *   tidak mem-bypass filter, sementara balik arah sengaja tetap instan tanpa overshoot.
 */
private class FastGyroFilter(
    private val minCutoff: Float = 2.8f,
    private val speedKnee: Float = 0.022f,
    private val speedGain: Float = 180.0f,
) {
    private var xPrev = 0f
    private var initialized = false

    fun reset() {
        initialized = false
        xPrev = 0f
    }

    fun snap(x: Float) {
        initialized = true
        xPrev = x
    }

    private fun smoothingFactor(cutoff: Float, dt: Float): Float {
        val tau = 1f / (2f * PI.toFloat() * cutoff.coerceAtLeast(0.1f))
        return 1f / (1f + tau / dt)
    }

    fun filter(x: Float, dt: Float, speed2D: Float): Float {
        if (!initialized) {
            initialized = true
            xPrev = x
            return x
        }
        // Balik arah cepat yang disengaja (>= 0.08 rad/s) langsung snap tanpa rasa kenyal/overshoot
        if (x * xPrev < -0.0064f) {
            xPrev = x
            return x
        }
        val excess = (speed2D - speedKnee).coerceAtLeast(0f)
        val cutoff = (minCutoff + speedGain * excess).coerceAtMost(260f)
        val aX = smoothingFactor(cutoff, dt)
        val xHat = aX * x + (1f - aX) * xPrev
        xPrev = xHat
        return xHat
    }
}

/**
 * Engine Gyro Air Mouse / Pointer 360° gaya Magic Remote TV (v22.6):
 * - Fusi 6-sumbu bebas magnet (prioritas TYPE_GAME_ROTATION_VECTOR 100 Hz -> fallback TYPE_GRAVITY -> Accelerometer)
 *   + Gyro 200 Hz di thread sensor khusus dengan sinkronisasi hardware timestamp (nol beat-jitter).
 * - Kerangka laser-pointer 3D sejati (r = f × u_grav, yaw bebas roll = (r × f) / |f × u_grav|):
 *   adaptif penuh 0°–360° di segala posisi genggaman — layar ke atas, miring 45°, miring 90° ke kiri/kanan,
 *   layar menghadap ke bawah 180°, hingga ditegakkan vertikal 90° tanpa gimbal lock & tanpa roll cross-talk.
 * - Pemetaan sudut 1:1 LINEAR murni + jalur Input.MoveLinear Windows (bebas Enhance Pointer Precision & nol lag)
 *   + Precision Tightening kontinu tanpa jeda + mode bawaan Tahan Bidik anti-miss.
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
    private var gravY = 0f
    private var gravZ = 1f

    private var hasLastR = false
    private var lastRx = 1f
    private var lastRy = 0f
    private var lastRz = 0f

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
        // Prioritas 1: TYPE_GAME_ROTATION_VECTOR (fusi 6-sumbu hardware bebas gangguan magnet laptop/speaker)
        val orientSensor = manager.getDefaultSensor(Sensor.TYPE_GAME_ROTATION_VECTOR)
            ?: manager.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        synchronized(lock) {
            if (running) return true
            running = true
            usingUncalibrated = uncal
            hasGravitySample = false
            gravX = 0f; gravY = 0f; gravZ = 1f
            hasLastR = false
            lastRx = 1f; lastRy = 0f; lastRz = 0f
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

            // 5.000 us = 200 Hz (aman di Android 12–16 tanpa izin ekstra) + orientasi/gravitasi 100 Hz
            manager.registerListener(this, gyro, 5_000, h)
            if (orientSensor != null) {
                manager.registerListener(this, orientSensor, 10_000, h)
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
            hasLastR = false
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
            Sensor.TYPE_GAME_ROTATION_VECTOR -> {
                // Baris ke-3 matriks rotasi R dari kuaternion q = (x, y, z, w) -> vektor atas dunia (0,0,1) di koordinat HP
                val qx = event.values[0]
                val qy = event.values[1]
                val qz = event.values[2]
                val qw = if (event.values.size >= 4) {
                    event.values[3]
                } else {
                    sqrt((1f - qx * qx - qy * qy - qz * qz).coerceAtLeast(0f))
                }
                gravX = 2f * (qx * qz - qw * qy)
                gravY = 2f * (qy * qz + qw * qx)
                gravZ = 1f - 2f * (qx * qx + qy * qy)
                hasGravitySample = true
            }
            Sensor.TYPE_GRAVITY -> {
                val gx = event.values[0]
                val gy = event.values[1]
                val gz = event.values[2]
                val len = sqrt(gx * gx + gy * gy + gz * gz)
                if (len > 1.0f) {
                    gravX = gx / len
                    gravY = gy / len
                    gravZ = gz / len
                    hasGravitySample = true
                }
            }
            Sensor.TYPE_ACCELEROMETER -> {
                val ax = event.values[0]
                val ay = event.values[1]
                val az = event.values[2]
                val len = sqrt(ax * ax + ay * ay + az * az)
                if (len > 1.0f) {
                    val nx = ax / len
                    val ny = ay / len
                    val nz = az / len
                    if (!hasGravitySample) {
                        gravX = nx; gravY = ny; gravZ = nz
                        hasGravitySample = true
                    } else {
                        // Redam lonjakan percepatan linier saat pergelangan diayun cepat agar horizon tidak miring
                        val alpha = if (len in 7.0f..12.8f) 0.18f else 0.04f
                        val bx = gravX * (1f - alpha) + nx * alpha
                        val by = gravY * (1f - alpha) + ny * alpha
                        val bz = gravZ * (1f - alpha) + nz * alpha
                        val bLen = sqrt(bx * bx + by * by + bz * bz).coerceAtLeast(0.001f)
                        gravX = bx / bLen
                        gravY = by / bLen
                        gravZ = bz / bLen
                    }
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

        // Vektor ujung atas & kanan layar sesuai rotasi Display aktif (terkunci otomatis selama Gyro aktif)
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

        // Vektor atas dunia sejati (u) dari sensor fusi 6-sumbu (selalu ternormalisasi)
        var ux = 0f
        var uy = 0f
        var uz = 1f
        if (hasGravitySample) {
            val gLen = sqrt(gravX * gravX + gravY * gravY + gravZ * gravZ)
            if (gLen > 0.1f) {
                ux = gravX / gLen
                uy = gravY / gLen
                uz = gravZ / gLen
            }
        }

        // Kerangka 3D Laser Pointer 360° penuh:
        // fTop = (uScrX, uScrY, 0) adalah ujung atas HP yang diarahkan ke monitor (gaya remote TV).
        // rTop = fTop × u adalah sumbu kanan dunia sejati untuk SEMUA sudut roll 0°–360°
        // (layar ke atas, miring 45°, miring 90° ke kiri/kanan, hingga layar ke bawah 180°).
        val rTopX = uScrY * uz
        val rTopY = -uScrX * uz
        val rTopZ = uScrX * uy - uScrY * ux
        val rTopLen = sqrt(rTopX * rTopX + rTopY * rTopY + rTopZ * rTopZ)

        // Sumbu kanan (r) untuk gerak atas/bawah:
        // - Pitch -70°..+70° (rTopLen >= 0.35): murni rTop / rTopLen -> akurat 360° penuh!
        // - Mendekati tegak lurus vertikal 90° (rTopLen < 0.35): blend mulus ke rBack = (0,0,-1) × u = (uy, -ux, 0)
        //   agar bebas gimbal lock saat HP dipegang tegak lurus menghadap pengguna.
        var rx: Float
        var ry: Float
        var rz: Float
        if (rTopLen >= 0.35f) {
            rx = rTopX / rTopLen
            ry = rTopY / rTopLen
            rz = rTopZ / rTopLen
        } else {
            val rBackLen = sqrt(uy * uy + ux * ux)
            var bx = if (rBackLen > 0.1f) uy / rBackLen else rScrX
            var by = if (rBackLen > 0.1f) -ux / rBackLen else rScrY
            var bz = 0f
            // Jaga arah konsisten dengan posisi terakhir (atau sisi belakang saat layar menghadap ke bawah)
            if (hasLastR && (bx * lastRx + by * lastRy + bz * lastRz) < 0f) {
                bx = -bx; by = -by
            } else if (!hasLastR && uz < -0.05f) {
                bx = -bx; by = -by
            }
            val wTop = ((rTopLen - 0.12f) / (0.35f - 0.12f)).coerceIn(0f, 1f)
            if (wTop > 0f && rTopLen > 0.001f) {
                val tx = rTopX / rTopLen
                val ty = rTopY / rTopLen
                val tz = rTopZ / rTopLen
                rx = tx * wTop + bx * (1f - wTop)
                ry = ty * wTop + by * (1f - wTop)
                rz = tz * wTop + bz * (1f - wTop)
            } else {
                rx = bx; ry = by; rz = bz
            }
            // Pastikan tepat ortogonal terhadap u
            val dotRU = rx * ux + ry * uy + rz * uz
            rx -= ux * dotRU
            ry -= uy * dotRU
            rz -= uz * dotRU
            val rLen = sqrt(rx * rx + ry * ry + rz * rz)
            if (rLen > 0.001f) {
                rx /= rLen; ry /= rLen; rz /= rLen
            } else {
                rx = rScrX; ry = rScrY; rz = 0f
            }
        }
        lastRx = rx; lastRy = ry; lastRz = rz
        hasLastR = true

        // Sumbu yaw (gerak kiri/kanan) bebas roll cross-talk:
        // Di rentang remote (-49°..+49° pitch, rTopLen >= 0.65), proyeksikan yaw ke uPerp = r × fTop dibagi cos(pitch):
        // - Memutar horizontal dunia -> tepat 100% sensitivitas.
        // - Memelintir/menggelindingkan HP 360° di sekitar sumbu panjangnya -> tepat 0.000 drift!
        // Mendekati posisi vertikal (rTopLen < 0.65 -> 0.45), blend mulus ke vektor gravitasi penuh u agar nol amplifikasi noise.
        val wRollFree = ((rTopLen - 0.45f) / (0.65f - 0.45f)).coerceIn(0f, 1f)
        val rawWx: Float = if (wRollFree > 0f && rTopLen > 0.001f) {
            // uPerp = r × fTop (tegak lurus fTop dan r, dengan dot(u, uPerp) = rTopLen)
            val upx = -rz * uScrY
            val upy = rz * uScrX
            val upz = rx * uScrY - ry * uScrX
            val invCos = 1f / rTopLen.coerceAtLeast(0.45f)
            val wxRollFree = -(gx * upx + gy * upy + gz * upz) * invCos
            val wxWorld = -(gx * ux + gy * uy + gz * uz)
            wxRollFree * wRollFree + wxWorld * (1f - wRollFree)
        } else {
            -(gx * ux + gy * uy + gz * uz)
        }
        val rawWy = -(gx * rx + gy * ry + gz * rz)

        // Snap instan saat tangan benar-benar diam -> nol ekor inersia / nol overshoot
        val rawSpeed = hypot(rawWx, rawWy)
        if (rawSpeed < 0.010f) {
            filterX.snap(0f)
            filterY.snap(0f)
            remX *= 0.72f
            remY *= 0.72f
            return
        }

        val fx = filterX.filter(rawWx, dt, rawSpeed)
        val fy = filterY.filter(rawWy, dt, rawSpeed)

        // Precision Tightening kontinu + redaman getaran mikro (nol lag & nol rasa aneh):
        // - <= 0.014 rad/s (~0.8°/s): getaran diam tangan diredam total.
        // - 0.014..0.115 rad/s (~0.8°–6.6°/s): kurva halus menahan tremor saat hover tombol kecil.
        // - >= 0.115 rad/s: 100% 1:1 LINEAR murni gaya Magic Remote TV (feel identik, nol distorsi).
        val speed = hypot(fx, fy)
        val deadzone = 0.014f
        if (speed <= deadzone) {
            remX *= 0.80f
            remY *= 0.80f
            return
        }
        val tightZone = 0.115f
        val gainMul = if (speed >= tightZone) {
            1.0f
        } else {
            val t = ((speed - deadzone) / (tightZone - deadzone)).coerceIn(0f, 1f)
            t * t * (0.35f + 0.65f * t)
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

        // Jangkar mikro saat hampir diam (< 0.036 rad/s): tahan osilasi sub-piksel < 1.35 px agar kursor tidak bergetar 1 px
        if (speed < 0.036f && hypot(remX, remY) < 1.35f) {
            remX *= 0.85f
            remY *= 0.85f
            return
        }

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
