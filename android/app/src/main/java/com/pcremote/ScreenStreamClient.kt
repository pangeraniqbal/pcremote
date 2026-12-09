package com.pcremote

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Process
import android.os.SystemClock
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
import org.json.JSONObject
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import javax.net.SocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager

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
        runCatching { receiveBufferSize = 524288 }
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
 * Klien streaming layar Windows -> Android berlatensi rendah (hingga 50 FPS adaptif + ACK pacing):
 * - Berjalan di koneksi TLS WebSocket TERPISAH agar tidak pernah mengganggu trackpad, tombol, atau Speaker HP.
 * - Mailbox 1-slot (latest-frame-only) + frame ACK agar buffer TCP tidak pernah menumpuk delay.
 * - Triple-buffered Bitmap reuse (inBitmap RGB_565: 2x lebih ringan memori & upload GPU, bebas jeda GC).
 */
class ScreenStreamClient(
    private val ctx: Context,
    private val scope: CoroutineScope,
) {
    val frame = MutableStateFlow<ScreenFrame?>(null)
    val connected = MutableStateFlow(false)

    private class PendingPkt(val w: Int, val h: Int, val seq: Long, val data: ByteArray)

    private val lock = Object()
    private var pending: PendingPkt? = null
    @Volatile private var decoding = false
    private var decodeThread: Thread? = null

    private val gen = AtomicInteger(0)
    private var job: Job? = null
    @Volatile private var activeWs: WebSocket? = null
    @Volatile private var lastRxAt = 0L

    private fun buildClient(fp: String?, useWifiBind: Boolean): OkHttpClient {
        val trust = PinTrust(fp)
        val sc = SSLContext.getInstance("TLS")
        sc.init(null, arrayOf<TrustManager>(trust), null)
        val rawFactory = (if (useWifiBind) Net.wifi(ctx)?.socketFactory else null) ?: SocketFactory.getDefault()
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

    @Synchronized
    fun start(host: String, port: Int, fp: String, deviceId: String, token: String, preferWifiBind: Boolean = true) {
        stop(clearFrame = false)
        if (host.isBlank() || deviceId.isBlank() || token.isBlank()) return

        val myGen = gen.incrementAndGet()
        decoding = true
        val dt = Thread({ decodeLoop() }, "pcremote-screen-decode").apply {
            isDaemon = true
            start()
        }
        decodeThread = dt

        job = scope.launch {
            runLoop(myGen, host, port, fp, deviceId, token, preferWifiBind)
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
        synchronized(lock) {
            pending = null
            lock.notifyAll()
        }
        val dt = decodeThread; decodeThread = null
        dt?.interrupt()
        if (dt != null && dt !== Thread.currentThread()) runCatching { dt.join(150) }

        if (clearFrame) frame.value = null
    }

    private fun enqueueBinary(bytes: ByteArray) {
        if (!decoding || bytes.size <= 12) return
        if (bytes[0] != 'P'.code.toByte() || bytes[1] != 'S'.code.toByte() ||
            bytes[2] != 'C'.code.toByte() || bytes[3] != '1'.code.toByte()
        ) return
        val w = (bytes[4].toInt() and 0xFF) or ((bytes[5].toInt() and 0xFF) shl 8)
        val h = (bytes[6].toInt() and 0xFF) or ((bytes[7].toInt() and 0xFF) shl 8)
        val seq = ((bytes[8].toLong() and 0xFFL)) or
            ((bytes[9].toLong() and 0xFFL) shl 8) or
            ((bytes[10].toLong() and 0xFFL) shl 16) or
            ((bytes[11].toLong() and 0xFFL) shl 24)
        if (w !in 64..4096 || h !in 64..4096) return

        synchronized(lock) {
            pending = PendingPkt(w, h, seq, bytes)
            lock.notify()
        }
    }

    private fun decodeLoop() {
        runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_DISPLAY) }
        val pool = arrayOfNulls<Bitmap>(3)
        var slot = 0
        var localSeq = 0L

        try {
            while (decoding) {
                val pkt = synchronized(lock) {
                    while (decoding && pending == null) {
                        lock.wait(250)
                    }
                    val p = pending
                    pending = null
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
                }
                // Kirim ACK ringan segera setelah frame selesai didekode agar pacing PC tepat real-time tanpa bufferbloat
                if (decoding) {
                    activeWs?.send("{\"t\":\"s.ack\",\"s\":${pkt.seq}}")
                }
            }
        } catch (_: InterruptedException) {
        } finally {
            for (i in pool.indices) pool[i] = null
        }
    }

    private suspend fun runLoop(myGen: Int, host: String, port: Int, fp: String, deviceId: String, token: String, preferWifiBind: Boolean) {
        var fails = 0
        while (gen.get() == myGen) {
            currentCoroutineContext().ensureActive()
            val closed = CompletableDeferred<Unit>()
            val ready = CompletableDeferred<Boolean>()
            val useWifiBind = if (fails % 2 == 0) preferWifiBind else !preferWifiBind
            val http = runCatching { buildClient(fp, useWifiBind) }.getOrNull()
            if (http == null) {
                fails++
                delay(minOf(800L * fails, 3000L))
                continue
            }

            val subMsg = JSONObject()
                .put("t", "screen.sub")
                .put("id", deviceId)
                .put("token", token)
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
                        "screen.ok" -> ready.complete(true)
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
