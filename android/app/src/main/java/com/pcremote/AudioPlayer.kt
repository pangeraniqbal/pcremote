package com.pcremote

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.PowerManager
import android.os.Process
import android.os.SystemClock
import android.util.Base64
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import io.github.jaredmdobson.concentus.OpusDecoder
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.SocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import kotlin.math.abs

/** SocketFactory berlatensi rendah (TCP_NODELAY + QoS EF) khusus fallback WebSocket audio.sub. */
private class FastAudioSocketFactory(private val base: SocketFactory) : SocketFactory() {
    private fun tune(s: Socket): Socket = s.apply {
        runCatching { tcpNoDelay = true }
        runCatching { keepAlive = true }
        runCatching { trafficClass = 0xB8 }
        runCatching { receiveBufferSize = 131072 }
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
 * Pemutar audio PC -> HP v18.0 berlatensi rendah & bebas jitter untuk pemakaian berjam-jam:
 * - Codec utama: Opus 48 kHz Stereo 10 ms (PMA2, 160 kbps VBR + In-Band FEC & True Opus PLC) — 8x lebih hemat Wi-Fi!
 * - Codec cadangan otomatis: PCM 48 kHz Stereo 5 ms (PMA1) untuk kompatibilitas mundur penuh.
 * - Jalur utama: UDP terautentikasi (QoS EF 0xB8) dengan auto-reopen rute Wi-Fi/default.
 * - Jalur cadangan: koneksi TLS WebSocket TERPISAH (audio.sub) — TIDAK PERNAH menyentuh kanal kontrol tombol/trackpad!
 * - Jitter Buffer adaptif (30–70 ms) + kompensasi clock-drift dua arah bebas klik.
 */
class PhoneAudioPlayer(private val ctx: Context) {
    companion object {
        private const val SLOTS = 128
        private const val SLOT_MASK = SLOTS - 1
    }

    @Volatile private var streamMode: StreamMode = StreamMode.BALANCED
    @Volatile private var lastJitterSeq = -1L
    @Volatile private var lastJitterAt = 0L
    @Volatile private var focusGainVol = 1.0f
    @Volatile private var activeTrack: AudioTrack? = null
    @Volatile private var activeTrackRate = 48000
    @Volatile private var underrunBoostMs = 0
    private var focusReq: AudioFocusRequest? = null
    var onJitterSample: ((Int) -> Unit)? = null
    var onFocusLost: (() -> Unit)? = null

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_GAIN -> {
                focusGainVol = 1.0f
                runCatching { activeTrack?.setVolume(1.0f) }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                focusGainVol = 0.22f
                runCatching { activeTrack?.setVolume(0.22f) }
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT -> {
                focusGainVol = 0f
                runCatching { activeTrack?.setVolume(0f) }
            }
            AudioManager.AUDIOFOCUS_LOSS -> {
                focusGainVol = 0f
                runCatching { activeTrack?.setVolume(0f) }
                onFocusLost?.invoke()
            }
        }
    }

    private fun requestAudioFocus() {
        runCatching {
            val am = ctx.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setAcceptsDelayedFocusGain(true)
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(focusListener)
                .build()
            focusReq = req
            val res = am.requestAudioFocus(req)
            focusGainVol = if (res == AudioManager.AUDIOFOCUS_REQUEST_DELAYED) 0f else 1.0f
        }
    }

    private fun abandonAudioFocus() {
        val req = focusReq ?: return
        focusReq = null
        runCatching {
            val am = ctx.applicationContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            am.abandonAudioFocusRequest(req)
        }
        focusGainVol = 1.0f
    }

    private fun prebufMin(isOpus: Boolean): Int = when (streamMode) {
        StreamMode.REALTIME -> if (isOpus) 4 else 8
        StreamMode.BALANCED, StreamMode.AUTO -> if (isOpus) 8 else 16
        StreamMode.SMOOTH -> if (isOpus) 18 else 36
    }

    private fun prebufMax(isOpus: Boolean): Int = when (streamMode) {
        StreamMode.REALTIME -> if (isOpus) 9 else 18
        StreamMode.BALANCED, StreamMode.AUTO -> if (isOpus) 15 else 30
        StreamMode.SMOOTH -> if (isOpus) 28 else 54
    }

    private fun hardCapPackets(isOpus: Boolean): Long = when (streamMode) {
        StreamMode.REALTIME -> if (isOpus) 18L else 36L
        StreamMode.BALANCED, StreamMode.AUTO -> if (isOpus) 28L else 54L
        StreamMode.SMOOTH -> if (isOpus) 44L else 84L
    }

    private fun silentPlcThresholdMs(): Long = when (streamMode) {
        StreamMode.REALTIME -> 55L
        StreamMode.BALANCED, StreamMode.AUTO -> 95L
        StreamMode.SMOOTH -> 165L
    }

    private fun idlePauseThresholdMs(): Long = when (streamMode) {
        StreamMode.REALTIME -> 360L
        StreamMode.BALANCED, StreamMode.AUTO -> 500L
        StreamMode.SMOOTH -> 700L
    }

    private fun trackBufferMs(mode: StreamMode = streamMode): Int = when (mode) {
        StreamMode.REALTIME -> 30   // latensi rendah ~30 ms di mode Realtime
        StreamMode.BALANCED, StreamMode.AUTO -> 55
        StreamMode.SMOOTH -> 80     // bantalan besar anti jitter Wi-Fi padat
    }

    /** Ubah efektif buffer AudioTrack secara live (API 24+ setBufferSizeInFrames) tanpa stop/rebuild dan tanpa jeda suara! */
    private fun applyTrackBuffer(track: AudioTrack?, sr: Int, mode: StreamMode = streamMode) {
        val t = track ?: return
        if (sr <= 0) return
        runCatching {
            val cap = t.bufferCapacityInFrames
            if (cap <= 0) return@runCatching
            val minBytes = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            val minFrames = (if (minBytes > 0) minBytes / 4 else 480).coerceAtLeast(480)
            val targetMs = (trackBufferMs(mode) + underrunBoostMs).coerceAtMost(80)
            val desired = (sr * targetMs / 1000).coerceIn(minOf(minFrames, cap), cap)
            t.setBufferSizeInFrames(desired)
        }
    }

    /** Ubah profil kedalaman buffer audio secara live (Otomatis/Mulus/Seimbang/Realtime) tanpa memutus stream. */
    fun setStreamMode(mode: StreamMode) {
        val eff = if (mode == StreamMode.AUTO) StreamMode.BALANCED else mode
        if (streamMode == eff) return
        streamMode = eff
        underrunBoostMs = 0
        applyTrackBuffer(activeTrack, activeTrackRate, eff)
        synchronized(lock) {
            val minPre = prebufMin(curIsOpus)
            val maxPre = prebufMax(curIsOpus)
            val prev = targetPrebuf
            targetPrebuf = targetPrebuf.coerceIn(minPre, maxPre)
            if (haveSeq && primed && targetPrebuf - prev >= 6) {
                primed = false
                firstArrivalAt = SystemClock.uptimeMillis()
            }
            lock.notifyAll()
        }
    }

    private val lock = Object()
    private val slotBuf = Array(SLOTS) { ByteArray(1024) }
    private val slotSeq = LongArray(SLOTS) { -1L }
    private val slotLen = IntArray(SLOTS)
    private val slotRate = IntArray(SLOTS)
    private val slotIsOpus = BooleanArray(SLOTS)
    private val slotFrames = IntArray(SLOTS)

    private var haveSeq = false
    private var curIsOpus = false
    private var playSeq = 0L
    private var maxSeq = 0L
    private var primed = false
    private var firstArrivalAt = 0L
    private var targetPrebuf = 8
    private var lastGlitchAt = 0L

    private val gen = AtomicInteger(0)
    @Volatile private var running = false
    @Volatile private var forceReg = false
    @Volatile private var sock: DatagramSocket? = null
    @Volatile private var curSid = 0
    @Volatile private var wsFallbackActive = false
    @Volatile private var wsFallbackSock: WebSocket? = null
    @Volatile private var wsFallbackHttp: OkHttpClient? = null
    private var rxThread: Thread? = null
    private var playThread: Thread? = null
    private var wsThread: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null

    /** Meminta rxLoop segera mengirim ulang paket registrasi UDP (seq=1) agar handshake tidak pernah macet. */
    fun nudgeRegister() {
        forceReg = true
    }

    @Synchronized
    fun start(
        host: String,
        port: Int,
        fp: String,
        deviceId: String,
        token: String,
        sid: Int,
        keyB64: String,
        preferWifiBind: Boolean = true,
        onModeChanged: (String) -> Unit,
    ) {
        stop()
        if (host.isBlank() || sid == 0 || keyB64.isBlank()) return
        val keyBytes = runCatching { Base64.decode(keyB64, Base64.DEFAULT) }.getOrNull() ?: return

        val myGen = gen.incrementAndGet()
        resetBuffer()
        curSid = sid
        running = true
        requestAudioFocus()
        acquireWakeLock()

        val pt = Thread({ playLoop(myGen) }, "pcremote-audio-play").apply {
            isDaemon = true
            start()
        }
        val rt = Thread({
            rxLoop(myGen, host, port, fp, deviceId, token, sid, keyBytes, preferWifiBind, onModeChanged)
        }, "pcremote-audio-rx").apply {
            isDaemon = true
            start()
        }
        playThread = pt
        rxThread = rt
    }

    @Synchronized
    fun stop() {
        gen.incrementAndGet()
        running = false
        curSid = 0
        stopWsFallback()
        val s = sock
        sock = null
        runCatching { s?.close() }
        synchronized(lock) { lock.notifyAll() }
        val rt = rxThread; rxThread = null
        val pt = playThread; playThread = null
        rt?.interrupt()
        pt?.interrupt()
        if (rt != null && rt !== Thread.currentThread()) runCatching { rt.join(150) }
        if (pt != null && pt !== Thread.currentThread()) runCatching { pt.join(150) }
        abandonAudioFocus()
        releaseWakeLock()
        resetBuffer()
    }

    private fun startWsFallback(
        myGen: Int,
        host: String,
        port: Int,
        fp: String,
        deviceId: String,
        token: String,
        sid: Int,
        preferWifiBind: Boolean,
        onModeChanged: (String) -> Unit,
    ) {
        if (!running || gen.get() != myGen || wsFallbackActive) return
        if (deviceId.isBlank() || token.isBlank()) return
        wsFallbackActive = true
        val wt = Thread({
            wsFallbackLoop(myGen, host, port, fp, deviceId, token, sid, preferWifiBind, onModeChanged)
        }, "pcremote-audio-ws").apply {
            isDaemon = true
            start()
        }
        wsThread = wt
    }

    private fun stopWsFallback() {
        wsFallbackActive = false
        val w = wsFallbackSock; wsFallbackSock = null
        runCatching { w?.cancel() }
        val h = wsFallbackHttp; wsFallbackHttp = null
        if (h != null) {
            runCatching { h.dispatcher.cancelAll() }
            runCatching { h.connectionPool.evictAll() }
            runCatching { h.dispatcher.executorService.shutdown() }
        }
        val wt = wsThread; wsThread = null
        wt?.interrupt()
    }

    private fun buildWsClient(host: String, fp: String?, useWifiBind: Boolean): OkHttpClient {
        val trust = PinTrust(fp)
        val sc = SSLContext.getInstance("TLS")
        sc.init(null, arrayOf<TrustManager>(trust), null)
        val rawFactory = Net.networkForHost(ctx, host, useWifiBind)?.socketFactory ?: SocketFactory.getDefault()
        return OkHttpClient.Builder()
            .dispatcher(Dispatcher().apply { maxRequests = 8; maxRequestsPerHost = 8 })
            .socketFactory(FastAudioSocketFactory(rawFactory))
            .sslSocketFactory(sc.socketFactory, trust)
            .hostnameVerifier { _, _ -> true }
            .connectTimeout(4000, TimeUnit.MILLISECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .writeTimeout(8000, TimeUnit.MILLISECONDS)
            .retryOnConnectionFailure(false)
            .build()
    }

    private fun wsFallbackLoop(
        myGen: Int,
        host: String,
        port: Int,
        fp: String,
        deviceId: String,
        token: String,
        sid: Int,
        preferWifiBind: Boolean,
        onModeChanged: (String) -> Unit,
    ) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
        var attempt = 0
        while (running && wsFallbackActive && gen.get() == myGen) {
            val useWifi = if (attempt % 2 == 0) preferWifiBind else !preferWifiBind
            val http = runCatching { buildWsClient(host, fp, useWifi) }.getOrNull()
            if (http == null) {
                attempt++
                try { Thread.sleep(600) } catch (_: InterruptedException) { break }
                continue
            }
            wsFallbackHttp = http
            val done = Object()
            val closed = AtomicBoolean(false)
            val lastRxAt = AtomicLong(SystemClock.elapsedRealtime())
            val notifiedWs = AtomicBoolean(false)
            val subMsg = JSONObject()
                .put("t", "audio.sub")
                .put("id", deviceId)
                .put("token", token)
                .put("sid", sid)
                .put("codec", "opus")
                .toString()

            val req = Request.Builder().url("https://$host:$port/").build()
            val sock = http.newWebSocket(req, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    lastRxAt.set(SystemClock.elapsedRealtime())
                    webSocket.send(subMsg)
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    lastRxAt.set(SystemClock.elapsedRealtime())
                    val o = runCatching { JSONObject(text) }.getOrNull() ?: return
                    if (o.optString("t") == "audio.ok") {
                        if (running && wsFallbackActive && gen.get() == myGen && notifiedWs.compareAndSet(false, true)) {
                            onModeChanged("ws")
                        }
                    } else if (o.optString("t") == "auth" && !o.optBoolean("ok")) {
                        finish()
                    }
                }

                override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                    lastRxAt.set(SystemClock.elapsedRealtime())
                    if (running && wsFallbackActive && gen.get() == myGen) {
                        if (notifiedWs.compareAndSet(false, true)) onModeChanged("ws")
                        feedBinary(bytes.toByteArray())
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    webSocket.close(1000, null)
                    finish()
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) = finish()
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) = finish()

                private fun finish() {
                    closed.set(true)
                    synchronized(done) { done.notifyAll() }
                }
            })
            wsFallbackSock = sock

