package com.pcremote

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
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
 * Pemutar audio PC -> HP berlatensi rendah & bebas jitter untuk pemakaian berjam-jam:
 * - Jalur utama: UDP terautentikasi (PMA1, 5 ms/paket, QoS EF 0xB8) dengan auto-reopen rute Wi-Fi/default.
 * - Jalur cadangan: koneksi TLS WebSocket TERPISAH (audio.sub) — TIDAK PERNAH menyentuh kanal kontrol tombol/trackpad!
 * - Jitter Buffer adaptif (30–70 ms): otomatis membesar saat Wi-Fi padat & kembali rendah saat lancar.
 * - Kompensasi clock-drift dua arah bebas klik (trim & stretch 1 frame stereo halus) agar stabil berjam-jam.
 */
class PhoneAudioPlayer(private val ctx: Context) {
    companion object {
        private const val SLOTS = 128
        private const val SLOT_MASK = SLOTS - 1
        private const val MIN_PREBUFFER = 6    // 6 x 5 ms = 30 ms (responsif & mulus)
        private const val MAX_PREBUFFER = 14   // 14 x 5 ms = 70 ms (tahan jitter Wi-Fi berat/lama)
    }

    private val lock = Object()
    private val slotBuf = Array(SLOTS) { ByteArray(1024) }
    private val slotSeq = LongArray(SLOTS) { -1L }
    private val slotLen = IntArray(SLOTS)
    private val slotRate = IntArray(SLOTS)

    private var haveSeq = false
    private var playSeq = 0L
    private var maxSeq = 0L
    private var primed = false
    private var firstArrivalAt = 0L
    private var targetPrebuf = MIN_PREBUFFER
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

