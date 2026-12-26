package com.pcremote

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.Image
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.camera.core.ImageProxy
import kotlinx.coroutines.flow.MutableStateFlow
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString.Companion.toByteString
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager

/** SocketFactory TCP_NODELAY + QoS rendah-latensi khusus sub-kanal webcam.sub (Android -> Windows). */
private class FastWebcamSocketFactory(private val base: SocketFactory) : SocketFactory() {
    private fun tune(s: Socket): Socket = s.apply {
        runCatching { tcpNoDelay = true }
        runCatching { keepAlive = true }
        runCatching { sendBufferSize = 524288 }
        runCatching { trafficClass = 0xB8 }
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
 * Mesin streaming Pro Webcam 1080p Android -> Windows (v26.3):
 * - Membuka koneksi TLS WebSocket terpisah (webcam.sub) agar trafik video kamera tidak pernah
 *   mengganggu trackpad, tombol, Speaker HP, atau Wireless Mic.
 * - Jalur utama: Hardware H.264 MediaCodec (COLOR_FormatYUV420Flexible via getInputImage, kompatibel penuh
 *   NV12/I420 di MediaTek Dimensity / Snapdragon / Exynos, ~4.5 Mbps 1080p / ~2.5 Mbps 720p @ 30 fps).
 * - Jalur cadangan otomatis: JPEG (YuvImage NV21 -> PCWC codec=2) bila MediaCodec gagal di perangkat tertentu.
 * - Backpressure cerdas: langsung membuang frame baru bila antrean Wi-Fi menumpuk + meminta IDR instan agar nol delay.
 */
class ProWebcamStreamer(private val ctx: Context) {
    val connected = MutableStateFlow(false)
    val fps = MutableStateFlow(0)
    val codecLabel = MutableStateFlow("")

    private val gen = AtomicInteger(0)
    @Volatile private var active = false
    @Volatile private var ready = false
    @Volatile private var ws: WebSocket? = null
    @Volatile private var client: OkHttpClient? = null
    @Volatile private var onErrorCb: ((String) -> Unit)? = null

    // Encoder state (diakses ketat dari single-thread CameraX analyzer executor + dilindungi encLock untuk stop())
    private val encLock = Object()
    private var codec: MediaCodec? = null
    private var encW = 0
    private var encH = 0
    private var spsPps: ByteArray? = null
    private var useJpegFallback = false
    private var needSyncFrame = true
    private var frameCounter = 0L
    private var fpsCount = 0
    private var fpsWindowStart = 0L
    private var lastFrameSentAt = 0L

    // Reusable scratch buffers (zero GC churn per frame)
    private var yRowBuf = ByteArray(0)
    private var uvSrcRowBuf = ByteArray(0)
    private var uvSrcVRowBuf = ByteArray(0)
    private var uvDstRowBuf = ByteArray(0)
    private var dstUvLayout = 0 // 0=unknown, 1=NV12 aliased, 2=NV21 aliased, -1=generic fallback
    private var nv21Buf = ByteArray(0)
    private var jpegOut = ByteArrayOutputStream(131072)
    private val bufInfo = MediaCodec.BufferInfo()

    fun isActive(): Boolean = active

    fun start(
        host: String,
        port: Int,
        fp: String,
        devId: String,
        token: String,
        width: Int,
        height: Int,
        preferWifiBind: Boolean,
        onError: (String) -> Unit,
    ) {
        stop()
        val myGen = gen.incrementAndGet()
        active = true
        ready = false
        onErrorCb = onError
        connected.value = false
        fps.value = 0
        codecLabel.value = ""
        synchronized(encLock) {
            useJpegFallback = false
            needSyncFrame = true
            spsPps = null
            frameCounter = 0L
            fpsCount = 0
            fpsWindowStart = SystemClock.elapsedRealtime()
            lastFrameSentAt = 0L
        }

        openSocket(myGen, host, port, fp, devId, token, width, height, preferWifiBind, triedAlt = false)
    }

    private fun openSocket(
        myGen: Int,
        host: String,
        port: Int,
        fp: String,
        devId: String,
        token: String,
        width: Int,
        height: Int,
        useWifiBind: Boolean,
        triedAlt: Boolean,
    ) {
        if (!active || gen.get() != myGen) return
        val trust = PinTrust(fp.ifBlank { null })
        val ssl = SSLContext.getInstance("TLS").apply {
            init(null, arrayOf<TrustManager>(trust), null)
        }
        val net = Net.networkForHost(ctx, host, useWifiBind)
        val rawSf = net?.socketFactory ?: SocketFactory.getDefault()
        val ok = OkHttpClient.Builder()
            .dispatcher(Dispatcher().apply { maxRequests = 8; maxRequestsPerHost = 4 })
            .socketFactory(FastWebcamSocketFactory(rawSf))
            .sslSocketFactory(ssl.socketFactory, trust)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(5000, TimeUnit.MILLISECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(5000, TimeUnit.MILLISECONDS)
            .pingInterval(8, TimeUnit.SECONDS)
            .retryOnConnectionFailure(false)
            .build()

        client = ok
        val req = Request.Builder().url("wss://$host:$port/").build()
        ws = ok.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!active || gen.get() != myGen) {
                    webSocket.close(1000, "stale")
                    return
                }
                val sub = JSONObject()
                    .put("t", "webcam.sub")
                    .put("id", devId)
                    .put("token", token)
                    .put("w", width)
                    .put("h", height)
                    .put("fps", 30)
                    .toString()
                webSocket.send(sub)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!active || gen.get() != myGen) return
                val o = runCatching { JSONObject(text) }.getOrNull() ?: return
                when (o.optString("t")) {
                    "webcam.ok" -> {
                        if (o.optBoolean("ok")) {
                            ready = true
                            connected.value = true
                            synchronized(encLock) { needSyncFrame = true }
                        } else {
                            val err = o.optString("err").ifBlank { "Pro Webcam failed to start on PC" }
                            onErrorCb?.invoke(err)
                            stop()
                        }
                    }
                    "auth" -> {
                        if (!o.optBoolean("ok")) {
                            onErrorCb?.invoke("Authentication failed for Pro Webcam")
                            stop()
                        }
                    }
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                if (!active || gen.get() != myGen) return
                if (!ready && !triedAlt && Net.networkForHost(ctx, host, useWifiBind) != null) {
                    cleanupClientOnly()
                    openSocket(myGen, host, port, fp, devId, token, width, height, !useWifiBind, triedAlt = true)
                    return
                }
                onErrorCb?.invoke(t.message?.take(90) ?: "Webcam stream disconnected")
                stop()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (!active || gen.get() != myGen) return
                ready = false
                connected.value = false
            }
        })
    }

    private fun cleanupClientOnly() {
        val oldWs = ws; ws = null
        val oldCli = client; client = null
        runCatching { oldWs?.close(1000, "stop") }
        runCatching { oldWs?.cancel() }
        runCatching { oldCli?.dispatcher?.cancelAll() }
        runCatching { oldCli?.connectionPool?.evictAll() }
        runCatching { oldCli?.dispatcher?.executorService?.shutdown() }
    }

    fun requestKeyFrame() {
        synchronized(encLock) { needSyncFrame = true }
    }

    fun stop() {
        gen.incrementAndGet()
        active = false
        ready = false
        connected.value = false
        fps.value = 0
        codecLabel.value = ""
        val w = ws
        runCatching { w?.send(JSONObject().put("t", "webcam.stop").toString()) }
        cleanupClientOnly()
        synchronized(encLock) {
            releaseCodecLocked()
            yRowBuf = ByteArray(0)
            uvSrcRowBuf = ByteArray(0)
            uvSrcVRowBuf = ByteArray(0)
            uvDstRowBuf = ByteArray(0)
            nv21Buf = ByteArray(0)
            jpegOut = ByteArrayOutputStream(16384)
        }
    }

    private fun releaseCodecLocked() {
        val c = codec
        codec = null
        encW = 0
        encH = 0
        spsPps = null
        dstUvLayout = 0
        if (c != null) {
            runCatching { c.stop() }
            runCatching { c.release() }
        }
    }

    /** Dipanggil oleh CameraX ImageAnalysis (YUV_420_888) pada thread background tunggal. */
    fun submitImageProxy(image: ImageProxy, mirror: Boolean) {
        val wSock = ws
        if (!active || !ready || wSock == null) return

        // Batasi 30 FPS & jaga backpressure Wi-Fi ketat (< 450 KB antrean) agar nol penumpukan latensi
        val now = SystemClock.elapsedRealtime()
        if (now - lastFrameSentAt < 28L) return
        if (wSock.queueSize() > 450_000L) {
            synchronized(encLock) { needSyncFrame = true }
            return
        }

        val srcW = image.width and -2
        val srcH = image.height and -2
        if (srcW < 64 || srcH < 64) return
        val rotQuarter = (((image.imageInfo.rotationDegrees % 360) + 360) % 360) / 90

        synchronized(encLock) {
            if (!active || !ready) return
            lastFrameSentAt = now
            if (!useJpegFallback) {
                val ok = encodeAndSendH264Locked(image, srcW, srcH, rotQuarter, mirror, wSock)
                if (ok) return
                // Fallback mulus ke JPEG bila hardware encoder bermasalah
                releaseCodecLocked()
                useJpegFallback = true
            }
            encodeAndSendJpegLocked(image, srcW, srcH, rotQuarter, mirror, wSock)
        }
    }

    private fun ensureH264EncoderLocked(w: Int, h: Int): MediaCodec? {
        if (codec != null && encW == w && encH == h) return codec
        releaseCodecLocked()

        val bitrate = if (maxOf(w, h) >= 1600) 4_500_000 else 2_500_000
        val tryLowLatency = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R
        for (attempt in 0..1) {
            val c = runCatching { MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_VIDEO_AVC) }.getOrNull() ?: return null
            val fmt = MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, w, h).apply {
                setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
                setInteger(MediaFormat.KEY_BIT_RATE, bitrate)
                setInteger(MediaFormat.KEY_FRAME_RATE, 30)
                setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 2)
                if (tryLowLatency && attempt == 0) {
                    setInteger(MediaFormat.KEY_LOW_LATENCY, 1)
                }
            }
            val started = runCatching {
                c.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
                c.start()
                true
            }.getOrDefault(false)
            if (started) {
                codec = c
                encW = w
                encH = h
                spsPps = null
                needSyncFrame = true
                return c
            }
            runCatching { c.release() }
            if (!tryLowLatency) break
        }
        return null
    }

    private fun copyYuvToMediaImage(src: ImageProxy, dst: Image, w: Int, h: Int): Boolean {
        val sp = src.planes
        val dp = dst.planes
        if (sp.size < 3 || dp.size < 3) return false

        // 1. Copy Y plane (row-by-row bulk copy)
        if (yRowBuf.size < w) yRowBuf = ByteArray(w)
        val sY = sp[0].buffer.duplicate()
        val dY = dp[0].buffer
        val sYs = sp[0].rowStride
        val dYs = dp[0].rowStride
        for (y in 0 until h) {
            sY.position(y * sYs)
            sY.get(yRowBuf, 0, w)
            dY.position(y * dYs)
            dY.put(yRowBuf, 0, w)
        }

        // 2. Copy U & V planes: fast-path bulk row copy untuk NV12/NV21 semi-planar (640x lebih sedikit JNI call)
        val cw = w / 2
        val ch = h / 2
        val dUPlane = dp[1]
        val dVPlane = dp[2]
        if (dUPlane.pixelStride == 2 && dVPlane.pixelStride == 2 && dUPlane.rowStride == dVPlane.rowStride) {
            val dUBuf = dUPlane.buffer.duplicate()
            val dVBuf = dVPlane.buffer.duplicate()
            if (dstUvLayout == 0) {
                dstUvLayout = when {
                    dUBuf.limit() >= 2 && dVBuf.limit() >= 1 && run {
                        dUBuf.put(1, 0x5A.toByte())
                        val m1 = dVBuf.get(0) == 0x5A.toByte()
                        dUBuf.put(1, 0xA5.toByte())
                        m1 && dVBuf.get(0) == 0xA5.toByte()
                    } -> 1 // NV12 (U, V, U, V...)
                    dVBuf.limit() >= 2 && dUBuf.limit() >= 1 && run {
                        dVBuf.put(1, 0x5A.toByte())
                        val m1 = dUBuf.get(0) == 0x5A.toByte()
                        dVBuf.put(1, 0xA5.toByte())
                        m1 && dUBuf.get(0) == 0xA5.toByte()
                    } -> 2 // NV21 (V, U, V, U...)
                    else -> -1
                }
            }
            if (dstUvLayout == 1 || dstUvLayout == 2) {
                val sUPlane = sp[1]
                val sVPlane = sp[2]
                val sUBuf = sUPlane.buffer.duplicate()
                val sVBuf = sVPlane.buffer.duplicate()
                val sURow = sUPlane.rowStride
                val sVRow = sVPlane.rowStride
                val sUPix = sUPlane.pixelStride
                val sVPix = sVPlane.pixelStride
                val sULim = sUBuf.limit()
                val sVLim = sVBuf.limit()
                val sUBytes = (cw - 1) * sUPix + 1
                val sVBytes = (cw - 1) * sVPix + 1
                val rowBytes = cw * 2
                if (uvSrcRowBuf.size < sUBytes) uvSrcRowBuf = ByteArray(sUBytes)
                if (uvSrcVRowBuf.size < sVBytes) uvSrcVRowBuf = ByteArray(sVBytes)
                if (uvDstRowBuf.size < rowBytes) uvDstRowBuf = ByteArray(rowBytes)

                val isNv12 = dstUvLayout == 1
                val baseBuf = if (isNv12) dUBuf else dVBuf
                val otherBuf = if (isNv12) dVBuf else dUBuf
                val dRowStride = dUPlane.rowStride
                val baseLim = baseBuf.limit()
                val otherLim = otherBuf.limit()

                for (y in 0 until ch) {
                    val sUPos = y * sURow
                    val sVPos = y * sVRow
                    val availU = (sULim - sUPos).coerceAtMost(sUBytes)
                    val availV = (sVLim - sVPos).coerceAtMost(sVBytes)
                    if (availU <= 0 || availV <= 0) break
                    sUBuf.position(sUPos)
                    sUBuf.get(uvSrcRowBuf, 0, availU)
                    sVBuf.position(sVPos)
                    sVBuf.get(uvSrcVRowBuf, 0, availV)

                    if (sUPix == 2 && sVPix == 2 && availU >= sUBytes && availV >= sVBytes) {
                        var si = 0
                        var di = 0
                        if (isNv12) {
                            while (di < rowBytes) {
                                uvDstRowBuf[di++] = uvSrcRowBuf[si]
                                uvDstRowBuf[di++] = uvSrcVRowBuf[si]
                                si += 2
                            }
                        } else {
                            while (di < rowBytes) {
                                uvDstRowBuf[di++] = uvSrcVRowBuf[si]
                                uvDstRowBuf[di++] = uvSrcRowBuf[si]
                                si += 2
                            }
                        }
                    } else {
                        var di = 0
                        for (x in 0 until cw) {
                            val ui = x * sUPix
                            val vi = x * sVPix
                            val uByte = if (ui < availU) uvSrcRowBuf[ui] else 128.toByte()
                            val vByte = if (vi < availV) uvSrcVRowBuf[vi] else 128.toByte()
                            if (isNv12) {
                                uvDstRowBuf[di++] = uByte
                                uvDstRowBuf[di++] = vByte
                            } else {
                                uvDstRowBuf[di++] = vByte
                                uvDstRowBuf[di++] = uByte
                            }
                        }
                    }

                    val dPos = y * dRowStride
                    if (dPos + rowBytes <= baseLim) {
                        baseBuf.position(dPos)
                        baseBuf.put(uvDstRowBuf, 0, rowBytes)
                    } else if (dPos + rowBytes - 1 <= baseLim) {
                        baseBuf.position(dPos)
                        baseBuf.put(uvDstRowBuf, 0, rowBytes - 1)
                        val tailIdx = dPos + (cw - 1) * 2
                        if (tailIdx < otherLim) otherBuf.put(tailIdx, uvDstRowBuf[rowBytes - 1])
                    } else {
                        break
                    }
                }
                return true
            }
        }

        // Generic fallback untuk I420 planar atau stride khusus
        for (pIdx in 1..2) {
            val sPlane = sp[pIdx]
            val dPlane = dp[pIdx]
            val sBuf = sPlane.buffer.duplicate()
            val dBuf = dPlane.buffer
            val sRowStride = sPlane.rowStride
            val dRowStride = dPlane.rowStride
            val sPixStride = sPlane.pixelStride
            val dPixStride = dPlane.pixelStride
            val sLim = sBuf.limit()
            val dLim = dBuf.limit()

            if (sPixStride == 1 && dPixStride == 1) {
                if (uvSrcRowBuf.size < cw) uvSrcRowBuf = ByteArray(cw)
                for (y in 0 until ch) {
                    val sPos = y * sRowStride
                    val dPos = y * dRowStride
                    if (sPos + cw > sLim || dPos + cw > dLim) break
                    sBuf.position(sPos)
                    sBuf.get(uvSrcRowBuf, 0, cw)
                    dBuf.position(dPos)
                    dBuf.put(uvSrcRowBuf, 0, cw)
                }
            } else {
                val srcRowBytes = (cw - 1) * sPixStride + 1
                if (uvSrcRowBuf.size < srcRowBytes) uvSrcRowBuf = ByteArray(srcRowBytes)
                for (y in 0 until ch) {
                    val sPos = y * sRowStride
                    val dPos = y * dRowStride
                    val avail = (sLim - sPos).coerceAtMost(srcRowBytes)
                    if (avail <= 0) break
                    sBuf.position(sPos)
                    sBuf.get(uvSrcRowBuf, 0, avail)
                    if (dPixStride == 1) {
                        if (uvDstRowBuf.size < cw) uvDstRowBuf = ByteArray(cw)
                        for (x in 0 until cw) {
                            val si = x * sPixStride
                            uvDstRowBuf[x] = if (si < avail) uvSrcRowBuf[si] else 128.toByte()
                        }
                        if (dPos + cw <= dLim) {
                            dBuf.position(dPos)
                            dBuf.put(uvDstRowBuf, 0, cw)
                        }
                    } else {
                        for (x in 0 until cw) {
                            val di = dPos + x * dPixStride
                            if (di >= dLim) break
                            val si = x * sPixStride
                            dBuf.put(di, if (si < avail) uvSrcRowBuf[si] else 128.toByte())
                        }
                    }
                }
            }
        }
        return true
    }

    private fun encodeAndSendH264Locked(
        image: ImageProxy,
        w: Int,
        h: Int,
        rotQuarter: Int,
        mirror: Boolean,
        wSock: WebSocket,
    ): Boolean {
        val c = ensureH264EncoderLocked(w, h) ?: return false
        return runCatching {
            if (needSyncFrame) {
                val b = Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) }
                runCatching { c.setParameters(b) }
                needSyncFrame = false
            }

            val inIdx = c.dequeueInputBuffer(8_000L)
            if (inIdx >= 0) {
                val dstImg = c.getInputImage(inIdx) ?: return false
                val copied = copyYuvToMediaImage(image, dstImg, w, h)
                if (!copied) return false
                val ptsUs = (frameCounter++ * 33_333L)
                c.queueInputBuffer(inIdx, 0, (w * h * 3) / 2, ptsUs, 0)
            }

            for (drain in 0 until 6) {
                val outIdx = c.dequeueOutputBuffer(bufInfo, if (drain == 0) 4_000L else 0L)
                if (outIdx == MediaCodec.INFO_TRY_AGAIN_LATER) break
                if (outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val outFmt = c.outputFormat
                    val csd0 = outFmt.getByteBuffer("csd-0")
                    val csd1 = outFmt.getByteBuffer("csd-1")
                    if (csd0 != null) {
                        val b0 = ByteArray(csd0.remaining()).also { csd0.duplicate().get(it) }
                        val b1 = if (csd1 != null) ByteArray(csd1.remaining()).also { csd1.duplicate().get(it) } else ByteArray(0)
                        spsPps = b0 + b1
                    }
                    continue
                }
                if (outIdx < 0) continue

                try {
                    val outBuf = c.getOutputBuffer(outIdx)
                    val sz = bufInfo.size
                    if (outBuf != null && sz > 0) {
                        outBuf.position(bufInfo.offset)
                        outBuf.limit(bufInfo.offset + sz)
                        if ((bufInfo.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG) != 0) {
                            val cfg = ByteArray(sz)
                            outBuf.get(cfg)
                            spsPps = cfg
                        } else {
                            val isKey = (bufInfo.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0
                            val cfg = if (isKey) spsPps else null
                            val prependCfg = cfg != null && cfg.isNotEmpty() && !startsWithSps(outBuf, bufInfo.offset, sz)
                            val prefixLen = if (prependCfg) cfg!!.size else 0
                            val pkt = ByteArray(12 + prefixLen + sz)
                            writePcwcHeader(pkt, 1, rotQuarter, mirror, isKey, w, h)
                            if (prependCfg) System.arraycopy(cfg!!, 0, pkt, 12, prefixLen)
                            outBuf.get(pkt, 12 + prefixLen, sz)
                            wSock.send(pkt.toByteString(0, pkt.size))
                            noteFrameSent("H.264")
                        }
                    }
                } finally {
                    c.releaseOutputBuffer(outIdx, false)
                }
            }
            true
        }.getOrDefault(false)
    }

    private fun startsWithSps(buf: ByteBuffer, off: Int, len: Int): Boolean {
        if (len < 5) return false
        val b0 = buf.get(off).toInt()
        val b1 = buf.get(off + 1).toInt()
        val b2 = buf.get(off + 2).toInt()
        val b3 = buf.get(off + 3).toInt()
        if (b0 == 0 && b1 == 0 && b2 == 0 && b3 == 1) {
            return (buf.get(off + 4).toInt() and 0x1F) == 7
        }
        if (b0 == 0 && b1 == 0 && b2 == 1) {
            return (b3 and 0x1F) == 7
        }
        return false
    }

    private fun encodeAndSendJpegLocked(
        image: ImageProxy,
        w: Int,
        h: Int,
        rotQuarter: Int,
        mirror: Boolean,
        wSock: WebSocket,
    ) {
        val sp = image.planes
        if (sp.size < 3) return
        val nv21Size = (w * h * 3) / 2
        if (nv21Buf.size < nv21Size) nv21Buf = ByteArray(nv21Size)

        // Y plane
        val yBuf = sp[0].buffer.duplicate()
        val yStride = sp[0].rowStride
        for (y in 0 until h) {
            yBuf.position(y * yStride)
            yBuf.get(nv21Buf, y * w, w)
        }
        // Interleave VU for NV21
        val uBuf = sp[1].buffer.duplicate()
        val vBuf = sp[2].buffer.duplicate()
        val uRow = sp[1].rowStride
        val vRow = sp[2].rowStride
        val uPix = sp[1].pixelStride
        val vPix = sp[2].pixelStride
        val uLim = uBuf.limit()
        val vLim = vBuf.limit()
        var outPos = w * h
        val cw = w / 2
        val ch = h / 2
        val uRowBytes = (cw - 1) * uPix + 1
        val vRowBytes = (cw - 1) * vPix + 1
        if (uvSrcRowBuf.size < uRowBytes) uvSrcRowBuf = ByteArray(uRowBytes)
        if (uvSrcVRowBuf.size < vRowBytes) uvSrcVRowBuf = ByteArray(vRowBytes)
        for (y in 0 until ch) {
            val ur = y * uRow
            val vr = y * vRow
            val availU = (uLim - ur).coerceAtMost(uRowBytes)
            val availV = (vLim - vr).coerceAtMost(vRowBytes)
            if (availU > 0) { uBuf.position(ur); uBuf.get(uvSrcRowBuf, 0, availU) }
            if (availV > 0) { vBuf.position(vr); vBuf.get(uvSrcVRowBuf, 0, availV) }
            for (x in 0 until cw) {
                val vi = x * vPix
                val ui = x * uPix
                nv21Buf[outPos++] = if (vi < availV) uvSrcVRowBuf[vi] else 128.toByte()
                nv21Buf[outPos++] = if (ui < availU) uvSrcRowBuf[ui] else 128.toByte()
            }
        }

        jpegOut.reset()
        val yuv = YuvImage(nv21Buf, ImageFormat.NV21, w, h, null)
        if (!yuv.compressToJpeg(Rect(0, 0, w, h), 82, jpegOut)) return
        val jpg = jpegOut.toByteArray()
        if (jpg.isEmpty()) return

        val pkt = ByteArray(12 + jpg.size)
        writePcwcHeader(pkt, 2, rotQuarter, mirror, true, w, h)
        System.arraycopy(jpg, 0, pkt, 12, jpg.size)
        wSock.send(pkt.toByteString(0, pkt.size))
        noteFrameSent("JPEG")
    }

    private fun writePcwcHeader(
        pkt: ByteArray,
        codecId: Int,
        rotQuarter: Int,
        mirror: Boolean,
        isKey: Boolean,
        w: Int,
        h: Int,
    ) {
        pkt[0] = 'P'.code.toByte()
        pkt[1] = 'C'.code.toByte()
        pkt[2] = 'W'.code.toByte()
        pkt[3] = 'C'.code.toByte()
        pkt[4] = codecId.toByte()
        var flags = rotQuarter and 0x03
        if (mirror) flags = flags or 0x04
        if (isKey) flags = flags or 0x08
        pkt[5] = flags.toByte()
        pkt[6] = (w and 0xFF).toByte()
        pkt[7] = ((w shr 8) and 0xFF).toByte()
        pkt[8] = (h and 0xFF).toByte()
        pkt[9] = ((h shr 8) and 0xFF).toByte()
        pkt[10] = 0
        pkt[11] = 0
    }

    private fun noteFrameSent(label: String) {
        if (codecLabel.value != label) codecLabel.value = label
        fpsCount++
        val now = SystemClock.elapsedRealtime()
        val dt = now - fpsWindowStart
        if (dt >= 1000L) {
            fps.value = ((fpsCount * 1000.0) / dt).toInt()
            fpsCount = 0
            fpsWindowStart = now
        }
    }
}