            try {
                var lastPingAt = SystemClock.elapsedRealtime()
                var lastPingSentAt = 0L
                var missedPings = 0
                while (running && wsFallbackActive && gen.get() == myGen && !closed.get()) {
                    synchronized(done) {
                        if (!closed.get()) done.wait(1000)
                    }
                    if (!running || !wsFallbackActive || gen.get() != myGen || closed.get()) break
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastPingAt >= 4000L) {
                        if (lastPingSentAt > 0L) {
                            if (lastRxAt.get() >= lastPingSentAt) {
                                missedPings = 0
                            } else {
                                missedPings++
                                if (missedPings >= 4) {
                                    sock.cancel()
                                    break
                                }
                            }
                        }
                        lastPingAt = now
                        lastPingSentAt = now
                        if (!sock.send("{\"t\":\"ping\"}")) {
                            sock.cancel()
                            break
                        }
                    }
                }
            } catch (_: InterruptedException) {
                sock.cancel()
                break
            } finally {
                if (wsFallbackSock === sock) wsFallbackSock = null
                runCatching { sock.cancel() }
                if (wsFallbackHttp === http) wsFallbackHttp = null
                runCatching { http.dispatcher.cancelAll() }
                runCatching { http.connectionPool.evictAll() }
                runCatching { http.dispatcher.executorService.shutdown() }
            }
            attempt++
            if (running && wsFallbackActive && gen.get() == myGen) {
                try { Thread.sleep(minOf(500L * attempt, 2000L)) } catch (_: InterruptedException) { break }
            }
        }
    }

    /** Memproses paket audio PMA2 (Opus) atau PMA1 (PCM) dari UDP maupun fallback WebSocket audio.sub. */
    private fun parseAndEnqueue(pkt: ByteArray, totalLen: Int, expectedSid: Int): Boolean {
        if (totalLen < 17) return false
        if (pkt[0] != 'P'.code.toByte() || pkt[1] != 'M'.code.toByte() || pkt[2] != 'A'.code.toByte()) return false
        val ver = pkt[3]
        val isOpus = ver == '2'.code.toByte()
        if (!isOpus && ver != '1'.code.toByte()) return false

        val bb = ByteBuffer.wrap(pkt, 0, totalLen).order(ByteOrder.LITTLE_ENDIAN)
        if (bb.getInt(4) != expectedSid) return false
        val seq = bb.getInt(8).toLong() and 0xFFFFFFFFL
        val field12 = bb.getShort(12).toInt() and 0xFFFF
        val len = bb.getShort(14).toInt() and 0xFFFF
        if (16 + len > totalLen) return false

        if (isOpus) {
            if (field12 !in 120..1920 || len !in 1..1024) return false
            recordArrivalJitter(seq, isOpus = true)
            enqueue(seq = seq, sr = 48000, isOpus = true, frameSamples = field12, data = pkt, offset = 16, len = len)
            // Ekstrak RED piggyback frame N-1 bila ada: pulihkan kehilangan 1 paket Wi-Fi secara 100% lossless!
            val redOff = 16 + len
            if (seq > 1L && redOff + 2 < totalLen) {
                val prevLen = bb.getShort(redOff).toInt() and 0xFFFF
                if (prevLen in 1..1024 && redOff + 2 + prevLen <= totalLen) {
                    enqueueIfMissing(seq = seq - 1L, sr = 48000, isOpus = true, frameSamples = field12, data = pkt, offset = redOff + 2, len = prevLen)
                }
            }
            return true
        } else {
            val sr = field12 * 100
            if ((sr != 48000 && sr != 44100) || len !in 4..1024) return false
            recordArrivalJitter(seq, isOpus = false)
            enqueue(seq = seq, sr = sr, isOpus = false, frameSamples = len / 4, data = pkt, offset = 16, len = len)
            return true
        }
    }

    private fun recordArrivalJitter(seq: Long, isOpus: Boolean) {
        val nowRx = SystemClock.uptimeMillis()
        val prevSeq = lastJitterSeq
        val prevAt = lastJitterAt
        lastJitterSeq = seq
        lastJitterAt = nowRx
        if (prevSeq > 0L && prevAt > 0L) {
            val dSeq = seq - prevSeq
            val gap = nowRx - prevAt
            val expected = (if (isOpus) 10L else 5L) * dSeq.coerceIn(1L, 8L)
            if (dSeq in 1L..8L && gap in 0L..400L) {
                onJitterSample?.invoke(abs(gap - expected).toInt().coerceAtMost(250))
            }
        }
    }

    private fun feedBinary(pkt: ByteArray) {
        if (!running) return
        parseAndEnqueue(pkt, pkt.size, curSid)
    }

    private fun resetBuffer() {
        synchronized(lock) {
            for (i in 0 until SLOTS) slotSeq[i] = -1L
            haveSeq = false
            curIsOpus = false
            playSeq = 0L
            maxSeq = 0L
            primed = false
            firstArrivalAt = 0L
            targetPrebuf = prebufMin(true)
            lastGlitchAt = SystemClock.uptimeMillis()
            lastJitterSeq = -1L
            lastJitterAt = 0L
        }
    }

    private fun enqueue(seq: Long, sr: Int, isOpus: Boolean, frameSamples: Int, data: ByteArray, offset: Int, len: Int) {
        synchronized(lock) {
            if (!haveSeq || curIsOpus != isOpus) {
                for (i in 0 until SLOTS) slotSeq[i] = -1L
                haveSeq = true
                curIsOpus = isOpus
                playSeq = seq
                maxSeq = seq
                primed = false
                firstArrivalAt = SystemClock.uptimeMillis()
                targetPrebuf = prebufMin(isOpus)
            } else {
                val hardCap = hardCapPackets(isOpus)
                val backReset = if (isOpus) 64L else 128L
                val fwdReset = if (isOpus) 128L else 240L
                if (seq + backReset < playSeq || seq > maxSeq + fwdReset) {
                    for (i in 0 until SLOTS) slotSeq[i] = -1L
                    playSeq = seq
                    maxSeq = seq
                    primed = false
                    firstArrivalAt = SystemClock.uptimeMillis()
                } else {
                    if (seq < playSeq) return
                    if (seq > maxSeq) maxSeq = seq
                    if (maxSeq - playSeq > hardCap) {
                        playSeq = maxSeq - targetPrebuf
                    }
                }
            }
            val idx = (seq and SLOT_MASK.toLong()).toInt()
            System.arraycopy(data, offset, slotBuf[idx], 0, len)
            slotLen[idx] = len
            slotRate[idx] = sr
            slotIsOpus[idx] = isOpus
            slotFrames[idx] = frameSamples
            slotSeq[idx] = seq
            lock.notify()
        }
    }

    /** Memulihkan frame N-1 dari trailer RED hanya bila slot seq tersebut belum terisi dan belum lewat playSeq. */
    private fun enqueueIfMissing(seq: Long, sr: Int, isOpus: Boolean, frameSamples: Int, data: ByteArray, offset: Int, len: Int) {
        synchronized(lock) {
            if (!haveSeq || curIsOpus != isOpus || seq < playSeq) return
            val idx = (seq and SLOT_MASK.toLong()).toInt()
            if (slotSeq[idx] == seq) return
            System.arraycopy(data, offset, slotBuf[idx], 0, len)
            slotLen[idx] = len
            slotRate[idx] = sr
            slotIsOpus[idx] = isOpus
            slotFrames[idx] = frameSamples
            slotSeq[idx] = seq
            lock.notify()
        }
    }

    private fun sendCtrl(s: DatagramSocket, addr: InetAddress, port: Int, sid: Int, mac: Mac, cmd: Byte, seq: Int, ctrlBuf: ByteArray, ctrlBb: ByteBuffer): Boolean {
        ctrlBuf[0] = 'P'.code.toByte()
        ctrlBuf[1] = 'M'.code.toByte()
        ctrlBuf[2] = 'A'.code.toByte()
        ctrlBuf[3] = '1'.code.toByte()
        ctrlBb.putInt(4, sid)
        ctrlBb.putInt(8, seq)
        ctrlBuf[12] = cmd
        ctrlBuf[13] = 1 // flag bit 0: klien mendukung Opus PMA2 (diabaikan aman oleh server lama)
        for (i in 14..19) ctrlBuf[i] = 0
        mac.reset()
        mac.update(ctrlBuf, 0, 20)
        val tag = mac.doFinal()
        System.arraycopy(tag, 0, ctrlBuf, 20, 8)
        return runCatching { s.send(DatagramPacket(ctrlBuf, 28, addr, port)) }.isSuccess
    }

    private fun openUdpSocket(host: String, bindWifi: Boolean): DatagramSocket = DatagramSocket().apply {
        Net.networkForHost(ctx, host, bindWifi)?.let { runCatching { it.bindSocket(this) } }
        runCatching { receiveBufferSize = 262144 }
        runCatching { trafficClass = 0xB8 }
        soTimeout = 150
    }

    private fun rxLoop(
        myGen: Int,
        host: String,
        port: Int,
        fp: String,
        deviceId: String,
        token: String,
        sid: Int,
        keyBytes: ByteArray,
        preferWifiBind: Boolean,
        onModeChanged: (String) -> Unit,
    ) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO) }
        var s: DatagramSocket? = null
        var addr: InetAddress? = null
        var mac: Mac? = null
        var bindWifi = preferWifiBind
        val ctrlBuf = ByteArray(28)
        val ctrlBb = ByteBuffer.wrap(ctrlBuf).order(ByteOrder.LITTLE_ENDIAN)
        val isLoopback = Net.isLoopback(host)
        val udpWaitMs = if (isLoopback) 220L else 1300L
        try {
            addr = InetAddress.getByName(host)
            mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(keyBytes, "HmacSHA256")) }
            s = openUdpSocket(host, bindWifi)
            sock = s

            if (!sendCtrl(s, addr, port, sid, mac, 1, 1, ctrlBuf, ctrlBb)) {
                bindWifi = !bindWifi
                runCatching { s.close() }
                s = openUdpSocket(host, bindWifi)
                sock = s
                sendCtrl(s, addr, port, sid, mac, 1, 1, ctrlBuf, ctrlBb)
            }
            val startedAt = SystemClock.uptimeMillis()
            var lastKeepAlive = startedAt
            var lastUdpRxAt = startedAt
            var lastReopenAt = startedAt
            var initBursts = 1
            var gotUdp = false
            forceReg = false

            val rxBuf = ByteArray(1500)
            val dp = DatagramPacket(rxBuf, rxBuf.size)

            fun reopen(): DatagramSocket? {
                bindWifi = !bindWifi
                return runCatching { openUdpSocket(host, bindWifi) }.getOrNull()?.also { ns ->
                    sock = ns
                    sendCtrl(ns, addr, port, sid, mac, 1, 1, ctrlBuf, ctrlBb)
                }
            }

            while (running && gen.get() == myGen) {
                val cur = s ?: break
                val now = SystemClock.uptimeMillis()
                if (forceReg) {
                    forceReg = false
                    lastKeepAlive = now
                    if (!sendCtrl(cur, addr, port, sid, mac, 1, 1, ctrlBuf, ctrlBb)) {
                        runCatching { cur.close() }
                        s = reopen()
                        continue
                    }
                }
                if (!gotUdp && initBursts < 4 && now - startedAt >= 180L * initBursts) {
                    initBursts++
                    sendCtrl(cur, addr, port, sid, mac, 1, 1, ctrlBuf, ctrlBb)
                }

                val silenceMs = now - lastUdpRxAt
                if (!wsFallbackActive && ((!gotUdp && silenceMs >= udpWaitMs) || (gotUdp && silenceMs >= 2600L))) {
                    if (!isLoopback && now - lastReopenAt >= 1300L) {
                        lastReopenAt = now
                        runCatching { cur.close() }
                        s = reopen()
                    }
                    startWsFallback(myGen, host, port, fp, deviceId, token, sid, bindWifi, onModeChanged)
                    continue
                }

                if (isLoopback && wsFallbackActive) {
                    try { Thread.sleep(200) } catch (_: InterruptedException) { break }
                    continue
                }

                if (!isLoopback && now - lastKeepAlive >= 1500L) {
                    lastKeepAlive = now
                    val ok = sendCtrl(cur, addr, port, sid, mac, 1, if (gotUdp) 2 else 1, ctrlBuf, ctrlBb)
                    if (!ok || (wsFallbackActive && now - lastReopenAt >= 6000L)) {
                        lastReopenAt = now
                        runCatching { cur.close() }
                        s = reopen()
                        continue
                    }
                }

                dp.length = rxBuf.size
                try {
                    cur.receive(dp)
                } catch (_: java.net.SocketTimeoutException) {
                    continue
                } catch (_: Exception) {
                    if (!running || gen.get() != myGen) break
                    runCatching { cur.close() }
                    s = reopen()
                    continue
                }

                val n = dp.length
                if (n < 17) continue
                if (dp.address != addr) continue
                if (parseAndEnqueue(rxBuf, n, sid)) {
                    lastUdpRxAt = SystemClock.uptimeMillis()
                    if (!gotUdp || wsFallbackActive) {
                        gotUdp = true
                        if (wsFallbackActive) stopWsFallback()
                        onModeChanged("udp")
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            if (s != null && addr != null && mac != null && !s.isClosed) {
                sendCtrl(s, addr, port, sid, mac, 0, 0, ctrlBuf, ctrlBb)
            }
            runCatching { s?.close() }
            if (sock === s) sock = null
        }
    }

    private fun buildTrack(sr: Int): AudioTrack {
        val minBuf = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val capBuf = maxOf(minBuf, sr * 4 * 80 / 1000) // kapasitas maks 80 ms; ukuran aktif diatur dinamis via setBufferSizeInFrames
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(sr)
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build()
            )
            .setBufferSizeInBytes(capBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
            .also { applyTrackBuffer(it, sr, streamMode) }
    }

    private fun decayShorts(buf: ShortArray, totalShorts: Int, factor: Float) {
        for (i in 0 until totalShorts) {
            buf[i] = (buf[i].toInt() * factor).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    private fun fadeInShorts(buf: ShortArray, totalShorts: Int) {
        val frames = minOf(totalShorts / 2, 48)
        for (f in 0 until frames) {
            val gain = f.toFloat() / frames.toFloat()
            val o = f * 2
            buf[o] = (buf[o].toInt() * gain).toInt().coerceIn(-32768, 32767).toShort()
            buf[o + 1] = (buf[o + 1].toInt() * gain).toInt().coerceIn(-32768, 32767).toShort()
        }
    }

    /** Memadukan 2 frame stereo terakhir menjadi 1 frame (-0.02 ms) langsung di ShortArray tanpa packing byte. */
    private fun trimOneFrameSmoothShorts(buf: ShortArray, totalShorts: Int): Int {
        if (totalShorts < 8) return totalShorts
        val p1 = totalShorts - 4
        val p2 = totalShorts - 2
        buf[p1] = ((buf[p1].toInt() + buf[p2].toInt()) shr 1).toShort()
        buf[p1 + 1] = ((buf[p1 + 1].toInt() + buf[p2 + 1].toInt()) shr 1).toShort()
        return totalShorts - 2
    }

    /** Menyisipkan 1 frame stereo interpolasi halus (+0.02 ms) langsung di ShortArray. */
    private fun stretchOneFrameSmoothShorts(buf: ShortArray, totalShorts: Int): Int {
        if (totalShorts < 4 || totalShorts + 2 > buf.size) return totalShorts
        val p1 = totalShorts - 4
        val p2 = totalShorts - 2
        buf[totalShorts] = buf[p2]
        buf[totalShorts + 1] = buf[p2 + 1]
        buf[p2] = ((buf[p1].toInt() + buf[totalShorts].toInt()) shr 1).toShort()
        buf[p2 + 1] = ((buf[p1 + 1].toInt() + buf[totalShorts + 1].toInt()) shr 1).toShort()
        return totalShorts + 2
    }

    private fun decayPcm(buf: ByteArray, len: Int, factor: Float) {
        var i = 0
        while (i + 1 < len) {
            val lo = buf[i].toInt() and 0xFF
            val hi = buf[i + 1].toInt()
            val sample = (hi shl 8) or lo
            val scaled = (sample * factor).toInt().coerceIn(-32768, 32767)
            buf[i] = (scaled and 0xFF).toByte()
            buf[i + 1] = ((scaled shr 8) and 0xFF).toByte()
            i += 2
        }
    }

    private fun fadeInPcm(buf: ByteArray, len: Int) {
        val frames = minOf(len / 4, 48)
        for (f in 0 until frames) {
            val gain = f.toFloat() / frames.toFloat()
            val o = f * 4
            for (ch in 0..1) {
                val i = o + ch * 2
                val lo = buf[i].toInt() and 0xFF
                val hi = buf[i + 1].toInt()
                val s = (((hi shl 8) or lo) * gain).toInt().coerceIn(-32768, 32767)
                buf[i] = (s and 0xFF).toByte()
                buf[i + 1] = ((s shr 8) and 0xFF).toByte()
            }
        }
    }

    /** Memadukan 2 frame stereo terakhir menjadi 1 frame (-0.02 ms) saat jam PC lebih cepat dari HP. */
    private fun trimOneFrameSmooth(buf: ByteArray, len: Int): Int {
        if (len < 16) return len
        val p1 = len - 8
        val p2 = len - 4
        for (ch in 0..1) {
            val i1 = p1 + ch * 2
            val i2 = p2 + ch * 2
            val s1 = (buf[i1 + 1].toInt() shl 8) or (buf[i1].toInt() and 0xFF)
            val s2 = (buf[i2 + 1].toInt() shl 8) or (buf[i2].toInt() and 0xFF)
            val avg = (s1 + s2) shr 1
            buf[i1] = (avg and 0xFF).toByte()
            buf[i1 + 1] = ((avg shr 8) and 0xFF).toByte()
        }
        return len - 4
    }

    /** Menyisipkan 1 frame stereo interpolasi halus (+0.02 ms) saat jam HP lebih cepat dari PC agar buffer tidak pernah habis. */
    private fun stretchOneFrameSmooth(buf: ByteArray, len: Int): Int {
        if (len < 8 || len + 4 > buf.size) return len
        val p1 = len - 8
        val p2 = len - 4
        for (k in 0 until 4) buf[len + k] = buf[p2 + k]
        for (ch in 0..1) {
            val i1 = p1 + ch * 2
            val i2 = p2 + ch * 2
            val i3 = len + ch * 2
            val s1 = (buf[i1 + 1].toInt() shl 8) or (buf[i1].toInt() and 0xFF)
            val s3 = (buf[i3 + 1].toInt() shl 8) or (buf[i3].toInt() and 0xFF)
            val avg = (s1 + s3) shr 1
            buf[i2] = (avg and 0xFF).toByte()
            buf[i2 + 1] = ((avg shr 8) and 0xFF).toByte()
        }
        return len + 4
    }

    private fun noteGlitchLocked(now: Long) {
        val maxPre = prebufMax(curIsOpus)
        val step = if (curIsOpus) 1 else 2
        if (now - lastGlitchAt > 600L) {
            targetPrebuf = minOf(targetPrebuf + step, maxPre)
        }
        lastGlitchAt = now
    }

    private fun playLoop(myGen: Int) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        var track: AudioTrack? = null
        var curRate = 0
        val opusDec = runCatching { OpusDecoder(48000, 2) }.getOrNull()
        val opusInBuf = ByteArray(1024)
        val opusShorts = ShortArray(1920 * 2)
        val outBuf = ByteArray(4096)
        var lastPcmLen = 1920
        var lastOpusFrames = 480
        var lastOpusShortsLen = 960
        var lastWasOpus = false
        var lastPktAt = 0L
        var needFadeIn = false
        var consecLow = 0
        var lastUnderruns = 0
        var lastUnderrunCheckAt = 0L
        underrunBoostMs = 0

        try {
            while (running && gen.get() == myGen) {
                var gotLen = 0
                var gotRate = curRate
                var gotOpus = false
                var gotFrames = 480
                var ahead = 0
                var curTarget = prebufMin(true)
                var waitOnly = false
                var lostPkt = false
                var streamIdle = false

                synchronized(lock) {
                    val now = SystemClock.uptimeMillis()
                    if (!haveSeq) {
                        lock.wait(150)
                        waitOnly = true
                        return@synchronized
                    }
                    val minPre = prebufMin(curIsOpus)
                    val maxPre = prebufMax(curIsOpus)
                    targetPrebuf = targetPrebuf.coerceIn(minPre, maxPre)
                    val pktMs = if (curIsOpus) 10L else 5L
                    if (!primed) {
                        val ready = (maxSeq - playSeq + 1).toInt()
                        val maxWaitMs = (targetPrebuf * pktMs + 50L).coerceIn(60L, 320L)
                        if (ready < targetPrebuf && now - firstArrivalAt < maxWaitMs) {
                            lock.wait(5)
                            waitOnly = true
                            return@synchronized
                        }
                        primed = true
                        needFadeIn = true
                        lastPktAt = now
                    }

                    // Jika lancar selama 25 detik tanpa glitch, turunkan target prebuffer perlahan kembali ke minPre profil aktif
                    if (targetPrebuf > minPre && now - lastGlitchAt > 25_000L) {
                        targetPrebuf--
                        lastGlitchAt = now
                    }
                    curTarget = targetPrebuf

                    ahead = (maxSeq - playSeq).toInt()
                    val maxLead = if (curIsOpus) curTarget + 16 else curTarget + 30
                    if (ahead > maxLead) {
                        playSeq = maxSeq - curTarget
                        ahead = curTarget
                        needFadeIn = true
                    }

                    val idx = (playSeq and SLOT_MASK.toLong()).toInt()
                    if (slotSeq[idx] == playSeq) {
                        gotLen = slotLen[idx]
                        gotRate = slotRate[idx]
                        gotOpus = slotIsOpus[idx]
                        gotFrames = slotFrames[idx]
                        System.arraycopy(slotBuf[idx], 0, if (gotOpus) opusInBuf else outBuf, 0, gotLen)
                        slotSeq[idx] = -1L
                        playSeq++
                        ahead = (maxSeq - playSeq).toInt()
                        lastPktAt = now
                    } else if (ahead > 0) {
                        // Tunggu sebentar agar paket N+1 (berisi RED lossless N!) atau retransmisi Wi-Fi sempat masuk
                        val waitRetx = if (curIsOpus) (if (ahead <= 3) 22L else 12L) else (if (ahead <= 4) 18L else 10L)
                        lock.wait(waitRetx)
                        if (slotSeq[idx] == playSeq) {
                            gotLen = slotLen[idx]
                            gotRate = slotRate[idx]
                            gotOpus = slotIsOpus[idx]
                            gotFrames = slotFrames[idx]
                            System.arraycopy(slotBuf[idx], 0, if (gotOpus) opusInBuf else outBuf, 0, gotLen)
                            slotSeq[idx] = -1L
                            playSeq++
                            ahead = (maxSeq - playSeq).toInt()
                            lastPktAt = SystemClock.uptimeMillis()
                        } else if (maxSeq >= playSeq) {
                            playSeq++
                            lostPkt = true
                            noteGlitchLocked(SystemClock.uptimeMillis())
                        } else {
                            waitOnly = true
                        }
                    } else {
                        lock.wait(22)
                        val tNow = SystemClock.uptimeMillis()
                        if (slotSeq[idx] == playSeq) {
                            gotLen = slotLen[idx]
                            gotRate = slotRate[idx]
                            gotOpus = slotIsOpus[idx]
                            gotFrames = slotFrames[idx]
                            System.arraycopy(slotBuf[idx], 0, if (gotOpus) opusInBuf else outBuf, 0, gotLen)
                            slotSeq[idx] = -1L
                            playSeq++
                            ahead = (maxSeq - playSeq).toInt()
                            lastPktAt = tNow
                        } else {
                            val silentMs = tNow - lastPktAt
                            if (silentMs >= idlePauseThresholdMs()) {
                                streamIdle = true
                            } else if (silentMs >= silentPlcThresholdMs() && track != null) {
                                lostPkt = true
                                noteGlitchLocked(tNow)
                            } else {
                                waitOnly = true
                            }
                        }
                    }
                }

                if (!running || gen.get() != myGen) break
                if (waitOnly) continue

                if (gotLen > 0) {
                    var pcmLen = gotLen
                    var opusShortsLen = 0
                    if (gotOpus) {
                        val dec = opusDec ?: continue
                        val samples = runCatching {
                            dec.decode(opusInBuf, 0, gotLen, opusShorts, 0, gotFrames, false)
                        }.getOrDefault(0)
                        if (samples <= 0 || samples * 2 > opusShorts.size - 4) continue
                        opusShortsLen = samples * 2
                        lastOpusFrames = samples
                        lastOpusShortsLen = opusShortsLen
                        lastWasOpus = true
                    } else {
                        lastWasOpus = false
                        lastPcmLen = pcmLen
                    }

                    if (track == null || curRate != gotRate) {
                        activeTrack = null
                        runCatching { track?.stop() }
                        runCatching { track?.release() }
                        curRate = gotRate
                        activeTrackRate = curRate
                        underrunBoostMs = 0
                        track = runCatching { buildTrack(curRate).apply { setVolume(focusGainVol); play() } }.getOrNull()
                        activeTrack = track
                        lastUnderruns = runCatching { track?.underrunCount ?: 0 }.getOrDefault(0)
                        lastUnderrunCheckAt = SystemClock.uptimeMillis()
                        needFadeIn = true
                    }
                    val t = track ?: continue
                    // Deteksi underrun hardware ringan: bila terjadi di mode Realtime, naikkan efektif buffer +10 ms tanpa putus!
                    val uNow = SystemClock.uptimeMillis()
                    if (uNow - lastUnderrunCheckAt >= 1500L) {
                        lastUnderrunCheckAt = uNow
                        val curU = runCatching { t.underrunCount }.getOrDefault(lastUnderruns)
                        if (curU > lastUnderruns) {
                            lastUnderruns = curU
                            if (streamMode == StreamMode.REALTIME && underrunBoostMs < 30) {
                                underrunBoostMs = (underrunBoostMs + 10).coerceAtMost(30)
                                applyTrackBuffer(t, curRate, streamMode)
                            }
                        }
                    }
                    if (t.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        runCatching { t.play() }
                        needFadeIn = true
                    }

                    val highThresh = if (gotOpus) curTarget + 3 else curTarget + 5
                    val lowThresh = maxOf(1, if (gotOpus) curTarget - 2 else curTarget - 3)
                    if (gotOpus) {
                        if (needFadeIn) {
                            fadeInShorts(opusShorts, opusShortsLen)
                            needFadeIn = false
                        }
                        val writeShorts = when {
                            ahead >= highThresh -> {
                                consecLow = 0
                                trimOneFrameSmoothShorts(opusShorts, opusShortsLen)
                            }
                            ahead <= lowThresh -> {
                                consecLow++
                                if (consecLow >= 3) stretchOneFrameSmoothShorts(opusShorts, opusShortsLen) else opusShortsLen
                            }
                            else -> {
                                consecLow = 0
                                opusShortsLen
                            }
                        }
                        t.write(opusShorts, 0, writeShorts, AudioTrack.WRITE_BLOCKING)
                    } else {
                        if (needFadeIn) {
                            fadeInPcm(outBuf, pcmLen)
                            needFadeIn = false
                        }
                        val writeLen = when {
                            ahead >= highThresh -> {
                                consecLow = 0
                                trimOneFrameSmooth(outBuf, pcmLen)
                            }
                            ahead <= lowThresh -> {
                                consecLow++
                                if (consecLow >= 3) stretchOneFrameSmooth(outBuf, pcmLen) else pcmLen
                            }
                            else -> {
                                consecLow = 0
                                pcmLen
                            }
                        }
                        t.write(outBuf, 0, writeLen, AudioTrack.WRITE_BLOCKING)
                    }
                } else if (lostPkt && track != null && curRate > 0) {
                    if (lastWasOpus && opusDec != null) {
                        // True Opus PLC (untuk kasus jarang 2+ paket hilang beruntun di luar jangkauan RED)
                        val recovered = runCatching {
                            opusDec.decode(null, 0, 0, opusShorts, 0, lastOpusFrames, false)
                        }.getOrDefault(0)
                        if (recovered > 0 && recovered * 2 <= opusShorts.size) {
                            lastOpusShortsLen = recovered * 2
                            track.write(opusShorts, 0, lastOpusShortsLen, AudioTrack.WRITE_BLOCKING)
                        } else {
                            decayShorts(opusShorts, lastOpusShortsLen, 0.72f)
                            track.write(opusShorts, 0, lastOpusShortsLen, AudioTrack.WRITE_BLOCKING)
                        }
                    } else {
                        decayPcm(outBuf, lastPcmLen, 0.72f)
                        track.write(outBuf, 0, lastPcmLen, AudioTrack.WRITE_BLOCKING)
                    }
                } else if (streamIdle && track != null && curRate > 0) {
                    if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        if (lastWasOpus) {
                            decayShorts(opusShorts, lastOpusShortsLen, 0.55f)
                            track.write(opusShorts, 0, lastOpusShortsLen, AudioTrack.WRITE_BLOCKING)
                            decayShorts(opusShorts, lastOpusShortsLen, 0.30f)
                            track.write(opusShorts, 0, lastOpusShortsLen, AudioTrack.WRITE_BLOCKING)
                            opusShorts.fill(0, 0, lastOpusShortsLen)
                            track.write(opusShorts, 0, lastOpusShortsLen, AudioTrack.WRITE_BLOCKING)
                        } else {
                            decayPcm(outBuf, lastPcmLen, 0.55f)
                            track.write(outBuf, 0, lastPcmLen, AudioTrack.WRITE_BLOCKING)
                            decayPcm(outBuf, lastPcmLen, 0.30f)
                            track.write(outBuf, 0, lastPcmLen, AudioTrack.WRITE_BLOCKING)
                            outBuf.fill(0, 0, lastPcmLen)
                            track.write(outBuf, 0, lastPcmLen, AudioTrack.WRITE_BLOCKING)
                        }
                        runCatching { track.pause(); track.flush() }
                    }
                    synchronized(lock) {
                        if (maxSeq < playSeq) {
                            haveSeq = false
                            primed = false
                        }
                    }
                }
            }
        } catch (_: InterruptedException) {
        } finally {
            activeTrack = null
            runCatching { track?.pause() }
            runCatching { track?.flush() }
            runCatching { track?.stop() }
            runCatching { track?.release() }
        }
    }

    @Suppress("DEPRECATION")
    private fun acquireWakeLock() {
        runCatching {
            if (wakeLock?.isHeld == true) return
            val pm = ctx.applicationContext.getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "pcremote:audio").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching { if (wakeLock?.isHeld == true) wakeLock?.release() }
        wakeLock = null
    }
}