    private fun buildWsClient(fp: String?, useWifiBind: Boolean): OkHttpClient {
        val trust = PinTrust(fp)
        val sc = SSLContext.getInstance("TLS")
        sc.init(null, arrayOf<TrustManager>(trust), null)
        val rawFactory = (if (useWifiBind) Net.wifi(ctx)?.socketFactory else null) ?: SocketFactory.getDefault()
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
            val http = runCatching { buildWsClient(fp, useWifi) }.getOrNull()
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

    /** Dipanggil bila paket audio PMA1 datang lewat jalur WebSocket cadangan audio.sub. */
    private fun feedBinary(pkt: ByteArray) {
        if (!running || pkt.size < 20) return
        if (pkt[0] != 'P'.code.toByte() || pkt[1] != 'M'.code.toByte() ||
            pkt[2] != 'A'.code.toByte() || pkt[3] != '1'.code.toByte()
        ) return
        val bb = ByteBuffer.wrap(pkt).order(ByteOrder.LITTLE_ENDIAN)
        val sid = bb.getInt(4)
        if (sid != curSid) return
        val seq = bb.getInt(8).toLong() and 0xFFFFFFFFL
        val sr = (bb.getShort(12).toInt() and 0xFFFF) * 100
        val len = bb.getShort(14).toInt() and 0xFFFF
        if (len in 4..1024 && 16 + len <= pkt.size) {
            enqueue(seq, sr, pkt, 16, len)
        }
    }

    private fun resetBuffer() {
        synchronized(lock) {
            for (i in 0 until SLOTS) slotSeq[i] = -1L
            haveSeq = false
            playSeq = 0L
            maxSeq = 0L
            primed = false
            firstArrivalAt = 0L
            targetPrebuf = MIN_PREBUFFER
            lastGlitchAt = SystemClock.uptimeMillis()
        }
    }

    private fun enqueue(seq: Long, sr: Int, data: ByteArray, offset: Int, len: Int) {
        if (sr != 48000 && sr != 44100) return
        synchronized(lock) {
            if (!haveSeq) {
                haveSeq = true
                playSeq = seq
                maxSeq = seq
                primed = false
                firstArrivalAt = SystemClock.uptimeMillis()
            } else {
                // Tangani lompatan seq (mis. restart stream di PC atau pindah UDP <-> WS)
                if (seq + 120 < playSeq || seq > maxSeq + 240) {
                    for (i in 0 until SLOTS) slotSeq[i] = -1L
                    playSeq = seq
                    maxSeq = seq
                    primed = false
                    firstArrivalAt = SystemClock.uptimeMillis()
                } else {
                    if (seq < playSeq) return
                    if (seq > maxSeq) maxSeq = seq
                    if (maxSeq - playSeq > 48) {
                        playSeq = maxSeq - targetPrebuf
                    }
                }
            }
            val idx = (seq and SLOT_MASK.toLong()).toInt()
            System.arraycopy(data, offset, slotBuf[idx], 0, len)
            slotLen[idx] = len
            slotRate[idx] = sr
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
        for (i in 13..19) ctrlBuf[i] = 0
        mac.reset()
        mac.update(ctrlBuf, 0, 20)
        val tag = mac.doFinal()
        System.arraycopy(tag, 0, ctrlBuf, 20, 8)
        return runCatching { s.send(DatagramPacket(ctrlBuf, 28, addr, port)) }.isSuccess
    }

    private fun openUdpSocket(bindWifi: Boolean): DatagramSocket = DatagramSocket().apply {
        if (bindWifi) Net.wifi(ctx)?.let { runCatching { it.bindSocket(this) } }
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
        try {
            addr = InetAddress.getByName(host)
            mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(keyBytes, "HmacSHA256")) }
            s = openUdpSocket(bindWifi)
            sock = s

            // Registrasi awal (seq=1 agar server selalu balas audio.stream mode=udp)
            if (!sendCtrl(s, addr, port, sid, mac, 1, 1, ctrlBuf, ctrlBb)) {
                bindWifi = !bindWifi
                runCatching { s.close() }
                s = openUdpSocket(bindWifi)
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
            val rxBb = ByteBuffer.wrap(rxBuf).order(ByteOrder.LITTLE_ENDIAN)
            val dp = DatagramPacket(rxBuf, rxBuf.size)

            fun reopen(): DatagramSocket? {
                bindWifi = !bindWifi
                return runCatching { openUdpSocket(bindWifi) }.getOrNull()?.also { ns ->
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

                // Deteksi rute UDP mati/terblokir (send() mengembalikan true tetapi tidak ada paket kembali):
                // ganti rute bindWifi <-> default & aktifkan jalur cadangan WebSocket audio.sub terpisah!
                val silenceMs = now - lastUdpRxAt
                if (!wsFallbackActive && ((!gotUdp && silenceMs >= 1300L) || (gotUdp && silenceMs >= 2600L))) {
                    if (now - lastReopenAt >= 1300L) {
                        lastReopenAt = now
                        runCatching { cur.close() }
                        s = reopen()
                    }
                    startWsFallback(myGen, host, port, fp, deviceId, token, sid, bindWifi, onModeChanged)
                    continue
                }

                if (now - lastKeepAlive >= 1500L) {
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
                if (n < 20) continue
                if (dp.address != addr) continue
                if (rxBuf[0] != 'P'.code.toByte() || rxBuf[1] != 'M'.code.toByte() ||
                    rxBuf[2] != 'A'.code.toByte() || rxBuf[3] != '1'.code.toByte()
                ) continue
                if (rxBb.getInt(4) != sid) continue

                val seq = rxBb.getInt(8).toLong() and 0xFFFFFFFFL
                val sr = (rxBb.getShort(12).toInt() and 0xFFFF) * 100
                val len = rxBb.getShort(14).toInt() and 0xFFFF
                if (len in 4..1024 && 16 + len <= n) {
                    lastUdpRxAt = SystemClock.uptimeMillis()
                    if (!gotUdp || wsFallbackActive) {
                        gotUdp = true
                        if (wsFallbackActive) stopWsFallback()
                        onModeChanged("udp")
                    }
                    enqueue(seq, sr, rxBuf, 16, len)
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
        val targetBuf = maxOf(minBuf, sr * 4 * 60 / 1000) // ~60 ms FastMixer buffer: mencegah underrun HAL saat pemakaian lama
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
            .setBufferSizeInBytes(targetBuf)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .build()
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
        val frames = minOf(len / 4, 48) // ~1 ms micro fade-in mencegah klik saat recovery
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
        // Pindahkan frame terakhir ke slot +4, lalu isi posisi p2 dengan rata-rata p1 & p2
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
        if (now - lastGlitchAt > 600L) {
            targetPrebuf = minOf(targetPrebuf + 2, MAX_PREBUFFER)
        }
        lastGlitchAt = now
    }

    private fun playLoop(myGen: Int) {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO) }
        var track: AudioTrack? = null
        var curRate = 0
        val outBuf = ByteArray(1032) // +8 byte ruang aman untuk stretchOneFrameSmooth
        var lastLen = 960
        var lastPktAt = 0L
        var needFadeIn = false
        var consecLow = 0

        try {
            while (running && gen.get() == myGen) {
                var gotLen = 0
                var gotRate = curRate
                var ahead = 0
                var curTarget = MIN_PREBUFFER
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
                    if (!primed) {
                        val ready = (maxSeq - playSeq + 1).toInt()
                        val maxWaitMs = (targetPrebuf * 7L).coerceIn(45L, 110L)
                        if (ready < targetPrebuf && now - firstArrivalAt < maxWaitMs) {
                            lock.wait(5)
                            waitOnly = true
                            return@synchronized
                        }
                        primed = true
                        needFadeIn = true
                        lastPktAt = now
                    }

                    // Jika lancar selama 20 detik tanpa glitch, turunkan target prebuffer perlahan kembali ke 30 ms
                    if (targetPrebuf > MIN_PREBUFFER && now - lastGlitchAt > 20_000L) {
                        targetPrebuf--
                        lastGlitchAt = now
                    }
                    curTarget = targetPrebuf

                    ahead = (maxSeq - playSeq).toInt()
                    if (ahead > curTarget + 24) {
                        playSeq = maxSeq - curTarget
                        ahead = curTarget
                        needFadeIn = true
                    }

                    val idx = (playSeq and SLOT_MASK.toLong()).toInt()
                    if (slotSeq[idx] == playSeq) {
                        gotLen = slotLen[idx]
                        gotRate = slotRate[idx]
                        System.arraycopy(slotBuf[idx], 0, outBuf, 0, gotLen)
                        slotSeq[idx] = -1L
                        playSeq++
                        ahead = (maxSeq - playSeq).toInt()
                        lastPktAt = now
                    } else if (ahead > 0) {
                        // Paket lebih baru sudah tiba: tunggu sebentar agar paket Wi-Fi retransmisi sempat masuk
                        lock.wait(if (ahead <= 4) 18L else 10L)
                        if (slotSeq[idx] == playSeq) {
                            gotLen = slotLen[idx]
                            gotRate = slotRate[idx]
                            System.arraycopy(slotBuf[idx], 0, outBuf, 0, gotLen)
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
                        // Menunggu burst WASAPI berikutnya secara alami (tanpa panik memutus AudioTrack)
                        lock.wait(22)
                        val tNow = SystemClock.uptimeMillis()
                        if (slotSeq[idx] == playSeq) {
                            gotLen = slotLen[idx]
                            gotRate = slotRate[idx]
                            System.arraycopy(slotBuf[idx], 0, outBuf, 0, gotLen)
                            slotSeq[idx] = -1L
                            playSeq++
                            ahead = (maxSeq - playSeq).toInt()
                            lastPktAt = tNow
                        } else {
                            val silentMs = tNow - lastPktAt
                            if (silentMs >= 220L) {
                                streamIdle = true
                            } else if (silentMs >= 45L && track != null) {
                                // Jeda Wi-Fi 45-220 ms: isi PLC lembut & perluas jitter buffer agar tidak terulang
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
                    lastLen = gotLen
                    if (track == null || curRate != gotRate) {
                        runCatching { track?.stop() }
                        runCatching { track?.release() }
                        curRate = gotRate
                        track = runCatching { buildTrack(curRate).apply { play() } }.getOrNull()
                        needFadeIn = true
                    }
                    val t = track ?: continue
                    if (t.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        runCatching { t.play() }
                        needFadeIn = true
                    }
                    if (needFadeIn) {
                        fadeInPcm(outBuf, gotLen)
                        needFadeIn = false
                    }
                    // Kompensasi clock-drift dua arah bebas klik (menjaga buffer tetap di sekitar curTarget):
                    val writeLen = when {
                        ahead >= curTarget + 5 -> {
                            consecLow = 0
                            trimOneFrameSmooth(outBuf, gotLen)
                        }
                        ahead <= maxOf(1, curTarget - 3) -> {
                            consecLow++
                            if (consecLow >= 3) stretchOneFrameSmooth(outBuf, gotLen) else gotLen
                        }
                        else -> {
                            consecLow = 0
                            gotLen
                        }
                    }
                    t.write(outBuf, 0, writeLen, AudioTrack.WRITE_BLOCKING)
                } else if (lostPkt && track != null && curRate > 0) {
                    // PLC halus untuk paket yang hilang atau jitter Wi-Fi singkat
                    decayPcm(outBuf, lastLen, 0.72f)
                    track.write(outBuf, 0, lastLen, AudioTrack.WRITE_BLOCKING)
                } else if (streamIdle && track != null && curRate > 0) {
                    // Audio PC benar-benar berhenti (> 220 ms): fade-out halus lalu pause AudioTrack tanpa pop
                    if (track.playState == AudioTrack.PLAYSTATE_PLAYING) {
                        decayPcm(outBuf, lastLen, 0.55f)
                        track.write(outBuf, 0, lastLen, AudioTrack.WRITE_BLOCKING)
                        decayPcm(outBuf, lastLen, 0.30f)
                        track.write(outBuf, 0, lastLen, AudioTrack.WRITE_BLOCKING)
                        outBuf.fill(0, 0, lastLen)
                        track.write(outBuf, 0, lastLen, AudioTrack.WRITE_BLOCKING)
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
