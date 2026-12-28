package com.pcremote

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaCodec
import android.media.MediaFormat
import android.os.Build
import android.os.Process
import android.os.SystemClock
import android.view.Surface
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.locks.LockSupport
import javax.net.SocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import kotlin.math.abs

data class ScreenFrame(
    val image: ImageBitmap,
    val width: Int,
    val height: Int,
    val seq: Long,
)

/** SocketFactory TCP_NODELAY khusus stream layar agar frame biner langsung dikirim/diterima tanpa tahanan Nagle. */
private class FastScreenSocketFactory(private val base: SocketFactory) : SocketFactory() {
    private fun tune(s: Socket): Socket = s.apply {
        runCatching { tcpNoDelay = true }
        runCatching { keepAlive = true }
        runCatching { receiveBufferSize = 1048576 }
    }
    override fun createSocket(): Socket = tune(base.createSocket())
    override fun createSocket(host: String, port: Int): Socket = tune(base.createSocket(host, port))
    override fun createSocket(host: String, port: Int, localHost: InetAddress, localPort: Int): Socket =
        tune(base.createSocket(host, port, localHost, localPort))
    override fun createSocket(host: InetAddress, port: Int): Socket = tune(base.createSocket(host, port))
    override fun createSocket(address: InetAddress, port: Int, localAddress: InetAddress, localPort: Int): Socket =
        tune(base.createSocket(address, port, localAddress, localPort))
}

/**
 * Klien streaming layar Windows -> Android v18.0:
 * - Jalur utama: Hardware H.264 (PSH1) via MediaCodec Low-Latency langsung ke TextureView Surface (1080p 60 FPS).
 * - Jalur cadangan otomatis: JPEG (PSC1) triple-buffered RGB_565 Bitmap bila PC versi lama atau MediaCodec gagal.
 * - Berjalan di koneksi TLS WebSocket TERPISAH agar tidak pernah mengganggu trackpad, tombol, atau Speaker HP.
 */
class ScreenStreamClient(
    private val ctx: Context,
    private val scope: CoroutineScope,
) {
    val frame = MutableStateFlow<ScreenFrame?>(null)
    val connected = MutableStateFlow(false)
    val isH264 = MutableStateFlow(false)
    val hasVideoFrame = MutableStateFlow(false)
    val videoSize = MutableStateFlow(Pair(1920, 1080))
    val fps = MutableStateFlow(0)
    val serverMode = MutableStateFlow("")
    val activeMonitor = MutableStateFlow(0)
    @Volatile private var targetMon = 0
    fun currentMonitor(): Int = targetMon

    private class JpegPkt(val w: Int, val h: Int, val seq: Long, val data: ByteArray)
    private class H264Pkt(val w: Int, val h: Int, val seq: Long, val isIdr: Boolean, val data: ByteArray)

    // ---- JPEG fallback state ----
    private val jpegLock = Object()
    private var pendingJpeg: JpegPkt? = null

    // ---- Hardware H.264 MediaCodec state ----
    private val h264QueueLock = Object()
    private val h264Queue = ArrayDeque<H264Pkt>(8)
    private val codecLock = Object()
    private var activeSurface: Surface? = null
    @Volatile private var mediaCodec: MediaCodec? = null
    private var codecW = 0
    private var codecH = 0
    private var cachedSps: ByteArray? = null
    private var cachedPps: ByteArray? = null
    @Volatile private var h264NeedIdr = true
    @Volatile private var h264SessionFailed = false
    @Volatile private var forceJpegMode = false
    @Volatile private var lastIdrReqAt = 0L

    fun setForceJpeg(force: Boolean) {
        val prev = forceJpegMode
        forceJpegMode = force
        if (force && isH264.value) {
            triggerJpegFallback()
        } else if (!force && prev) {
            h264SessionFailed = false
        }
    }

    @Volatile private var decoding = false
    private var jpegThread: Thread? = null
    private var h264Thread: Thread? = null

    private val gen = AtomicInteger(0)
    private var job: Job? = null
    @Volatile private var activeWs: WebSocket? = null
    @Volatile private var lastRxAt = 0L
    @Volatile private var streamMode: StreamMode = StreamMode.BALANCED
    @Volatile private var lastH264RxMs = 0L
    @Volatile private var lastH264TxMs = -1
    private val rxAckCounter = AtomicInteger(0)
    var onJitterSample: ((Int) -> Unit)? = null

    fun setStreamMode(mode: StreamMode) {
        val eff = if (mode == StreamMode.AUTO) StreamMode.BALANCED else mode
        streamMode = eff
        activeWs?.send("{\"t\":\"stream.mode\",\"mode\":\"${eff.key}\"}")
    }

    private fun targetBufferFrames(): Int = if (targetMon == 1) {
        when (streamMode) {
            StreamMode.REALTIME -> 0
            StreamMode.BALANCED, StreamMode.AUTO -> 1   // ~16.7 ms (1 VSync) agar kursor Monitor #2 responsif & mulus
            StreamMode.SMOOTH -> 3                      // ~50 ms bantalan halus tanpa delay kursor 150 ms
        }
    } else {
        when (streamMode) {
            StreamMode.REALTIME -> 0
            StreamMode.BALANCED, StreamMode.AUTO -> 3   // ~50 ms bantalan pacing halus
            StreamMode.SMOOTH -> 7                      // ~117 ms bantalan pacing ultra-halus
        }
    }

    private fun maxQueueFrames(): Int = when (streamMode) {
        StreamMode.REALTIME -> 8
        StreamMode.BALANCED, StreamMode.AUTO -> 18
        StreamMode.SMOOTH -> 30
    }

    private fun buildClient(host: String, fp: String?, useWifiBind: Boolean): OkHttpClient {
        val trust = PinTrust(fp)
        val sc = SSLContext.getInstance("TLS")
        sc.init(null, arrayOf<TrustManager>(trust), null)
        val rawFactory = Net.networkForHost(ctx, host, useWifiBind)?.socketFactory ?: SocketFactory.getDefault()
        return OkHttpClient.Builder()
            .dispatcher(Dispatcher().apply { maxRequests = 16; maxRequestsPerHost = 16 })
            .socketFactory(FastScreenSocketFactory(rawFactory))
            .sslSocketFactory(sc.socketFactory, trust)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(4000, TimeUnit.MILLISECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(8000, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    fun isRunning(): Boolean = job?.isActive == true

    private fun applySurfaceFrameRate(surface: Surface) {
        if (!surface.isValid) return
        // Kunci refresh rate layar ke 60 Hz (Android 11+ / Xiaomi 14T LTPO) agar bebas micro-judder & hemat baterai
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            runCatching {
                surface.setFrameRate(
                    60f,
                    Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE,
                    Surface.CHANGE_FRAME_RATE_ONLY_IF_SEAMLESS,
                )
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            runCatching {
                surface.setFrameRate(60f, Surface.FRAME_RATE_COMPATIBILITY_FIXED_SOURCE)
            }
        }
    }

    /** Dipanggil saat ukuran/orientasi TextureView berubah (mis. Landscape <-> Portrait) agar LTPO tetap terkunci 60 Hz. */
    fun refreshSurfaceFrameRate(surface: Surface) {
        applySurfaceFrameRate(surface)
    }

    /** Dipanggil saat TextureView Surface tersedia (termasuk setelah rotasi atau masuk/keluar layar penuh). */
    fun attachSurface(surface: Surface) {
        applySurfaceFrameRate(surface)
        synchronized(codecLock) {
            if (activeSurface === surface) return
            releaseCodecLocked()
            activeSurface = surface
            h264NeedIdr = true
            hasVideoFrame.value = false
        }
        synchronized(h264QueueLock) {
            h264Queue.clear()
            h264QueueLock.notifyAll()
        }
        if (isH264.value) requestIdrNow(force = true)
    }

    /** Dipanggil sinkron dari onSurfaceTextureDestroyed SEBELUM Surface dihancurkan agar MediaCodec bebas crash. */
    fun detachSurface(surface: Surface) {
        synchronized(codecLock) {
            if (activeSurface !== surface) return
            releaseCodecLocked()
            activeSurface = null
            hasVideoFrame.value = false
        }
    }

    private fun releaseCodecLocked() {
        val mc = mediaCodec
        mediaCodec = null
        codecW = 0
        codecH = 0
        if (mc != null) {
            runCatching { mc.stop() }
            runCatching { mc.release() }
        }
    }

    private fun requestIdrNow(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastIdrReqAt < 350L) return
        lastIdrReqAt = now
        activeWs?.send("{\"t\":\"s.idr\"}")
    }

    private fun triggerJpegFallback() {
        h264SessionFailed = true
        isH264.value = false
        hasVideoFrame.value = false
        synchronized(codecLock) { releaseCodecLocked() }
        synchronized(h264QueueLock) { h264Queue.clear() }
        activeWs?.send("{\"t\":\"s.fallback\",\"codec\":\"jpeg\"}")
    }

    @Synchronized
    fun start(
        host: String,
        port: Int,
        fp: String,
        deviceId: String,
        token: String,
        preferWifiBind: Boolean = true,
        mon: Int = 0,
    ) {
        stop(clearFrame = targetMon != mon)
        if (host.isBlank() || deviceId.isBlank() || token.isBlank()) return

        targetMon = mon
        activeMonitor.value = mon
        val myGen = gen.incrementAndGet()
        h264SessionFailed = false
        h264NeedIdr = true
        lastH264RxMs = 0L
        lastH264TxMs = -1
        rxAckCounter.set(0)
        decoding = true

        val jt = Thread({ jpegDecodeLoop() }, "pcremote-screen-jpeg").apply {
            isDaemon = true
            start()
        }
        val ht = Thread({ h264DecodeLoop() }, "pcremote-screen-h264").apply {
            isDaemon = true
            start()
        }
        jpegThread = jt
        h264Thread = ht

        job = scope.launch {
            runLoop(myGen, host, port, fp, deviceId, token, preferWifiBind, mon)
        }
    }

    @Synchronized
    fun stop(clearFrame: Boolean = true) {
        gen.incrementAndGet()
        job?.cancel()
        job = null
        val w = activeWs; activeWs = null
        w?.cancel()
        connected.value = false

        decoding = false
        synchronized(jpegLock) {
            pendingJpeg = null
            jpegLock.notifyAll()
        }
        synchronized(h264QueueLock) {
            h264Queue.clear()
            h264QueueLock.notifyAll()
        }

        val jt = jpegThread; jpegThread = null
        val ht = h264Thread; h264Thread = null
        jt?.interrupt()
        ht?.interrupt()
        if (jt != null && jt !== Thread.currentThread()) runCatching { jt.join(150) }
        if (ht != null && ht !== Thread.currentThread()) runCatching { ht.join(250) }

        synchronized(codecLock) { releaseCodecLocked() }

        if (clearFrame) {
            frame.value = null
            isH264.value = false
            hasVideoFrame.value = false
            fps.value = 0
            serverMode.value = ""
            cachedSps = null
            cachedPps = null
        }
    }

    private fun enqueueBinary(bytes: ByteArray) {
        if (!decoding || bytes.size <= 12) return
        val b0 = bytes[0].toInt()
        val b1 = bytes[1].toInt()
        val b2 = bytes[2].toInt()
        val b3 = bytes[3].toInt()

        // ---- Paket H.264 (PSH1, header 16 byte) ----
        if (b0 == 'P'.code && b1 == 'S'.code && b2 == 'H'.code && b3 == '1'.code && bytes.size > 16) {
            if (h264SessionFailed || forceJpegMode) return
            val w = (bytes[4].toInt() and 0xFF) or ((bytes[5].toInt() and 0xFF) shl 8)
            val h = (bytes[6].toInt() and 0xFF) or ((bytes[7].toInt() and 0xFF) shl 8)
            val seq = ((bytes[8].toLong() and 0xFFL)) or
                ((bytes[9].toLong() and 0xFFL) shl 8) or
                ((bytes[10].toLong() and 0xFFL) shl 16) or
                ((bytes[11].toLong() and 0xFFL) shl 24)
            val flags = bytes[12].toInt() and 0xFF
            val isIdr = (flags and 1) != 0
            val hasTxTs = (flags and 4) != 0
            val txMs = if (hasTxTs) {
                (bytes[14].toInt() and 0xFF) or ((bytes[15].toInt() and 0xFF) shl 8)
            } else {
                -1
            }
            if (w !in 64..4096 || h !in 64..4096) return

            if (!isH264.value) isH264.value = true
            // Ukur jitter transit jaringan sejati (RFC 3550: |rxGap - txGap|) agar jeda diam kursor tidak dianggap jitter!
            val rxNow = SystemClock.elapsedRealtime()
            val prevRx = lastH264RxMs
            val prevTx = lastH264TxMs
            lastH264RxMs = rxNow
            lastH264TxMs = txMs
            if (prevRx > 0L) {
                val rxGap = rxNow - prevRx
                if (hasTxTs && prevTx >= 0) {
                    val txGap = (txMs - prevTx) and 0xFFFF
                    if (txGap in 1..250 && rxGap in 0L..400L) {
                        onJitterSample?.invoke(abs(rxGap - txGap).toInt().coerceAtMost(200))
                    }
                } else if (rxGap in 1L..45L) {
                    onJitterSample?.invoke(abs(rxGap - 17L).toInt().coerceAtMost(200))
                }
            }
            // Kirim ACK segera saat tiba agar Windows mengukur RTT jaringan murni (bukan delay buffer playout!)
            val ackN = rxAckCounter.incrementAndGet()
            if (isIdr || (ackN and 1) == 0) {
                activeWs?.send("{\"t\":\"s.ack\",\"s\":$seq}")
            }

            val targetF = targetBufferFrames()
            val maxQ = maxQueueFrames()
            var needIdr = false
            synchronized(h264QueueLock) {
                if (isIdr) {
                    // Di mode Realtime atau saat butuh IDR/antrean menumpuk, bersihkan antrean usang.
                    // Di mode Seimbang/Mulus saat aliran sehat, antrekan IDR secara FIFO agar gambar tidak melompat!
                    if (targetF == 0 || h264NeedIdr || h264Queue.size > targetF + 6) {
                        h264Queue.clear()
                    }
                    h264Queue.addLast(H264Pkt(w, h, seq, true, bytes))
                } else if (h264Queue.size >= maxQ) {
                    // Antrean penuh: bersihkan semua & minta IDR baru (jangan buang 1 P-frame di tengah!)
                    h264Queue.clear()
                    h264NeedIdr = true
                    needIdr = true
                } else {
                    h264Queue.addLast(H264Pkt(w, h, seq, false, bytes))
                }
                h264QueueLock.notify()
            }
            if (needIdr) requestIdrNow()
            return
        }

        // ---- Paket JPEG fallback (PSC1, header 12 byte) ----
        if (b0 == 'P'.code && b1 == 'S'.code && b2 == 'C'.code && b3 == '1'.code) {
            val w = (bytes[4].toInt() and 0xFF) or ((bytes[5].toInt() and 0xFF) shl 8)
            val h = (bytes[6].toInt() and 0xFF) or ((bytes[7].toInt() and 0xFF) shl 8)
            val seq = ((bytes[8].toLong() and 0xFFL)) or
                ((bytes[9].toLong() and 0xFFL) shl 8) or
                ((bytes[10].toLong() and 0xFFL) shl 16) or
                ((bytes[11].toLong() and 0xFFL) shl 24)
            if (w !in 64..4096 || h !in 64..4096) return

            if (isH264.value) {
                isH264.value = false
                hasVideoFrame.value = false
                synchronized(codecLock) { releaseCodecLocked() }
            }
            synchronized(jpegLock) {
                pendingJpeg = JpegPkt(w, h, seq, bytes)
                jpegLock.notify()
            }
        }
    }

    /** Memindai SPS (NAL 7) dan PPS (NAL 8) pada aliran Annex-B untuk konfigurasi csd-0/csd-1 MediaCodec. */
    private fun extractSpsPps(data: ByteArray, offset: Int, length: Int) {
        val end = offset + length
        var i = offset
        while (i + 3 < end) {
            val scLen = when {
                data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 1 -> 3
                i + 3 < end && data[i].toInt() == 0 && data[i + 1].toInt() == 0 && data[i + 2].toInt() == 0 && data[i + 3].toInt() == 1 -> 4
                else -> 0
            }
            if (scLen == 0) {
                i++
                continue
            }
            val nalStart = i + scLen
            if (nalStart >= end) break
            val nalType = data[nalStart].toInt() and 0x1F

            var next = nalStart + 1
            while (next + 2 < end) {
                if (data[next].toInt() == 0 && data[next + 1].toInt() == 0 &&
                    (data[next + 2].toInt() == 1 || (next + 3 < end && data[next + 2].toInt() == 0 && data[next + 3].toInt() == 1))
                ) break
                next++
            }
            if (next + 2 >= end) next = end
            val nalLen = next - nalStart

            if (nalType == 7 && nalLen > 0) {
                cachedSps = ByteArray(4 + nalLen).also {
                    it[3] = 1
                    System.arraycopy(data, nalStart, it, 4, nalLen)
                }
            } else if (nalType == 8 && nalLen > 0) {
                cachedPps = ByteArray(4 + nalLen).also {
                    it[3] = 1
                    System.arraycopy(data, nalStart, it, 4, nalLen)
                }
            }
            i = next
        }
    }

    private fun configureCodecLocked(w: Int, h: Int, surface: Surface): MediaCodec? {
        releaseCodecLocked()
        val sps = cachedSps
        val pps = cachedPps

        fun tryBuild(lowLatency: Boolean): MediaCodec? {
            var mc: MediaCodec? = null
            return try {
                mc = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_VIDEO_AVC)
                val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                    setInteger(MediaFormat.KEY_MAX_INPUT_SIZE, maxOf(w * h, 1536 * 1024))
                    if (sps != null) setByteBuffer("csd-0", ByteBuffer.wrap(sps))
                    if (pps != null) setByteBuffer("csd-1", ByteBuffer.wrap(pps))
                    if (lowLatency) {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                            setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                        }
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                            setInteger(MediaFormat.KEY_OPERATING_RATE, 60)
                        }
                        setInteger(MediaFormat.KEY_FRAME_RATE, 60)
                        setInteger(MediaFormat.KEY_PRIORITY, 0)
                    }
                }
                mc.configure(fmt, surface, null, 0)
                mc.start()
                mc
            } catch (_: Throwable) {
                runCatching { mc?.release() }
                null
            }
        }

        val mc = tryBuild(lowLatency = true) ?: tryBuild(lowLatency = false) ?: return null
        applySurfaceFrameRate(surface)
        mediaCodec = mc
        codecW = w
        codecH = h
        videoSize.value = Pair(w, h)
        return mc
    }

    private fun h264DecodeLoop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
        val bufInfo = MediaCodec.BufferInfo()
        var ptsUs = 0L
        var consecErrors = 0
        var fpsCount = 0
        var fpsWindowStart = SystemClock.elapsedRealtime()
        var lastBeatNs = 0L
        var codecInFlight = 0
        var emptyDrainAttempts = 0
        var waitFirstSince = 0L
        var waitIdrRetries = 0

        fun drainOutputs(mc: MediaCodec, pktW: Int, pktH: Int, firstTimeoutUs: Long): Int {
            var latestOutIdx = -1
            var drained = 0
            var timeoutUs = firstTimeoutUs
            while (true) {
                val outIdx = mc.dequeueOutputBuffer(bufInfo, timeoutUs)
                timeoutUs = 0L
                if (outIdx >= 0) {
                    if (latestOutIdx >= 0) {
                        mc.releaseOutputBuffer(latestOutIdx, false)
                    }
                    latestOutIdx = outIdx
                    drained++
                } else if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = runCatching { mc.outputFormat }.getOrNull()
                    if (of != null) {
                        val ow = if (of.containsKey("crop-right") && of.containsKey("crop-left")) {
                            of.getInteger("crop-right") - of.getInteger("crop-left") + 1
                        } else {
                            pktW
                        }
                        val oh = if (of.containsKey("crop-bottom") && of.containsKey("crop-top")) {
                            of.getInteger("crop-bottom") - of.getInteger("crop-top") + 1
                        } else {
                            pktH
                        }
                        if (ow in 64..4096 && oh in 64..4096) {
                            videoSize.value = Pair(ow, oh)
                        }
                    }
                } else {
                    break
                }
            }
            if (latestOutIdx >= 0) {
                mc.releaseOutputBuffer(latestOutIdx, true)
                if (!hasVideoFrame.value) hasVideoFrame.value = true
                fpsCount++
                val nowMs = SystemClock.elapsedRealtime()
                val elapsed = nowMs - fpsWindowStart
                if (elapsed >= 1000L) {
                    fps.value = ((fpsCount * 1000L) / elapsed).toInt()
                    fpsCount = 0
                    fpsWindowStart = nowMs
                }
            }
            return drained
        }

        try {
            while (decoding) {
                var queuedAfter = 0
                val pkt = synchronized(h264QueueLock) {
                    if (decoding && h264Queue.isEmpty()) {
                        val waitMs = if ((!hasVideoFrame.value || codecInFlight > 0) && mediaCodec != null) 6L else 2000L
                        h264QueueLock.wait(waitMs)
                    }
                    if (!decoding || h264Queue.isEmpty()) null
                    else {
                        val p = h264Queue.removeFirst()
                        queuedAfter = h264Queue.size
                        p
                    }
                }
                if (pkt == null) {
                    if (!decoding || h264SessionFailed || !isH264.value) continue
                    // Kuras frame tersisa di MediaCodec (termasuk frame terakhir saat kursor berhenti!)
                    var askIdr = false
                    var doFb = false
                    synchronized(codecLock) {
                        val mc = mediaCodec
                        val surf = activeSurface
                        if (mc != null && surf != null && surf.isValid && (!hasVideoFrame.value || codecInFlight > 0)) {
                            val d = runCatching { drainOutputs(mc, codecW, codecH, 0L) }.getOrDefault(0)
                            if (d > 0) {
                                codecInFlight = (codecInFlight - d).coerceAtLeast(0)
                                emptyDrainAttempts = 0
                                consecErrors = 0
                                waitFirstSince = 0L
                                waitIdrRetries = 0
                            } else if (codecInFlight > 0) {
                                emptyDrainAttempts++
                                if (emptyDrainAttempts >= 8) {
                                    // Decoder menahan frame / paket non-display: kembali tidur 2000ms (0% CPU idle)
                                    codecInFlight = 0
                                    emptyDrainAttempts = 0
                                }
                            }
                        }
                        if (connected.value && surf != null && surf.isValid && !hasVideoFrame.value) {
                            val now = SystemClock.elapsedRealtime()
                            if (waitFirstSince == 0L) {
                                waitFirstSince = now
                            } else {
                                val waited = now - waitFirstSince
                                if (waited > 4200L) {
                                    doFb = true
                                } else if ((waited > 1200L && waitIdrRetries == 0) || (waited > 2500L && waitIdrRetries == 1)) {
                                    waitIdrRetries++
                                    askIdr = true
                                }
                            }
                        } else {
                            waitFirstSince = 0L
                            waitIdrRetries = 0
                        }
                    }
                    if (doFb) triggerJpegFallback()
                    else if (askIdr) requestIdrNow(force = true)
                    continue
                }
                val moreQueued = queuedAfter > 0
                emptyDrainAttempts = 0

                if (h264SessionFailed) continue
                val payloadLen = pkt.data.size - 16
                if (payloadLen <= 4) continue

                if (pkt.isIdr) extractSpsPps(pkt.data, 16, payloadLen)

                // Playout pacing responsif tanpa starvation 48.7 FPS:
                // - Setelah diam (> 120 ms) atau frame tunggal normal: tampil instan 0 ms
                // - Saat burst TCP datang beruntun: sebar mulus pada irama 60.00 Hz agar tidak saling menimpa di 1 VSync
                val targetF = targetBufferFrames()
                val nowNs = System.nanoTime()
                val sincePrevNs = if (lastBeatNs == 0L) Long.MAX_VALUE else nowNs - lastBeatNs
                if (sincePrevNs > 120_000_000L) {
                    lastBeatNs = nowNs
                } else {
                    if (targetF > 0 || queuedAfter > 0) {
                        val paceNs = when {
                            queuedAfter == 0 -> if (sincePrevNs < 14_500_000L) 16_200_000L else 0L
                            targetF == 0 -> if (queuedAfter <= 2) 15_500_000L else 12_000_000L
                            queuedAfter < targetF -> 17_000_000L
                            queuedAfter <= targetF + 1 -> 16_666_667L
                            queuedAfter <= targetF + 4 -> 14_500_000L
                            else -> 11_000_000L
                        }
                        if (paceNs > 0L) {
                            val dueNs = lastBeatNs + paceNs
                            val waitNs = dueNs - nowNs
                            if (waitNs in 400_000L..18_000_000L && decoding) {
                                LockSupport.parkNanos(waitNs)
                                lastBeatNs = dueNs
                            } else {
                                lastBeatNs = nowNs
                            }
                        } else {
                            lastBeatNs = nowNs
                        }
                    } else {
                        lastBeatNs = nowNs
                    }
                }
                if (!decoding) break

                var needFallback = false
                var wantIdr = false
                var decodedOk = false
                var codecReconfigured = false

                synchronized(codecLock) {
                    val surf = activeSurface
                    if (surf == null || !surf.isValid) {
                        h264NeedIdr = true
                        return@synchronized
                    }
                    if (h264NeedIdr && !pkt.isIdr) {
                        wantIdr = true
                        return@synchronized
                    }

                    try {
                        var mc = mediaCodec
                        if (mc == null || codecW != pkt.w || codecH != pkt.h) {
                            if (!pkt.isIdr) {
                                h264NeedIdr = true
                                wantIdr = true
                                return@synchronized
                            }
                            mc = configureCodecLocked(pkt.w, pkt.h, surf)
                            if (mc == null) {
                                consecErrors++
                                if (consecErrors >= 3) needFallback = true
                                else wantIdr = true
                                return@synchronized
                            }
                            codecInFlight = 0
                            codecReconfigured = true
                        }

                        // Kuras output siap secara non-blocking SEBELUM mengisi input baru
                        val preDrained = drainOutputs(mc, pkt.w, pkt.h, 0L)
                        if (preDrained > 0) {
                            codecInFlight = (codecInFlight - preDrained).coerceAtLeast(0)
                            consecErrors = 0
                            decodedOk = true
                        }

                        val inIdx = mc.dequeueInputBuffer(8_000L)
                        if (inIdx >= 0) {
                            val inBuf = mc.getInputBuffer(inIdx)
                            if (inBuf != null && inBuf.capacity() >= payloadLen) {
                                inBuf.clear()
                                inBuf.put(pkt.data, 16, payloadLen)
                                ptsUs += 16_667L
                                val flags = if (pkt.isIdr) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                                mc.queueInputBuffer(inIdx, 0, payloadLen, ptsUs, flags)
                                codecInFlight++
                                h264NeedIdr = false
                            } else {
                                mc.queueInputBuffer(inIdx, 0, 0, ptsUs, 0)
                            }
                        }

                        // Tunggu singkat (<= 8 ms) bila belum ada frame tampil di VSync ini agar frame baru
                        // langsung muncul tanpa tertahan 16.67 ms di dalam MediaCodec!
                        if (!decodedOk) {
                            val postTimeoutUs = when {
                                !hasVideoFrame.value || codecReconfigured -> 35_000L
                                !moreQueued -> 8_000L
                                else -> 0L
                            }
                            val postDrained = drainOutputs(mc, pkt.w, pkt.h, postTimeoutUs)
                            if (postDrained > 0) {
                                codecInFlight = (codecInFlight - postDrained).coerceAtLeast(0)
                                consecErrors = 0
                                decodedOk = true
                            }
                        }
                        if (decodedOk) {
                            waitFirstSince = 0L
                            waitIdrRetries = 0
                        }
                    } catch (_: Throwable) {
                        releaseCodecLocked()
                        codecInFlight = 0
                        h264NeedIdr = true
                        consecErrors++
                        if (consecErrors >= 3) needFallback = true
                        else wantIdr = true
                    }
                }
                if (codecReconfigured) {
                    lastBeatNs = System.nanoTime()
                }

                if (needFallback) {
                    triggerJpegFallback()
                } else if (wantIdr) {
                    requestIdrNow()
                }
            }
        } catch (_: InterruptedException) {
        } finally {
            synchronized(codecLock) { releaseCodecLocked() }
        }
    }

    private fun jpegDecodeLoop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
        val pool = arrayOfNulls<Bitmap>(3)
        var slot = 0
        var localSeq = 0L
        var fpsCount = 0
        var fpsWindowStart = SystemClock.elapsedRealtime()

        try {
            while (decoding) {
                val pkt = synchronized(jpegLock) {
                    while (decoding && pendingJpeg == null) {
                        jpegLock.wait(250)
                    }
                    val p = pendingJpeg
                    pendingJpeg = null
                    p
                } ?: continue

                val reuse = pool[slot]
                val opts = BitmapFactory.Options().apply {
                    inPreferredConfig = Bitmap.Config.RGB_565
                    inMutable = true
                    if (reuse != null && !reuse.isRecycled &&
                        reuse.width == pkt.w && reuse.height == pkt.h &&
                        reuse.config == Bitmap.Config.RGB_565
                    ) {
                        inBitmap = reuse
                    }
                }

                var bmp = runCatching {
                    BitmapFactory.decodeByteArray(pkt.data, 12, pkt.data.size - 12, opts)
                }.getOrNull()

                if (bmp == null && opts.inBitmap != null) {
                    opts.inBitmap = null
                    bmp = runCatching {
                        BitmapFactory.decodeByteArray(pkt.data, 12, pkt.data.size - 12, opts)
                    }.getOrNull()
                }

                if (bmp != null && decoding) {
                    pool[slot] = bmp
                    slot = (slot + 1) % pool.size
                    frame.value = ScreenFrame(bmp.asImageBitmap(), bmp.width, bmp.height, ++localSeq)
                    fpsCount++
                    val nowMs = SystemClock.elapsedRealtime()
                    val elapsed = nowMs - fpsWindowStart
                    if (elapsed >= 1000L) {
                        fps.value = ((fpsCount * 1000L) / elapsed).toInt()
                        fpsCount = 0
                        fpsWindowStart = nowMs
                    }
                }
                if (decoding) {
                    activeWs?.send("{\"t\":\"s.ack\",\"s\":${pkt.seq}}")
                }
            }
        } catch (_: InterruptedException) {
        } finally {
            for (i in pool.indices) pool[i] = null
        }
    }

    private suspend fun runLoop(
        myGen: Int,
        host: String,
        port: Int,
        fp: String,
        deviceId: String,
        token: String,
        preferWifiBind: Boolean,
        mon: Int,
    ) {
        var fails = 0
        while (gen.get() == myGen) {
            currentCoroutineContext().ensureActive()
            val closed = CompletableDeferred<Unit>()
            val ready = CompletableDeferred<Boolean>()
            val useWifiBind = if (fails % 2 == 0) preferWifiBind else !preferWifiBind
            val http = runCatching { buildClient(host, fp, useWifiBind) }.getOrNull()
            if (http == null) {
                fails++
                delay(minOf(800L * fails, 3000L))
                continue
            }

            val codecsArr = if (h264SessionFailed || forceJpegMode) JSONArray(listOf("jpeg")) else JSONArray(listOf("h264", "jpeg"))
            val subMsg = JSONObject()
                .put("t", "screen.sub")
                .put("id", deviceId)
                .put("token", token)
                .put("codecs", codecsArr)
                .put("mon", mon)
                .toString()

            val req = Request.Builder().url("https://$host:$port/").build()
            val sock = http.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    lastRxAt = SystemClock.elapsedRealtime()
                    webSocket.send(subMsg)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    lastRxAt = SystemClock.elapsedRealtime()
                    val o = runCatching { JSONObject(text) }.getOrNull() ?: return
                    when (o.optString("t")) {
                        "screen.ok" -> {
                            val c = o.optString("codec", "jpeg")
                            val m = o.optString("mode", "")
                            if (m.isNotBlank()) serverMode.value = m
                            val useH = c == "h264" && !h264SessionFailed && !forceJpegMode
                            isH264.value = useH
                            webSocket.send("{\"t\":\"stream.mode\",\"mode\":\"${streamMode.key}\"}")
                            if (useH) {
                                h264NeedIdr = true
                                webSocket.send("{\"t\":\"s.idr\"}")
                            }
                            ready.complete(true)
                        }
                        "screen.codec" -> {
                            val m = o.optString("mode", "")
                            if (m.isNotBlank()) serverMode.value = m
                            if (o.optString("codec") == "jpeg") {
                                isH264.value = false
                                hasVideoFrame.value = false
                                synchronized(codecLock) { releaseCodecLocked() }
                            }
                        }
                        "auth" -> if (!o.optBoolean("ok")) ready.complete(false)
                    }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    lastRxAt = SystemClock.elapsedRealtime()
                    if (!ready.isCompleted) ready.complete(true)
                    enqueueBinary(bytes.toByteArray())
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                    end()
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = end()

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = end()

                private fun end() {
                    ready.complete(false)
                    closed.complete(Unit)
                }
            })

            if (gen.get() != myGen) {
                sock.cancel()
                runCatching { http.dispatcher.cancelAll() }
                runCatching { http.connectionPool.evictAll() }
                runCatching { http.dispatcher.executorService.shutdown() }
                return
            }
            activeWs = sock
            try {
                val ok = withTimeoutOrNull(4500) { ready.await() } == true
                if (!ok) {
                    sock.cancel()
                    fails++
                    if (gen.get() == myGen) connected.value = false
                    delay(minOf(600L * fails, 2500L))
                    continue
                }
                fails = 0
                if (gen.get() == myGen) connected.value = true
                lastRxAt = SystemClock.elapsedRealtime()

                coroutineScope {
                    val pinger = launch {
                        var lastPingSentAt = 0L
                        var missedPings = 0
                        while (true) {
                            delay(4000)
                            if (lastPingSentAt > 0L) {
                                if (lastRxAt >= lastPingSentAt) {
                                    missedPings = 0
                                } else {
                                    missedPings++
                                    if (missedPings >= 4) {
                                        sock.cancel()
                                        closed.complete(Unit)
                                        break
                                    }
                                }
                            }
                            lastPingSentAt = SystemClock.elapsedRealtime()
                            if (!sock.send("{\"t\":\"ping\"}")) {
                                sock.cancel()
                                closed.complete(Unit)
                                break
                            }
                        }
                    }
                    closed.await()
                    pinger.cancel()
                }
            } catch (ce: CancellationException) {
                sock.cancel()
                throw ce
            } finally {
                if (gen.get() == myGen) connected.value = false
                if (activeWs === sock) activeWs = null
                sock.cancel()
                runCatching { http.dispatcher.cancelAll() }
                runCatching { http.connectionPool.evictAll() }
                runCatching { http.dispatcher.executorService.shutdown() }
            }
            if (gen.get() == myGen) delay(350)
        }
    }
}
