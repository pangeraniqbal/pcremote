package com.pcremote

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import android.view.Surface
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import javax.net.SocketFactory
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager
import kotlin.math.abs

fun sha256Hex(b: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(b).joinToString("") { "%02x".format(it) }

/**
 * Trust manager berbasis "pin" sidik jari sertifikat PC.
 * - Saat pairing (expected == null): terima sertifikat pertama dan catat sidik jarinya (TOFU).
 * - Setelah itu: hanya terima sertifikat dengan sidik jari yang sama (seperti SSH known_hosts).
 */
@SuppressLint("CustomX509TrustManager", "TrustAllX509TrustManager")
class PinTrust(expected: String?) : X509TrustManager {
    private val expected: String? = expected?.takeIf { it.isNotBlank() }
    @Volatile var seen: String? = null
    @Volatile var mismatch = false

    override fun checkClientTrusted(chain: Array<X509Certificate>, authType: String) {}

    override fun checkServerTrusted(chain: Array<X509Certificate>, authType: String) {
        val fp = sha256Hex(chain[0].encoded)
        seen = fp
        val exp = expected
        if (exp != null && !exp.equals(fp, ignoreCase = true)) {
            mismatch = true
            throw CertificateException("PC certificate fingerprint changed")
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

class Opened(val res: Open, val ws: WebSocket, val trust: PinTrust)

/** Mematikan Nagle's algorithm (TCP_NODELAY) + SO_KEEPALIVE + IPTOS_LOWDELAY agar input instan & tahan jeda Wi-Fi. */
private class NoDelaySocketFactory(private val base: SocketFactory) : SocketFactory() {
    private fun tune(s: Socket): Socket = s.apply {
        runCatching { tcpNoDelay = true }
        runCatching { keepAlive = true }
        runCatching { trafficClass = 0x10 }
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
 * Menangani seluruh siklus koneksi: connect -> auth (token tersimpan) -> heartbeat ->
 * reconnect otomatis (+ cari ulang PC lewat ID bila IP berubah). Pairing hanya sekali.
 */
class ConnectionManager(
    private val ctx: Context,
    private val store: Store,
    private val scope: CoroutineScope,
) {
    val state = MutableStateFlow<Conn>(Conn.Boot)
    val serverName = MutableStateFlow("")
    val serverVer = MutableStateFlow("")
    val media = MutableStateFlow(MediaInfo())
    val audio = MutableStateFlow(AudioInfo())
    val sys = MutableStateFlow(SysInfo())
    val activeApp = MutableStateFlow(ActiveAppInfo())
    val pcApps = MutableStateFlow<List<AppItem>?>(null)
    val mixer = MutableStateFlow<List<MixerItem>>(emptyList())
    val audioOutputs = MutableStateFlow<List<AudioOutputItem>>(emptyList())
    val openWindows = MutableStateFlow<List<OpenWindowItem>>(emptyList())
    val liveWindows = MutableStateFlow<List<LiveWindowItem>>(emptyList())
    val peekWindows = MutableStateFlow<List<PeekWindowItem>>(emptyList())
    val screenTarget = MutableStateFlow(ScreenTargetState())
    val cursorPos = MutableSharedFlow<Pair<Int, Int>>(extraBufferCapacity = 4)
    val audioStream = MutableStateFlow(false)
    val audioStreamMode = MutableStateFlow("")
    val phoneMicActive = MutableStateFlow(false)
    val phoneMicMuted = MutableStateFlow(false)
    val phoneMicMode = MutableStateFlow("")
    val phoneMicStatus = MutableStateFlow(PhoneMicStatus())
    val soundToMic = MutableStateFlow(false)
    val webcamActive = MutableStateFlow(false)
    val webcamStatus = MutableStateFlow(WebcamStatus())
    val screenStream = MutableStateFlow(false)
    val extScreenActive = MutableStateFlow(false)
    val drivers = MutableStateFlow(DriversStatus())
    val gamepadStatus = MutableStateFlow(GamepadStatus())
    val gamepadKeepAlive = MutableStateFlow(false)
    val gamepadRumble = MutableSharedFlow<Pair<Int, Int>>(extraBufferCapacity = 8)
    val extDisplay = MutableStateFlow(ExtDisplayInfo())
    val macroProg = MutableStateFlow(MacroProgress())
    val soundProg = MutableStateFlow(SoundProgress())
    val handoffIncoming = MutableSharedFlow<HandoffIncoming>(extraBufferCapacity = 4)
    val errors = MutableSharedFlow<String>(extraBufferCapacity = 8)

    private val screenClient = ScreenStreamClient(ctx, scope)
    val screenFrame = screenClient.frame
    val screenConnected = screenClient.connected
    val screenIsH264 = screenClient.isH264
    val screenHasVideoFrame = screenClient.hasVideoFrame
    val screenVideoSize = screenClient.videoSize
    val screenFps = screenClient.fps
    val screenServerMode = screenClient.serverMode
    val udpMouseReady = MutableStateFlow(false)
    val userStreamMode = MutableStateFlow(StreamMode.AUTO)
    val effectiveStreamMode = MutableStateFlow(StreamMode.BALANCED)
    val screenCodecPref = MutableStateFlow("auto")
    val measuredJitterMs = MutableStateFlow(0)
    val linkType = MutableStateFlow("Wi-Fi")
    fun attachScreenSurface(surface: Surface) = screenClient.attachSurface(surface)
    fun refreshScreenSurfaceFrameRate(surface: Surface) = screenClient.refreshSurfaceFrameRate(surface)
    fun detachScreenSurface(surface: Surface) = screenClient.detachSurface(surface)
    private val pcSounds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val liveIconCache = java.util.concurrent.ConcurrentHashMap<String, String>()
    private val pendingSoundSaves = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private val pendingSnaps = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<SnapResponse>>()
    private val pendingHandoffSends = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<HandoffSendResponse>>()
    private val pendingFileResults = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<HandoffFileResponse>>()
    private val pendingFileAcks = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Int>>()

    private fun failAllPendingHandoffs(reason: String) {
        pendingSnaps.keys.toList().forEach { k ->
            pendingSnaps.remove(k)?.complete(SnapResponse(ok = false, err = reason))
        }
        pendingHandoffSends.keys.toList().forEach { k ->
            pendingHandoffSends.remove(k)?.complete(HandoffSendResponse(ok = false, err = reason))
        }
        pendingFileResults.keys.toList().forEach { k ->
            pendingFileResults.remove(k)?.complete(HandoffFileResponse(ok = false, err = reason))
        }
        pendingFileAcks.keys.toList().forEach { k ->
            pendingFileAcks.remove(k)?.complete(-1)
        }
    }

    // ---- Mesin Auto-Jitter (P90 adaptif: cepat naik 3.5 dtk saat Wi-Fi padat, lambat turun 30 dtk agar anti flip-flop) ----
    private val jitterLock = Object()
    private val jitterRing = IntArray(32)
    private val jitterSorted = IntArray(32)
    private var jitterCount = 0
    private var jitterIdx = 0
    private var lastJitterPublishAt = 0L
    private var wantUpSince = 0L
    private var wantDownSince = 0L
    @Volatile private var lastPingSentAtMs = 0L
    @Volatile private var prevPingRttMs = -1L

    private fun buildBaseClient(): OkHttpClient = OkHttpClient.Builder()
        .dispatcher(Dispatcher().apply { maxRequests = 64; maxRequestsPerHost = 32 })
        .connectTimeout(4000, TimeUnit.MILLISECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(15000, TimeUnit.MILLISECONDS)
        .retryOnConnectionFailure(false)
        .build()

    @Volatile private var base: OkHttpClient = buildBaseClient()
    @Volatile private var ws: WebSocket? = null
    @Volatile private var pendingWs: WebSocket? = null
    @Volatile private var lastWsRxAt = 0L
    @Volatile private var lastResumeReconnectAt = 0L
    @Volatile private var lastGoodWifiBind = true
    private val sessionGen = AtomicLong(0)
    private val audioToggleGen = AtomicInteger(0)
    private val micToggleGen = AtomicInteger(0)
    @Volatile private var micAutoDefaultPref = true
    @Volatile private var micSoundToMicPref = true
    private var job: Job? = null
    private var pingCheckJob: Job? = null
    private var netCallback: ConnectivityManager.NetworkCallback? = null
    private var ethNetCallback: ConnectivityManager.NetworkCallback? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private fun resetHttpEngine() {
        val old = base
        base = buildBaseClient()
        runCatching { old.dispatcher.cancelAll() }
        runCatching { old.connectionPool.evictAll() }
        runCatching { old.dispatcher.executorService.shutdown() }
    }
    private val audioPlayer = PhoneAudioPlayer(ctx)
    private val micStreamer = PhoneMicStreamer(ctx)
    val phoneMicLevel = micStreamer.level
    private val webcamStreamer = ProWebcamStreamer(ctx)
    val webcamConnected = webcamStreamer.connected
    val webcamFps = webcamStreamer.fps
    val webcamCodec = webcamStreamer.codecLabel
    private val streamExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pcremote-stream-ctl").apply { isDaemon = true }
    }

    init {
        audioPlayer.onJitterSample = { recordJitterSample(it) }
        audioPlayer.onFocusLost = {
            if (audioStream.value) {
                scope.launch { setPhoneSpeaker(false) }
            }
        }
        screenClient.onJitterSample = { recordJitterSample(it) }
        scope.launch {
            store.micPrefs.collect { mp ->
                micStreamer.gain = mp.gain
                micStreamer.noiseGateEnabled = mp.noiseGate
                micAutoDefaultPref = mp.autoDefault
                micSoundToMicPref = mp.soundToMic
            }
        }
        scope.launch {
            store.streamMode.collect { mode ->
                userStreamMode.value = mode
                recomputeStreamMode(force = true)
            }
        }
        scope.launch {
            store.screenCodec.collect { codec ->
                val changed = screenCodecPref.value != codec
                screenCodecPref.value = codec
                applyScreenCodecPreference(restartIfNeeded = changed)
            }
        }
    }

    /** Versi Windows 24.1 & 24.2 memiliki bug pointer COM H.264 (layar hitam) -> paksa JPEG otomatis agar selalu aman. */
    private fun isBlackScreenLegacyServer(ver: String): Boolean {
        val v = ver.trim()
        return v == "24.1" || v == "24.2" || v.startsWith("24.1.") || v.startsWith("24.2.")
    }

    private fun applyScreenCodecPreference(restartIfNeeded: Boolean) {
        val wantJpeg = screenCodecPref.value == "jpeg" || isBlackScreenLegacyServer(serverVer.value)
        screenClient.setForceJpeg(wantJpeg)
        if (restartIfNeeded && !wantJpeg && (screenStream.value || extScreenActive.value) && screenClient.isRunning()) {
            val host = curHost
            val port = curPort
            val fp = curFp
            val devId = curDeviceId
            val token = curToken
            val wifiBind = lastGoodWifiBind
            val mon = if (extScreenActive.value) 1 else 0
            if (state.value is Conn.Online && ws != null && host.isNotBlank() && devId.isNotBlank() && token.isNotBlank()) {
                streamExec.execute {
                    if (screenStream.value || extScreenActive.value) {
                        screenClient.start(host, port, fp, devId, token, preferWifiBind = wifiBind, mon = mon)
                    }
                }
            }
        }
    }

    private fun modeRank(m: StreamMode): Int = when (m) {
        StreamMode.REALTIME -> 0
        StreamMode.SMOOTH -> 2
        else -> 1
    }

    private fun modeFromRank(r: Int): StreamMode = when {
        r <= 0 -> StreamMode.REALTIME
        r >= 2 -> StreamMode.SMOOTH
        else -> StreamMode.BALANCED
    }

    private fun applyEffectiveStreamMode(eff: StreamMode, sendToPc: Boolean = true) {
        val clean = if (eff == StreamMode.AUTO) StreamMode.BALANCED else eff
        val changed = effectiveStreamMode.value != clean
        effectiveStreamMode.value = clean
        screenClient.setStreamMode(clean)
        audioPlayer.setStreamMode(clean)
        if ((changed || sendToPc) && state.value is Conn.Online && ws != null) {
            send("stream.mode") { put("mode", clean.key) }
        }
    }

    private fun recordJitterSample(ms: Int) {
        val clamped = ms.coerceIn(0, 250)
        val now = SystemClock.elapsedRealtime()
        var publishP90 = -1
        synchronized(jitterLock) {
            jitterRing[jitterIdx] = clamped
            jitterIdx = (jitterIdx + 1) and 31
            if (jitterCount < 32) jitterCount++
            if (now - lastJitterPublishAt >= 500L && jitterCount >= 4) {
                lastJitterPublishAt = now
                val n = jitterCount
                System.arraycopy(jitterRing, 0, jitterSorted, 0, n)
                java.util.Arrays.sort(jitterSorted, 0, n)
                publishP90 = jitterSorted[((n - 1) * 9) / 10]
            }
        }
        if (publishP90 >= 0) {
            measuredJitterMs.value = publishP90
            recomputeStreamMode(force = false)
        }
    }

    private fun recomputeStreamMode(force: Boolean) {
        val user = userStreamMode.value
        if (user != StreamMode.AUTO) {
            synchronized(jitterLock) {
                wantUpSince = 0L
                wantDownSince = 0L
            }
            applyEffectiveStreamMode(user, sendToPc = force)
            return
        }
        val now = SystemClock.elapsedRealtime()
        val p90 = measuredJitterMs.value
        val wired = linkType.value != "Wi-Fi"
        val audioOnWsOverWifi = audioStream.value && audioStreamMode.value == "ws" && !wired

        val desired = when {
            wired && p90 <= 12 -> StreamMode.REALTIME
            audioOnWsOverWifi || p90 >= 40 -> StreamMode.SMOOTH
            p90 >= 14 -> StreamMode.BALANCED
            else -> StreamMode.REALTIME
        }

        if (force) {
            val hasData = synchronized(jitterLock) {
                wantUpSince = 0L
                wantDownSince = 0L
                jitterCount >= 4
            }
            val initMode = if (wired) StreamMode.REALTIME else if (!hasData) StreamMode.BALANCED else desired
            applyEffectiveStreamMode(initMode, sendToPc = true)
            return
        }

        val cur = effectiveStreamMode.value
        val curR = modeRank(cur)
        val desR = modeRank(desired)
        var nextMode: StreamMode? = null
        synchronized(jitterLock) {
            when {
                desR > curR -> {
                    wantDownSince = 0L
                    if (wantUpSince == 0L) wantUpSince = now
                    val holdMs = if (p90 >= 65 || audioOnWsOverWifi) 1500L else 3500L
                    if (now - wantUpSince >= holdMs) {
                        wantUpSince = 0L
                        nextMode = desired
                    }
                }
                desR < curR -> {
                    wantUpSince = 0L
                    if (wantDownSince == 0L) wantDownSince = now
                    val holdMs = if (wired) 2000L else 30_000L
                    if (now - wantDownSince >= holdMs) {
                        wantDownSince = 0L
                        nextMode = modeFromRank(curR - 1)
                    }
                }
                else -> {
                    wantUpSince = 0L
                    wantDownSince = 0L
                }
            }
        }
        nextMode?.let { applyEffectiveStreamMode(it, sendToPc = true) }
    }
    @Volatile private var curHost = ""
    @Volatile private var curPort = 0
    @Volatile private var curFp = ""
    @Volatile private var curDeviceId = ""
    @Volatile private var curToken = ""
    @Volatile private var curUdpSid = 0
    @Volatile private var curUdpKey = ""

    // ---- Jalur cepat UDP terautentikasi (PMV2, 28 byte) khusus gerakan & scroll trackpad ----
    private val udpExec = Executors.newSingleThreadExecutor { r ->
        Thread(r, "pcremote-udp").apply { isDaemon = true; priority = Thread.MAX_PRIORITY }
    }
    @Volatile private var udpReady = false
    @Volatile private var udpBindWifi = true
    @Volatile private var udpHost = ""
    @Volatile private var udpKeyBytes: ByteArray? = null
    @Volatile private var udpSock: DatagramSocket? = null
    @Volatile private var udpAddr: InetAddress? = null
    @Volatile private var udpPort = 0
    @Volatile private var udpSid = 0
    private var udpMac: Mac? = null
    private val udpSeq = AtomicInteger(0)
    private val gpUdpSeq = AtomicInteger(0)
    private val udpBuf = ByteArray(28)
    private val udpBb = ByteBuffer.wrap(udpBuf).order(ByteOrder.LITTLE_ENDIAN)
    private val gpUdpBuf = ByteArray(32)
    private val gpUdpBb = ByteBuffer.wrap(gpUdpBuf).order(ByteOrder.LITTLE_ENDIAN)

    private fun startUdp(host: String, port: Int, sid: Int, keyB64: String, preferWifiBind: Boolean = true) {
        stopUdp()
        if (sid == 0 || keyB64.isBlank()) return
        val keyBytes = runCatching { Base64.decode(keyB64, Base64.DEFAULT) }.getOrNull() ?: return
        udpHost = host
        udpKeyBytes = keyBytes
        udpBindWifi = preferWifiBind
        openUdpSocketAndProbe(host, port, sid, keyBytes, preferWifiBind)
    }

    private fun openUdpSocketAndProbe(host: String, port: Int, sid: Int, keyBytes: ByteArray, bindWifi: Boolean) {
        udpExec.execute {
            runCatching {
                runCatching { udpSock?.close() }
                val s = DatagramSocket()
                Net.networkForHost(ctx, host, bindWifi)?.let { runCatching { it.bindSocket(s) } }
                runCatching { s.trafficClass = 0x10 }
                val addr = InetAddress.getByName(host)
                val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(keyBytes, "HmacSHA256")) }
                udpSock = s
                udpAddr = addr
                udpPort = port
                udpSid = sid
                udpMac = mac
                udpSeq.set(0)
                gpUdpSeq.set(0)
                udpReady = false
                udpMouseReady.value = false
                sendUdpRaw(0, 0, 0)
            }
        }
    }

    private fun retryUdpAlternateRoute() {
        val h = udpHost
        val p = udpPort
        val sid = udpSid
        val kb = udpKeyBytes ?: return
        if (udpReady || h.isBlank() || sid == 0 || p == 0) return
        val nextBind = !udpBindWifi
        udpBindWifi = nextBind
        openUdpSocketAndProbe(h, p, sid, kb, nextBind)
    }

    private fun stopUdp() {
        udpReady = false
        udpMouseReady.value = false
        udpSid = 0
        val old = udpSock
        udpSock = null
        udpAddr = null
        udpExec.execute {
            runCatching { old?.close() }
            udpMac = null
        }
    }

    private fun sendUdpRaw(kind: Byte, dx: Int, dy: Int) {
        val s = udpSock ?: return
        val addr = udpAddr ?: return
        val mac = udpMac ?: return
        val sid = udpSid
        if (sid == 0) return
        val seq = if (kind.toInt() == 0) 0 else udpSeq.incrementAndGet()
        udpBb.clear()
        udpBuf[0] = 'P'.code.toByte()
        udpBuf[1] = 'M'.code.toByte()
        udpBuf[2] = 'V'.code.toByte()
        udpBuf[3] = '2'.code.toByte()
        udpBb.putInt(4, sid)
        udpBb.putInt(8, seq)
        udpBuf[12] = kind
        udpBb.putShort(13, dx.coerceIn(-32000, 32000).toShort())
        udpBb.putShort(15, dy.coerceIn(-32000, 32000).toShort())
        udpBuf[17] = 0; udpBuf[18] = 0; udpBuf[19] = 0
        mac.reset()
        mac.update(udpBuf, 0, 20)
        val tag = mac.doFinal()
        System.arraycopy(tag, 0, udpBuf, 20, 8)
        runCatching { s.send(DatagramPacket(udpBuf, 28, addr, udpPort)) }
    }

    private fun sendGamepadUdpRaw(buttons: Int, lx: Int, ly: Int, rx: Int, ry: Int, lt: Int, rt: Int) {
        val s = udpSock ?: return
        val addr = udpAddr ?: return
        val mac = udpMac ?: return
        val sid = udpSid
        if (sid == 0) return
        val seq = gpUdpSeq.incrementAndGet()
        gpUdpBb.clear()
        gpUdpBuf[0] = 'P'.code.toByte()
        gpUdpBuf[1] = 'M'.code.toByte()
        gpUdpBuf[2] = 'G'.code.toByte()
        gpUdpBuf[3] = '1'.code.toByte()
        gpUdpBb.putInt(4, sid)
        gpUdpBb.putInt(8, seq)
        gpUdpBb.putShort(12, (buttons and 0xFFFF).toShort())
        gpUdpBb.putShort(14, lx.coerceIn(-32768, 32767).toShort())
        gpUdpBb.putShort(16, ly.coerceIn(-32768, 32767).toShort())
        gpUdpBb.putShort(18, rx.coerceIn(-32768, 32767).toShort())
        gpUdpBb.putShort(20, ry.coerceIn(-32768, 32767).toShort())
        gpUdpBuf[22] = lt.coerceIn(0, 255).toByte()
        gpUdpBuf[23] = rt.coerceIn(0, 255).toByte()
        mac.reset()
        mac.update(gpUdpBuf, 0, 24)
        val tag = mac.doFinal()
        System.arraycopy(tag, 0, gpUdpBuf, 24, 8)
        runCatching { s.send(DatagramPacket(gpUdpBuf, 32, addr, udpPort)) }
    }

    @Volatile private var lastNetKickAt = 0L
    @Volatile private var preferredUsbHost: String? = null
    @Volatile private var lastUsbSwitchAt = 0L
    private var usbReceiver: BroadcastReceiver? = null
    private var usbProbeJob: Job? = null

    // ------------------------------------------------------------------ network & USB plug-and-play monitor (Wi-Fi + USB ADB + USB Tethering)
    private fun registerNetWatch() {
        runCatching {
            val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            if (netCallback == null) {
                val req = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                    .build()
                val cb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        val now = SystemClock.elapsedRealtime()
                        if (state.value is Conn.Lost && now - lastNetKickAt > 1500L) {
                            lastNetKickAt = now
                            scope.launch { reconnectNow() }
                        }
                    }
                }
                cm.registerNetworkCallback(req, cb)
                netCallback = cb
            }
            if (ethNetCallback == null) {
                val ethReq = NetworkRequest.Builder()
                    .addTransportType(NetworkCapabilities.TRANSPORT_ETHERNET)
                    .build()
                val ethCb = object : ConnectivityManager.NetworkCallback() {
                    override fun onAvailable(network: Network) {
                        val now = SystemClock.elapsedRealtime()
                        if (state.value is Conn.Lost && now - lastNetKickAt > 1200L) {
                            lastNetKickAt = now
                            scope.launch { reconnectNow() }
                        } else if (state.value is Conn.Online && linkType.value == "Wi-Fi") {
                            scheduleUsbAutoSwitch(preferTetherOnly = true, fast = true)
                        }
                    }

                    override fun onLost(network: Network) {
                        if (linkType.value == "USB LAN") {
                            onUsbDisconnected()
                        }
                    }
                }
                cm.registerNetworkCallback(ethReq, ethCb)
                ethNetCallback = ethCb
            }
            if (usbReceiver == null) {
                val filter = IntentFilter().apply {
                    addAction(Intent.ACTION_POWER_CONNECTED)
                    addAction(Intent.ACTION_POWER_DISCONNECTED)
                    addAction("android.hardware.usb.action.USB_STATE")
                    addAction("android.net.conn.TETHER_STATE_CHANGED")
                }
                val rx = object : BroadcastReceiver() {
                    override fun onReceive(context: Context?, intent: Intent?) {
                        val action = intent?.action ?: return
                        when (action) {
                            Intent.ACTION_POWER_DISCONNECTED -> onUsbDisconnected()
                            Intent.ACTION_POWER_CONNECTED -> {
                                // Verifikasi BATTERY_PLUGGED_USB dilakukan setelah jeda 500ms agar sticky intent sempat terbarui
                                // (charger dinding AC / wireless otomatis dilewati dengan 0 paket probe!).
                                scheduleUsbAutoSwitch(preferTetherOnly = false, fast = false)
                            }
                            "android.hardware.usb.action.USB_STATE" -> {
                                val usbConn = intent.getBooleanExtra("connected", false)
                                val rndisOn = intent.getBooleanExtra("rndis", false)
                                if (!usbConn) {
                                    onUsbDisconnected()
                                } else {
                                    scheduleUsbAutoSwitch(preferTetherOnly = false, fast = rndisOn)
                                }
                            }
                            "android.net.conn.TETHER_STATE_CHANGED" -> {
                                if (Net.hasUsbTetherInterface()) {
                                    scheduleUsbAutoSwitch(preferTetherOnly = true, fast = true)
                                } else if (linkType.value == "USB LAN") {
                                    onUsbDisconnected()
                                }
                            }
                        }
                    }
                }
                val appCtx = ctx.applicationContext
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    appCtx.registerReceiver(rx, filter, Context.RECEIVER_EXPORTED)
                } else {
                    @Suppress("UnspecifiedRegisterReceiverFlag")
                    appCtx.registerReceiver(rx, filter)
                }
                usbReceiver = rx
            }
        }
    }

    private fun unregisterNetWatch() {
        val cb = netCallback
        netCallback = null
        val ethCb = ethNetCallback
        ethNetCallback = null
        val rx = usbReceiver
        usbReceiver = null
        runCatching {
            val cm = ctx.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            if (cb != null) cm.unregisterNetworkCallback(cb)
            if (ethCb != null) cm.unregisterNetworkCallback(ethCb)
        }
        if (rx != null) {
            runCatching { ctx.applicationContext.unregisterReceiver(rx) }
        }
    }

    /**
     * Verifikasi cepat (~15-35 ms lewat USB) lewat TLS handshake + pin sidik jari sertifikat bahwa
     * target (127.0.0.1 ADB atau IP USB Tethering) benar-benar server AllDeck PC yang terpasang,
     * sehingga tidak pernah salah memutus Wi-Fi saat adb reverse basi atau dicolok ke PC lain.
     */
    private suspend fun probeVerifiedEndpoint(host: String, port: Int, expectedFp: String?): Boolean =
        withTimeoutOrNull(480L) {
            withContext(Dispatchers.IO) {
                var rawSock: Socket? = null
                var sslSock: SSLSocket? = null
                try {
                    val trust = PinTrust(expectedFp)
                    val sc = SSLContext.getInstance("TLS")
                    sc.init(null, arrayOf<TrustManager>(trust), null)
                    val sf = Net.networkForHost(ctx, host, preferWifiBind = false)?.socketFactory
                        ?: SocketFactory.getDefault()
                    val s = sf.createSocket()
                    rawSock = s
                    s.tcpNoDelay = true
                    s.connect(InetSocketAddress(host, port), 260)
                    val ssl = sc.socketFactory.createSocket(s, host, port, true) as SSLSocket
                    sslSock = ssl
                    ssl.soTimeout = 350
                    ssl.startHandshake()
                    !trust.mismatch && (expectedFp.isNullOrBlank() || trust.seen == expectedFp)
                } catch (_: Throwable) {
                    false
                } finally {
                    runCatching { sslSock?.close() }
                    runCatching { rawSock?.close() }
                }
            }
        } == true

    /**
     * Deteksi jalur kabel USB aktif untuk PC yang sudah dipairing:
     * 1. Prioritaskan USB Tethering / RNDIS jika aktif (mendukung UDP native + TCP penuh).
     * 2. Jalur Auto-ADB Plug & Play (`127.0.0.1:45820`) yang disiapkan otomatis oleh AllDeck Windows.
     */
    private suspend fun detectAvailableUsbHost(saved: Saved): String? {
        if (Net.hasUsbTetherInterface()) {
            val hit = Discovery.scanUsbOnly(ctx, saved.serverId, 750L).firstOrNull { it.id == saved.serverId }
            if (hit != null && probeVerifiedEndpoint(hit.host, hit.port, saved.fp)) {
                return hit.host
            }
        }
        if (probeVerifiedEndpoint("127.0.0.1", saved.port, saved.fp)) {
            return "127.0.0.1"
        }
        return null
    }

    /** Jadwalkan pengecekan otomatis saat kabel USB / USB Tethering terhubung untuk pindah mulus dari Wi-Fi -> USB. */
    private fun scheduleUsbAutoSwitch(preferTetherOnly: Boolean, fast: Boolean) {
        if (state.value is Conn.Unpaired || webcamActive.value) return
        if (state.value is Conn.Online && (linkType.value == "USB/ADB" || linkType.value == "USB LAN")) return
        usbProbeJob?.cancel()
        usbProbeJob = scope.launch {
            val delays = if (fast) {
                longArrayOf(250L, 900L, 1800L, 3200L)
            } else {
                longArrayOf(500L, 1200L, 1800L, 2800L, 4200L)
            }
            for (d in delays) {
                delay(d)
                if (state.value is Conn.Unpaired || webcamActive.value) return@launch
                if (state.value is Conn.Online && (linkType.value == "USB/ADB" || linkType.value == "USB LAN")) {
                    return@launch
                }
                if (!preferTetherOnly && !Net.isUsbDataPlugged(ctx)) return@launch
                if (preferTetherOnly && !Net.hasUsbTetherInterface()) return@launch

                val saved = store.saved() ?: return@launch
                val usbHost = if (preferTetherOnly) {
                    val hit = Discovery.scanUsbOnly(ctx, saved.serverId, 750L)
                        .firstOrNull { it.id == saved.serverId }
                    if (hit != null && probeVerifiedEndpoint(hit.host, hit.port, saved.fp)) hit.host else null
                } else {
                    detectAvailableUsbHost(saved)
                }

                if (usbHost != null) {
                    if (state.value is Conn.Online && curHost == usbHost) return@launch
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastUsbSwitchAt < 900L) return@launch
                    lastUsbSwitchAt = now
                    preferredUsbHost = usbHost
                    usbProbeJob = null
                    reconnectNow(rediscoverFirst = false)
                    return@launch
                }
            }
        }
    }

    /** Saat kabel USB dicabut / USB Tethering dimatikan: langsung kembali mulus ke IP Wi-Fi tersimpan (< 1 dtk). */
    private fun onUsbDisconnected() {
        usbProbeJob?.cancel()
        usbProbeJob = null
        val hadUsb = preferredUsbHost != null ||
            Net.isLoopback(curHost) ||
            Net.isUsbSubnet(curHost) ||
            linkType.value == "USB/ADB" ||
            linkType.value == "USB LAN"
        preferredUsbHost = null
        if (!hadUsb || state.value is Conn.Unpaired) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastUsbSwitchAt < 900L) return
        lastUsbSwitchAt = now
        if (state.value is Conn.Online || state.value is Conn.Connecting) {
            reconnectNow(rediscoverFirst = false)
        }
    }

    // ------------------------------------------------------------------ lifecycle
    fun start(rediscoverFirst: Boolean = false) {
        registerNetWatch()
        if (job?.isActive == true) return
        val myGen = sessionGen.incrementAndGet()
        job = scope.launch { runLoop(myGen, rediscoverFirst) }
    }

    fun stop() {
        sessionGen.incrementAndGet()
        usbProbeJob?.cancel()
        usbProbeJob = null
        pingCheckJob?.cancel()
        pingCheckJob = null
        job?.cancel()
        job = null
        val p = pendingWs; pendingWs = null
        p?.cancel()
        val w = ws; ws = null
        w?.cancel()
        if (state.value is Conn.Online) state.value = Conn.Connecting
        audioToggleGen.incrementAndGet()
        micToggleGen.incrementAndGet()
        audioStreamMode.value = ""
        phoneMicMode.value = ""
        webcamActive.value = false
        val clearScreen = !screenStream.value && !extScreenActive.value
        streamExec.execute {
            audioPlayer.stop()
            micStreamer.stop()
            webcamStreamer.stop()
            screenClient.stop(clearFrame = clearScreen)
        }
        stopUdp()
        failAllPendingHandoffs("Disconnected from PC")
        runCatching { base.dispatcher.cancelAll() }
        runCatching { base.connectionPool.evictAll() }
        releaseLock()
        unregisterNetWatch()
    }

    fun reconnectNow(rediscoverFirst: Boolean = true) {
        if (state.value !is Conn.Unpaired) state.value = Conn.Connecting
        stop()
        resetHttpEngine()
        start(rediscoverFirst)
    }

    /** Dipanggil saat aplikasi dibuka kembali (onResume): pastikan koneksi pulih instan tanpa perlu restart app. */
    fun onAppResume() {
        val s = state.value
        when (s) {
            is Conn.Online -> {
                pingNow()
                if (linkType.value == "Wi-Fi" && Net.isUsbDataPlugged(ctx)) {
                    scheduleUsbAutoSwitch(preferTetherOnly = false, fast = true)
                }
            }
            is Conn.Lost -> {
                val now = SystemClock.elapsedRealtime()
                if (now - lastResumeReconnectAt > 2000L) {
                    lastResumeReconnectAt = now
                    reconnectNow(rediscoverFirst = true)
                }
            }
            is Conn.Boot, is Conn.Connecting -> {
                if (job?.isActive != true) start(rediscoverFirst = true)
            }
            is Conn.Unpaired -> {}
        }
    }

    private fun handleUnpaired(reason: String) {
        scope.launch {
            serverVer.value = ""
            audioStream.value = false
            audioStreamMode.value = ""
            phoneMicActive.value = false
            phoneMicMuted.value = false
            phoneMicMode.value = ""
            soundToMic.value = false
            phoneMicStatus.value = PhoneMicStatus()
            webcamActive.value = false
            webcamStatus.value = WebcamStatus()
            screenStream.value = false
            extScreenActive.value = false
            gamepadKeepAlive.value = false
            gamepadStatus.value = GamepadStatus()
            extDisplay.value = ExtDisplayInfo()
            liveWindows.value = emptyList()
            liveIconCache.clear()
            AudioStreamService.stop(ctx)
            preferredUsbHost = null
            stop()
            store.clearSaved()
            state.value = Conn.Unpaired(reason)
        }
    }

    /** Verifikasi cepat (3.5 dtk) bahwa socket kontrol benar-benar hidup di sisi Windows; bila zombie langsung sambung ulang otomatis. */
    private fun verifyControlAlive() {
        val w = ws
        if (w == null) {
            if (state.value is Conn.Online) reconnectNow(rediscoverFirst = true)
            return
        }
        val sentAt = SystemClock.elapsedRealtime()
        lastPingSentAtMs = sentAt
        if (!w.send("{\"t\":\"ping\"}")) {
            reconnectNow(rediscoverFirst = true)
            return
        }
        val myGen = sessionGen.get()
        pingCheckJob?.cancel()
        pingCheckJob = scope.launch {
            delay(3500)
            if (sessionGen.get() == myGen && state.value is Conn.Online && ws === w && lastWsRxAt < sentAt) {
                reconnectNow(rediscoverFirst = true)
            }
        }
    }

    /** Dipanggil saat aplikasi kembali ke foreground: uji socket dengan ping nyata (jangan langsung putus koneksi yang masih sehat). */
    fun pingNow() {
        val w = ws
        if (state.value !is Conn.Online) return
        if (w == null) {
            reconnectNow(rediscoverFirst = true)
            return
        }
        verifyControlAlive()
        if (audioStream.value && audioStreamMode.value.isEmpty()) {
            audioPlayer.nudgeRegister()
            send("audio.stream") { put("on", true); put("codec", "opus") }
        }
    }

    fun updateHost(newHost: String) {
        val h = newHost.trim()
        if (h.isEmpty()) return
        scope.launch {
            val s = store.saved() ?: return@launch
            preferredUsbHost = null
            store.save(s.copy(host = h))
            reconnectNow(rediscoverFirst = false)
        }
    }

    /** Hapus pairing di HP dan minta PC melupakan perangkat ini. */
    fun forget() {
        scope.launch {
            serverVer.value = ""
            audioStream.value = false
            screenStream.value = false
            extScreenActive.value = false
            gamepadKeepAlive.value = false
            gamepadStatus.value = GamepadStatus()
            extDisplay.value = ExtDisplayInfo()
            liveWindows.value = emptyList()
            liveIconCache.clear()
            AudioStreamService.stop(ctx)
            preferredUsbHost = null
            send("unpair")
            delay(200)
            stop()
            store.clearSaved()
            state.value = Conn.Unpaired(null)
        }
    }

    // ------------------------------------------------------------------ connect loop
    private fun backoff(n: Int) = minOf(600L * n, 3000L)

    private suspend fun runLoop(myGen: Long, rediscoverFirst: Boolean = false) {
        val first = store.saved()
        if (first == null) {
            if (sessionGen.get() == myGen) state.value = Conn.Unpaired(null)
            return
        }
        var cur: Saved = first
        if (sessionGen.get() == myGen) {
            serverName.value = cur.name
            state.value = Conn.Connecting
        }
        val id = store.deviceId()
        var fails = 0
        var lostSinceAt = 0L

        if (preferredUsbHost == null && Net.isUsbDataPlugged(ctx) && sessionGen.get() == myGen) {
            val usbHit = detectAvailableUsbHost(cur)
            if (usbHit != null) {
                preferredUsbHost = usbHit
            } else {
                scheduleUsbAutoSwitch(preferTetherOnly = false, fast = false)
            }
        }

        if (rediscoverFirst && preferredUsbHost == null && sessionGen.get() == myGen) {
            rediscover(cur, 1200)?.let { cur = it }
        }

        while (sessionGen.get() == myGen) {
            currentCoroutineContext().ensureActive()
            val usbOverride = preferredUsbHost
            val dialHost = usbOverride ?: cur.host
            val closed = CompletableDeferred<Unit>()
            val hello = JSONObject().put("t", "hello").put("id", id).put("token", cur.token).put("name", Build.MODEL)
            val useWifiBind = if (fails % 2 == 0) lastGoodWifiBind else !lastGoodWifiBind
            val o = open(dialHost, cur.port, cur.fp, hello, closed, useWifiBind)

            if (sessionGen.get() != myGen) {
                o.ws.cancel()
                return
            }

            when (val r = o.res) {
                is Open.Ok -> {
                    val sock = o.ws
                    ws = sock
                    lastWsRxAt = SystemClock.elapsedRealtime()
                    lastGoodWifiBind = useWifiBind
                    pcSounds.clear()
                    fails = 0
                    lostSinceAt = 0L
                    state.value = Conn.Online
                    acquireLock()
                    curHost = dialHost
                    curPort = cur.port
                    curFp = cur.fp
                    curDeviceId = id
                    curToken = cur.token
                    curUdpSid = r.udpSid
                    curUdpKey = r.udpKey
                    serverVer.value = r.ver
                    applyScreenCodecPreference(restartIfNeeded = false)
                    linkType.value = Net.detectLinkType(ctx, dialHost)
                    synchronized(jitterLock) {
                        jitterCount = 0; jitterIdx = 0; lastJitterPublishAt = 0L
                        wantUpSince = 0L; wantDownSince = 0L; prevPingRttMs = -1L
                    }
                    measuredJitterMs.value = 0
                    recomputeStreamMode(force = true)
                    if (r.ver.isBlank()) {
                        errors.tryEmit("AllDeck on Windows is outdated — install AllDeck v27.5 on PC")
                    } else if (isBlackScreenLegacyServer(r.ver)) {
                        errors.tryEmit("AllDeck on Windows is still v${r.ver} (safe JPEG mode) — update to v27.5 for crisp H.264")
                    }
                    val loopbackHost = Net.isLoopback(dialHost)
                    if (!loopbackHost) {
                        startUdp(dialHost, cur.port, r.udpSid, r.udpKey, preferWifiBind = useWifiBind)
                    } else {
                        stopUdp()
                    }
                    if (audioStream.value) {
                        AudioStreamService.sync(ctx)
                        val hostSnap = dialHost
                        val portSnap = cur.port
                        val fpSnap = cur.fp
                        val tokSnap = cur.token
                        streamExec.execute {
                            if (sessionGen.get() == myGen && audioStream.value) {
                                audioPlayer.start(hostSnap, portSnap, fpSnap, id, tokSnap, r.udpSid, r.udpKey, useWifiBind) { m ->
                                    if (sessionGen.get() == myGen && audioStream.value) {
                                        audioStreamMode.value = m
                                        recomputeStreamMode(force = false)
                                    }
                                }
                            }
                        }
                        send("audio.stream") { put("on", true); put("codec", "opus") }
                    }
                    if (phoneMicActive.value) {
                        AudioStreamService.sync(ctx)
                        val hostSnap = dialHost
                        val portSnap = cur.port
                        val sidSnap = r.udpSid
                        val keySnap = r.udpKey
                        send("mic.stream") {
                            put("on", true)
                            put("autoDefault", micAutoDefaultPref)
                            put("soundToMic", micSoundToMicPref)
                        }
                        streamExec.execute {
                            if (sessionGen.get() == myGen && phoneMicActive.value) {
                                startMicStreamerInternal(hostSnap, portSnap, sidSnap, keySnap, useWifiBind)
                            }
                        }
                    } else if (soundToMic.value) {
                        send("mic.sound_route") { put("toMic", true) }
                    }
                    if (extScreenActive.value || screenStream.value) {
                        val hostSnap = dialHost
                        val portSnap = cur.port
                        val fpSnap = cur.fp
                        val tokSnap = cur.token
                        val monSnap = if (extScreenActive.value) 1 else 0
                        streamExec.execute {
                            if (sessionGen.get() == myGen && (extScreenActive.value || screenStream.value)) {
                                screenClient.start(hostSnap, portSnap, fpSnap, id, tokSnap, preferWifiBind = useWifiBind, mon = monSnap)
                            }
                        }
                    }
                    try {
                        coroutineScope {
                            val prober = launch {
                                if (loopbackHost) return@launch
                                delay(220)
                                if (!udpReady && udpSid != 0) udpExec.execute { sendUdpRaw(0, 0, 0) }
                                delay(350)
                                // Jika rute bindWifi tidak dibalas udp.ok, otomatis pindah ke rute default (penting di HyperOS!)
                                if (!udpReady && udpSid != 0) retryUdpAlternateRoute()
                                delay(450)
                                if (!udpReady && udpSid != 0) udpExec.execute { sendUdpRaw(0, 0, 0) }
                            }
                            val pinger = launch {
                                var lastPingSentAt = 0L
                                var missedPings = 0
                                var stuckAudioTicks = 0
                                var audioRestarts = 0
                                var stuckScreenTicks = 0
                                while (sessionGen.get() == myGen) {
                                    delay(4000)
                                    // Cek jawaban ping sebelumnya (berbasis jumlah ping gagal, kebal terhadap timer coalescing HyperOS/Doze)
                                    if (lastPingSentAt > 0L) {
                                        if (lastWsRxAt >= lastPingSentAt) {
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
                                    lastPingSentAtMs = lastPingSentAt
                                    if (!sock.send("{\"t\":\"ping\"}")) {
                                        sock.cancel()
                                        closed.complete(Unit)
                                        break
                                    }
                                    // Bila mouse UDP belum aktif (mis. baru klik Firewall di PC), coba rute UDP alternatif berkala!
                                    if (!loopbackHost && !udpReady && udpSid != 0) {
                                        retryUdpAlternateRoute()
                                    }
                                    // Watchdog Speaker HP: pulihkan player audio dulu tanpa memutus koneksi kontrol yang masih sehat
                                    if (audioStream.value && audioStreamMode.value.isEmpty()) {
                                        stuckAudioTicks++
                                        audioPlayer.nudgeRegister()
                                        sock.send("{\"t\":\"audio.stream\",\"on\":true,\"codec\":\"opus\"}")
                                        if (stuckAudioTicks >= 2) {
                                            stuckAudioTicks = 0
                                            audioRestarts++
                                            if (audioRestarts >= 4) {
                                                // Sesi atau rute benar-benar macet (~32 dtk): sambung ulang sesi penuh agar udpSid/udpKey segar
                                                sock.cancel()
                                                closed.complete(Unit)
                                                break
                                            }
                                            val hSnap = dialHost; val pSnap = cur.port; val fSnap = cur.fp; val tSnap = cur.token
                                            streamExec.execute {
                                                if (sessionGen.get() == myGen && audioStream.value) {
                                                    audioPlayer.start(hSnap, pSnap, fSnap, id, tSnap, r.udpSid, r.udpKey, lastGoodWifiBind) { m ->
                                                        if (sessionGen.get() == myGen && audioStream.value) {
                                                            audioStreamMode.value = m
                                                            recomputeStreamMode(force = false)
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    } else {
                                        stuckAudioTicks = 0
                                        audioRestarts = 0
                                    }
                                    // Watchdog Layar PC: restart stream layar bila macet tanpa mengganggu tombol kontrol; eskalasi hanya jika gagal > 32 dtk
                                    if ((extScreenActive.value || screenStream.value) && !screenClient.connected.value) {
                                        stuckScreenTicks++
                                        val monSnap = if (extScreenActive.value) 1 else 0
                                        if (stuckScreenTicks == 2 || stuckScreenTicks == 5 || !screenClient.isRunning()) {
                                            val hSnap = dialHost; val pSnap = cur.port; val fSnap = cur.fp; val tSnap = cur.token
                                            streamExec.execute {
                                                if (sessionGen.get() == myGen && (extScreenActive.value || screenStream.value)) {
                                                    screenClient.start(hSnap, pSnap, fSnap, id, tSnap, preferWifiBind = lastGoodWifiBind, mon = monSnap)
                                                }
                                            }
                                        } else if (stuckScreenTicks >= 8) {
                                            stuckScreenTicks = 0
                                            sock.cancel()
                                            closed.complete(Unit)
                                            break
                                        }
                                    } else {
                                        stuckScreenTicks = 0
                                    }
                                }
                            }
                            closed.await()
                            prober.cancel()
                            pinger.cancel()
                        }
                    } finally {
                        sock.cancel()
                        if (sessionGen.get() == myGen) {
                            streamExec.execute {
                                if (sessionGen.get() == myGen) {
                                    audioPlayer.stop()
                                    micStreamer.stop()
                                    screenClient.stop(clearFrame = false)
                                }
                            }
                            audioStreamMode.value = ""
                            phoneMicMode.value = ""
                            macroProg.value = MacroProgress()
                            soundProg.value = SoundProgress()
                            gamepadStatus.value = GamepadStatus()
                            if (!Core.gamepadMode.value) gamepadKeepAlive.value = false
                            failAllPendingHandoffs("Connection lost")
                            stopUdp()
                            if (ws === sock) ws = null
                            releaseLock()
                        }
                    }
                    if (sessionGen.get() != myGen) return
                    state.value = Conn.Lost
                    delay(300)
                }

                is Open.Denied -> {
                    o.ws.cancel()
                    if (r.reason == "bad_token") {
                        serverVer.value = ""
                        audioStream.value = false
                        audioStreamMode.value = ""
                        phoneMicActive.value = false
                        phoneMicMuted.value = false
                        phoneMicMode.value = ""
                        soundToMic.value = false
                        screenStream.value = false
                        streamExec.execute {
                            screenClient.stop(clearFrame = true)
                            audioPlayer.stop()
                            micStreamer.stop()
                        }
                        AudioStreamService.stop(ctx)
                        store.clearSaved()
                        state.value = Conn.Unpaired("PC no longer recognizes this phone. Please pair again with PIN.")
                        return
                    }
                    fails++
                    delay(backoff(fails))
                }

                is Open.BadCert -> {
                    o.ws.cancel()
                    serverVer.value = ""
                    audioStream.value = false
                    audioStreamMode.value = ""
                    screenStream.value = false
                    streamExec.execute {
                        screenClient.stop(clearFrame = true)
                        audioPlayer.stop()
                    }
                    AudioStreamService.stop(ctx)
                    store.clearSaved()
                    state.value = Conn.Unpaired("PC identity changed (new certificate). Please pair again with PIN.")
                    return
                }

                is Open.Fail -> {
                    o.ws.cancel()
                    if (sessionGen.get() != myGen) return
                    // Bila jalur USB sementara gagal / kabel dicabut, langsung jatuh balik instan ke IP Wi-Fi tersimpan!
                    if (usbOverride != null) {
                        preferredUsbHost = null
                        if (curHost == dialHost) curHost = ""
                        if (linkType.value == "USB/ADB" || linkType.value == "USB LAN") linkType.value = "Wi-Fi"
                        if (dialHost != cur.host) {
                            continue
                        }
                    }
                    fails++
                    if (lostSinceAt == 0L) lostSinceAt = SystemClock.elapsedRealtime()
                    state.value = if (fails < 3) Conn.Connecting else Conn.Lost
                    // Bila PC mati lama (> 90 dtk), matikan Speaker HP otomatis agar tidak terus "Menghubungkan…" & boros baterai.
                    if (audioStream.value && SystemClock.elapsedRealtime() - lostSinceAt > 90_000L) {
                        audioStream.value = false
                        audioStreamMode.value = ""
                        streamExec.execute { audioPlayer.stop() }
                        AudioStreamService.stop(ctx)
                    }
                    // Reset total mesin HTTP tiap 5x gagal agar Dispatcher/Pool tidak pernah penuh/macet walau PC mati berjam-jam.
                    if (fails % 5 == 0) resetHttpEngine()
                    // IP PC mungkin berubah (DHCP) atau kabel USB baru siap: cek USB dulu bila tercolok, lalu scan jaringan!
                    if (fails == 1 || fails % 2 == 1) {
                        val usbNow = if (Net.isUsbDataPlugged(ctx)) detectAvailableUsbHost(cur) else null
                        if (usbNow != null) {
                            preferredUsbHost = usbNow
                            continue
                        }
                        rediscover(cur)?.let { cur = it }
                    }
                    delay(backoff(fails))
                }
            }
        }
    }

    private suspend fun rediscover(s: Saved, timeoutMs: Long = 1500): Saved? {
        val f = Discovery.scan(ctx, timeoutMs, s.serverId).firstOrNull { it.id == s.serverId } ?: return null
        // Jangan timpa IP Wi-Fi tersimpan dengan IP USB Tethering sementara agar saat kabel dicabut langsung balik Wi-Fi!
        if (Net.isUsbSubnet(f.host) && !Net.isLoopback(s.host) && !Net.isUsbSubnet(s.host)) {
            preferredUsbHost = f.host
            return null
        }
        if (f.host == s.host && f.port == s.port) return null
        val n = s.copy(host = f.host, port = f.port)
        store.save(n)
        return n
    }

    // ------------------------------------------------------------------ socket
    private fun clientFor(host: String, trust: PinTrust, useWifiBind: Boolean): OkHttpClient {
        val sc = SSLContext.getInstance("TLS")
        sc.init(null, arrayOf<TrustManager>(trust), null)
        val rawFactory = Net.networkForHost(ctx, host, useWifiBind)?.socketFactory ?: SocketFactory.getDefault()
        val b = base.newBuilder()
            .socketFactory(NoDelaySocketFactory(rawFactory))
            .sslSocketFactory(sc.socketFactory, trust)
            .hostnameVerifier { _, _ -> true }       // identitas dijamin lewat pin sidik jari, bukan hostname
        return b.build()
    }

    private suspend fun open(
        host: String,
        port: Int,
        fp: String?,
        first: JSONObject,
        closed: CompletableDeferred<Unit>,
        useWifiBind: Boolean = true,
    ): Opened {
        val trust = PinTrust(fp)
        val http = clientFor(host, trust, useWifiBind)
        val authed = CompletableDeferred<Open>()
        val req = Request.Builder().url("https://$host:$port/").build()
        val sock = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                lastWsRxAt = SystemClock.elapsedRealtime()
                webSocket.send(first.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                lastWsRxAt = SystemClock.elapsedRealtime()
                onMsg(text, authed)
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                lastWsRxAt = SystemClock.elapsedRealtime()
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(1000, null)
                end()
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                end()
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                authed.complete(if (trust.mismatch) Open.BadCert else Open.Fail(t.message ?: ""))
                closed.complete(Unit)
            }

            private fun end() {
                authed.complete(Open.Fail("closed"))
                closed.complete(Unit)
            }
        })
        pendingWs = sock
        val res = try {
            withTimeoutOrNull(5000) { authed.await() } ?: Open.Fail("timeout")
        } catch (ce: CancellationException) {
            sock.cancel()
            throw ce
        } finally {
            if (pendingWs === sock) pendingWs = null
        }
        return Opened(res, sock, trust)
    }

    private fun onMsg(text: String, authed: CompletableDeferred<Open>) {
        val o = try { JSONObject(text) } catch (e: Exception) { return }
        when (o.optString("t")) {
            "auth" -> {
                val ok = o.optBoolean("ok")
                val reason = o.optString("reason")
                authed.complete(
                    if (ok) Open.Ok(
                        o.optString("token", ""), o.optString("serverId"), o.optString("name"),
                        o.optInt("udpSid", 0), o.optString("udpKey", ""), o.optString("ver", ""),
                    )
                    else Open.Denied(reason, o.optInt("retry"))
                )
                if (!ok && reason == "bad_token" && state.value is Conn.Online) {
                    handleUnpaired("PC no longer recognizes this phone. Please pair again with PIN.")
                }
            }
            "unpaired" -> handleUnpaired("Device was removed from PC. Please pair again with PIN.")
            "udp.ok" -> {
                udpReady = true
                udpMouseReady.value = true
            }
            "pong" -> {
                val sent = lastPingSentAtMs
                if (sent > 0L) {
                    val rtt = (SystemClock.elapsedRealtime() - sent).coerceIn(0L, 400L)
                    val prev = prevPingRttMs
                    prevPingRttMs = rtt
                    if (prev >= 0L && !audioStream.value && !screenStream.value) {
                        recordJitterSample(abs(rtt - prev).toInt())
                    }
                }
            }
            "audio.stream" -> {
                if (audioStream.value && o.optBoolean("on")) {
                    val m = o.optString("mode")
                    if (m.isNotBlank() && audioStreamMode.value != "udp") audioStreamMode.value = m
                }
            }
            "media" -> {
                val artId = o.optString("artId")
                val artB64 = when {
                    o.has("art") -> o.optString("art")
                    artId.isNotEmpty() && artId == media.value.artId -> media.value.artB64
                    else -> ""
                }
                val sessions = list(o.optJSONArray("sessions")) {
                    MediaSessionItem(
                        id = it.optString("id"),
                        app = it.optString("app"),
                        title = it.optString("title"),
                        playing = it.optBoolean("playing"),
                    )
                }
                media.value = MediaInfo(
                    active = o.optBoolean("active"),
                    title = o.optString("title"),
                    artist = o.optString("artist"),
                    app = o.optString("app"),
                    playing = o.optBoolean("playing"),
                    pos = o.optDouble("pos", 0.0),
                    dur = o.optDouble("dur", 0.0),
                    canSeek = o.optBoolean("canSeek"),
                    at = SystemClock.elapsedRealtime(),
                    sessionId = o.optString("sessionId"),
                    artId = artId,
                    artB64 = artB64,
                    sessions = sessions,
                )
            }
            "audio" -> audio.value = AudioInfo(o.optInt("vol"), o.optBoolean("muted"), o.optString("mic", "none"))
            "audio.outputs" -> audioOutputs.value = list(o.optJSONArray("items")) {
                AudioOutputItem(
                    id = it.optString("id"),
                    name = it.optString("name"),
                    active = it.optBoolean("active"),
                )
            }
            "windows.list" -> openWindows.value = list(o.optJSONArray("items")) {
                OpenWindowItem(
                    proc = it.optString("proc"),
                    title = it.optString("title"),
                )
            }
            "live.windows" -> liveWindows.value = list(o.optJSONArray("items")) {
                val proc = it.optString("proc")
                val iconKey = it.optString("iconKey").ifBlank { proc }
                val rawIcon = it.optString("icon")
                val resolvedIcon = if (rawIcon.isNotBlank()) {
                    if (liveIconCache.size > 160) liveIconCache.clear()
                    liveIconCache[iconKey] = rawIcon
                    rawIcon
                } else {
                    liveIconCache[iconKey].orEmpty()
                }
                LiveWindowItem(
                    hwnd = it.optLong("hwnd", 0L),
                    proc = proc,
                    title = it.optString("title"),
                    iconKey = iconKey,
                    icon = resolvedIcon,
                    minimized = it.optBoolean("min"),
                    active = it.optBoolean("active"),
                )
            }
            "peek.list" -> peekWindows.value = list(o.optJSONArray("items")) {
                PeekWindowItem(
                    hwnd = it.optLong("hwnd", 0L),
                    proc = it.optString("proc"),
                    title = it.optString("title"),
                    width = it.optInt("w", 0),
                    height = it.optInt("h", 0),
                    minimized = it.optBoolean("min"),
                    active = it.optBoolean("active"),
                )
            }
            "screen.target" -> {
                val next = ScreenTargetState(
                    kind = o.optString("kind", "full"),
                    hwnd = o.optLong("hwnd", 0L),
                    title = o.optString("title"),
                    proc = o.optString("proc"),
                    x = o.optDouble("x", 0.0).toFloat(),
                    y = o.optDouble("y", 0.0).toFloat(),
                    w = o.optDouble("w", 1.0).toFloat(),
                    h = o.optDouble("h", 1.0).toFloat(),
                    minimized = o.optBoolean("minimized"),
                )
                screenTarget.value = next
                val note = o.optString("note")
                if (note.isNotBlank()) Core.toasts.tryEmit("$note — returned to Full Screen")
            }
            "mouse.pos" -> cursorPos.tryEmit(o.optInt("x", 500) to o.optInt("y", 500))
            "sys" -> sys.value = SysInfo(
                wifi = o.optString("wifi", "none"),
                bt = o.optString("bt", "none"),
                brightness = o.optInt("brightness", -1),
                timerAction = o.optString("timerAction"),
                timerSec = o.optInt("timerSec", 0),
                timerAt = SystemClock.elapsedRealtime(),
                loaded = true,
            )
            "active" -> activeApp.value = ActiveAppInfo(o.optString("proc"), o.optString("title"))
            "apps" -> pcApps.value = list(o.optJSONArray("items")) {
                AppItem(it.optString("id"), it.optString("name"), it.optString("icon"))
            }
            "mixer" -> {
                mixer.value = list(o.optJSONArray("items")) {
                    MixerItem(
                        pid = it.optInt("pid"),
                        name = it.optString("name"),
                        vol = it.optInt("vol"),
                        muted = it.optBoolean("muted"),
                        dev = it.optString("dev"),
                        devId = it.optString("devId"),
                    )
                }
            }
            "macro.state" -> macroProg.value = MacroProgress(
                running = o.optBoolean("running"),
                id = o.optString("id"),
                name = o.optString("name"),
                step = o.optInt("step", 0),
                totalSteps = o.optInt("totalSteps", 0),
                loop = o.optInt("loop", 1),
                totalLoops = o.optInt("totalLoops", 1),
                label = o.optString("label"),
            )
            "sounds" -> {
                o.optJSONArray("ids")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val sid = arr.optString(i)
                        if (sid.isNotBlank()) pcSounds.add(sid)
                    }
                }
            }
            "sound.saved" -> {
                val sid = o.optString("id")
                if (sid.isNotBlank()) {
                    pcSounds.add(sid)
                    pendingSoundSaves.remove(sid)?.complete(true)
                }
            }
            "sound.err" -> {
                val sid = o.optString("id")
                if (sid.isNotBlank()) {
                    pcSounds.remove(sid)
                    pendingSoundSaves.remove(sid)?.complete(false)
                }
            }
            "sound.state" -> {
                val playing = o.optBoolean("playing")
                soundProg.value = if (playing) {
                    SoundProgress(
                        playing = true,
                        id = o.optString("id"),
                        name = o.optString("name"),
                        durMs = o.optInt("durMs", 0).coerceAtLeast(0),
                        startedAt = SystemClock.elapsedRealtime(),
                    )
                } else {
                    SoundProgress()
                }
            }
            "drivers.status" -> drivers.value = DriversStatus(
                vigem = o.optBoolean("vigem"),
                vdd = o.optBoolean("vdd"),
                vbcable = o.optBoolean("vbcable"),
                vcam = o.optBoolean("vcam"),
                extActive = o.optBoolean("extActive"),
                monitors = o.optInt("monitors", 1),
                gamepadActive = o.optBoolean("gamepadActive"),
                gamepadMode = o.optString("gamepadMode"),
                micActive = o.optBoolean("micActive"),
                soundToMic = o.optBoolean("soundToMic"),
                webcamActive = o.optBoolean("webcamActive"),
                loaded = true,
            )
            "webcam.state" -> {
                val active = o.optBoolean("active")
                val avail = o.optBoolean("available")
                val codec = o.optString("codec")
                val w = o.optInt("w", 0)
                val h = o.optInt("h", 0)
                val fps = o.optInt("fps", 0)
                val err = o.optString("err")
                webcamStatus.value = WebcamStatus(active, avail, codec, w, h, fps, err)
                drivers.value = drivers.value.copy(vcam = avail, webcamActive = active)
                if (!active && webcamActive.value && err.isNotBlank()) {
                    webcamActive.value = false
                    streamExec.execute { webcamStreamer.stop() }
                }
                if (err.isNotBlank()) errors.tryEmit(err)
            }
            "mic.state" -> {
                val active = o.optBoolean("active")
                val mode = o.optString("mode")
                val vb = o.optBoolean("vbcable")
                val s2m = o.optBoolean("soundToMic")
                val ad = o.optBoolean("autoDefault", true)
                val err = o.optString("err")
                phoneMicStatus.value = PhoneMicStatus(active, mode, vb, s2m, ad, err)
                soundToMic.value = s2m
                drivers.value = drivers.value.copy(vbcable = vb, micActive = active, soundToMic = s2m)
                if (active && mode.isNotBlank()) phoneMicMode.value = mode
                if (!active && phoneMicActive.value && err.isNotBlank()) {
                    phoneMicActive.value = false
                    phoneMicMode.value = ""
                    streamExec.execute { micStreamer.stop() }
                    AudioStreamService.sync(ctx)
                }
                if (err.isNotBlank()) errors.tryEmit(err)
            }
            "gamepad.ok" -> {
                val warn = o.optString("warn")
                val active = o.optBoolean("active")
                val mode = o.optString("mode")
                val slot = o.optInt("slot", -1)
                gamepadStatus.value = GamepadStatus(
                    active = active,
                    mode = mode,
                    slot = slot,
                    warn = warn,
                )
                if (!active) gamepadKeepAlive.value = false
                if (warn.isNotBlank()) errors.tryEmit(warn)
            }
            "gamepad.rumble" -> {
                gamepadRumble.tryEmit(o.optInt("lo", 0).coerceIn(0, 255) to o.optInt("hi", 0).coerceIn(0, 255))
            }
            "ext.state" -> {
                val info = ExtDisplayInfo(
                    active = o.optBoolean("active"),
                    width = o.optInt("w", 0),
                    height = o.optInt("h", 0),
                    side = o.optString("side", "right"),
                    portrait = o.optBoolean("portrait"),
                    byUs = o.optBoolean("byUs"),
                    vdd = o.optBoolean("vdd"),
                    monitors = o.optInt("monitors", 1),
                    err = o.optString("err"),
                )
                extDisplay.value = info
                if (info.active && extScreenActive.value) {
                    ensureMonitorStream(1)
                }
            }
            "handoff.snap.res" -> {
                val reqId = o.optString("reqId")
                val res = SnapResponse(
                    ok = o.optBoolean("ok"),
                    action = o.optString("action"),
                    text = o.optString("text"),
                    path = o.optString("path"),
                    err = o.optString("err"),
                )
                pendingSnaps.remove(reqId)?.complete(res)
            }
            "handoff.send.res" -> {
                val reqId = o.optString("reqId")
                val res = HandoffSendResponse(
                    ok = o.optBoolean("ok"),
                    msg = o.optString("msg"),
                    err = o.optString("err"),
                )
                pendingHandoffSends.remove(reqId)?.complete(res)
            }
            "handoff.file.ack" -> {
                val id = o.optString("id")
                val seq = o.optInt("seq", -1)
                pendingFileAcks.remove(id)?.complete(seq)
            }
            "handoff.file.res" -> {
                val id = o.optString("id")
                val res = HandoffFileResponse(
                    ok = o.optBoolean("ok"),
                    path = o.optString("path"),
                    text = o.optString("text"),
                    msg = o.optString("msg"),
                    err = o.optString("err"),
                )
                pendingFileAcks.remove(id)?.complete(-1)
                pendingFileResults.remove(id)?.complete(res)
            }
            "handoff.push" -> {
                handoffIncoming.tryEmit(
                    HandoffIncoming(
                        kind = o.optString("kind", "empty"),
                        url = o.optString("url"),
                        title = o.optString("title"),
                        text = o.optString("text"),
                        imageB64 = o.optString("data"),
                        tsSec = o.optInt("tsSec", 0),
                        source = o.optString("source"),
                    ),
                )
            }
            "err" -> errors.tryEmit(o.optString("msg"))
        }
    }

    private fun <T> list(a: JSONArray?, f: (JSONObject) -> T): List<T> =
        if (a == null) emptyList() else (0 until a.length()).map { f(a.getJSONObject(it)) }

    // ------------------------------------------------------------------ pairing (sekali saja — PIN manual atau QR dengan certificate pinning)
    suspend fun pair(
        host: String,
        port: Int,
        pin: String,
        expectedFp: String? = null,
        fallbackHosts: List<String> = emptyList(),
    ): PairResult {
        val candidates = (listOf(host) + fallbackHosts).map { it.trim() }.filter { it.isNotEmpty() }.distinct()
        if (candidates.isEmpty()) return PairResult.Err("PC IP address is empty.")

        val msg = JSONObject().put("t", "pair").put("pin", pin).put("id", store.deviceId()).put("name", Build.MODEL)
        var lastBadCert = false
        for (h in candidates) {
            var o = open(h, port, expectedFp, msg, CompletableDeferred(), useWifiBind = true)
            if (o.res is Open.Fail && Net.networkForHost(ctx, h, true) != null) {
                o.ws.cancel()
                o = open(h, port, expectedFp, msg, CompletableDeferred(), useWifiBind = false)
            }
            o.ws.cancel()
            when (val r = o.res) {
                is Open.Ok -> {
                    if (r.token.isEmpty()) return PairResult.Err("Invalid PC response")
                    store.save(Saved(r.serverId, r.name, h, port, r.token, o.trust.seen ?: expectedFp.orEmpty()))
                    start()
                    return PairResult.Ok
                }
                is Open.Denied -> return PairResult.Err(
                    when (r.reason) {
                        "bad_pin" -> "Incorrect PIN or expired QR code. Check the latest PIN/QR on PC."
                        "locked" -> "Too many attempts. Try again in ${r.retry} seconds (PIN/QR on PC has changed)."
                        else -> "Pairing rejected by PC."
                    }
                )
                is Open.BadCert -> lastBadCert = true
                is Open.Fail -> { /* lanjut coba kandidat IP PC berikutnya */ }
            }
        }
        return if (lastBadCert) {
            PairResult.Err("PC certificate fingerprint does not match QR code. Show QR again on PC.")
        } else {
            PairResult.Err(
                "Cannot connect to ${candidates.first()}. Make sure phone & PC are on the same Wi-Fi/USB, AllDeck is running on Windows, and firewall is allowed."
            )
        }
    }

    // ------------------------------------------------------------------ Wi-Fi lock (latensi rendah)
    @Suppress("DEPRECATION")
    private fun acquireLock() {
        runCatching {
            if (wifiLock?.isHeld == true) return
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val mode = if (Build.VERSION.SDK_INT >= 29) WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            else WifiManager.WIFI_MODE_FULL_HIGH_PERF
            wifiLock = wm.createWifiLock(mode, "pcremote").apply {
                setReferenceCounted(false)
                acquire()
            }
        }
    }

    private fun releaseLock() {
        runCatching { if (wifiLock?.isHeld == true) wifiLock?.release() }
        wifiLock = null
    }

    // ------------------------------------------------------------------ perintah
    fun send(t: String, build: JSONObject.() -> Unit = {}) {
        val w = ws
        if (w == null) {
            if (state.value is Conn.Online) reconnectNow(rediscoverFirst = false)
            return
        }
        val ok = w.send(JSONObject().put("t", t).apply(build).toString())
        if (!ok && state.value is Conn.Online) {
            reconnectNow(rediscoverFirst = false)
        }
    }

    fun supportsSubPixel(): Boolean = curUdpSid != 0

    /** Cek apakah server Windows >= v22.5 sehingga mendukung jalur linear 1:1 bebas akselerasi Windows (kind=3). */
    fun supportsLinearMouse(): Boolean {
        val v = serverVer.value.trim()
        if (v.isEmpty()) return false
        val parts = v.split('.')
        val maj = parts.getOrNull(0)?.toIntOrNull() ?: return false
        val min = parts.getOrNull(1)?.toIntOrNull() ?: 0
        return maj > 22 || (maj == 22 && min >= 5)
    }

    /** Kirim delta kursor (presisi 0.25 px) via UDP fast-path bila siap, fallback WebSocket off-UI-thread. */
    fun mouseMove(dx4: Int, dy4: Int) {
        if (dx4 == 0 && dy4 == 0) return
        if (udpReady) {
            udpExec.execute { sendUdpRaw(1, dx4, dy4) }
        } else {
            udpExec.execute {
                send("mouse.move") {
                    put("dx4", dx4)
                    put("dy4", dy4)
                    put("dx", dx4 / 4)
                    put("dy", dy4 / 4)
                }
            }
        }
    }

    /**
     * Kirim delta kursor 1:1 piksel linear (bebas Enhance Pointer Precision & nol lag smoother di Windows >= v22.5),
     * otomatis fallback ke mouseMove biasa untuk server Windows versi lama.
     */
    fun mouseMoveLinear(dx4: Int, dy4: Int) {
        if (dx4 == 0 && dy4 == 0) return
        if (!supportsLinearMouse()) {
            mouseMove(dx4, dy4)
            return
        }
        if (udpReady) {
            udpExec.execute { sendUdpRaw(3, dx4, dy4) }
        } else {
            udpExec.execute {
                send("mouse.move") {
                    put("dx4", dx4)
                    put("dy4", dy4)
                    put("dx", dx4 / 4)
                    put("dy", dy4 / 4)
                    put("lin", true)
                }
            }
        }
    }

    /** Kirim delta scroll via UDP fast-path bila siap, fallback WebSocket off-UI-thread. */
    fun mouseScroll(dx: Int, dy: Int) {
        if (dx == 0 && dy == 0) return
        if (udpReady) {
            udpExec.execute { sendUdpRaw(2, dx, dy) }
        } else {
            udpExec.execute {
                send("mouse.scroll") { put("dx", dx); put("dy", dy) }
            }
        }
    }

    /** Kirim koordinat absolut [0..1] pada monitor PC (0 = utama, 1 = layar eksternal). */
    fun mouseAbs(nx: Float, ny: Float, action: String = "move", monitor: Int = 0) {
        send("mouse.abs") {
            put("x", nx.coerceIn(0f, 1f).toDouble())
            put("y", ny.coerceIn(0f, 1f).toDouble())
            put("a", action)
            if (monitor > 0) put("mon", monitor)
        }
    }

    // ---- Mode Gamepad & Mode Layar Eksternal (v24.0+) ----
    fun requestDriversStatus() = send("drivers.status")

    fun openGamepad(preferXbox: Boolean = true, kbRmb: Boolean = false) {
        send("gamepad.open") {
            put("xbox", preferXbox)
            put("kbRmb", kbRmb)
        }
    }

    fun configGamepad(kbRmb: Boolean) {
        send("gamepad.config") { put("kbRmb", kbRmb) }
    }

    fun closeGamepad() {
        gamepadKeepAlive.value = false
        gamepadStatus.value = GamepadStatus()
        send("gamepad.close")
    }

    fun sendGamepadState(buttons: Int, lx: Int, ly: Int, rx: Int, ry: Int, lt: Int, rt: Int) {
        if (udpReady) {
            udpExec.execute { sendGamepadUdpRaw(buttons, lx, ly, rx, ry, lt, rt) }
        } else {
            udpExec.execute {
                send("gamepad.state") {
                    put("b", buttons and 0xFFFF)
                    put("lx", lx.coerceIn(-32768, 32767))
                    put("ly", ly.coerceIn(-32768, 32767))
                    put("rx", rx.coerceIn(-32768, 32767))
                    put("ry", ry.coerceIn(-32768, 32767))
                    put("lt", lt.coerceIn(0, 255))
                    put("rt", rt.coerceIn(0, 255))
                }
            }
        }
    }

    private fun ensureMonitorStream(mon: Int) {
        val host = curHost
        val port = curPort
        val fp = curFp
        val devId = curDeviceId
        val token = curToken
        val wifiBind = lastGoodWifiBind
        if (state.value is Conn.Online && ws != null && host.isNotBlank() && devId.isNotBlank() && token.isNotBlank()) {
            streamExec.execute {
                val want = if (mon >= 1) extScreenActive.value else (!extScreenActive.value && screenStream.value)
                if (want && (!screenClient.isRunning() || screenClient.currentMonitor() != mon)) {
                    screenClient.start(host, port, fp, devId, token, preferWifiBind = wifiBind, mon = mon)
                }
            }
        }
    }

    fun startExtDisplay(w: Int, h: Int, side: String, portrait: Boolean) {
        extScreenActive.value = true
        extDisplay.value = extDisplay.value.copy(err = "", side = side, portrait = portrait)
        screenClient.frame.value = null
        screenClient.hasVideoFrame.value = false
        send("ext.start") {
            put("w", w)
            put("h", h)
            put("side", side)
            put("portrait", portrait)
        }
        if (extDisplay.value.active) ensureMonitorStream(1)
    }

    fun configExtDisplay(w: Int, h: Int, side: String, portrait: Boolean) {
        extDisplay.value = extDisplay.value.copy(side = side, portrait = portrait)
        send("ext.config") {
            put("w", w)
            put("h", h)
            put("side", side)
            put("portrait", portrait)
        }
    }

    fun stopExtDisplay() {
        val wasActive = extScreenActive.value || extDisplay.value.active
        extScreenActive.value = false
        extDisplay.value = extDisplay.value.copy(active = false, err = "")
        if (wasActive) send("ext.stop")
        if (screenStream.value) {
            ensureMonitorStream(0)
        } else {
            screenTarget.value = ScreenTargetState()
            Core.screenCropEditing.value = false
            Core.screenCropReturnToSplit.value = false
            Core.screenCropPrevTarget.value = null
            screenClient.frame.value = null
            screenClient.hasVideoFrame.value = false
            screenClient.isH264.value = false
            screenClient.connected.value = false
            streamExec.execute {
                if (!screenStream.value && !extScreenActive.value) screenClient.stop(clearFrame = true)
            }
        }
    }

    /** Pindahkan kursor langsung ke titik tengah monitor utama Windows (kompatibel penuh via mouse.abs). */
    fun mouseCenter() = mouseAbs(0.5f, 0.5f, "move")

    fun combo(key: String, vararg mods: String) = send("key.combo") {
        put("key", key)
        put("mods", JSONArray(mods.toList()))
    }

    fun typeText(del: Int, ins: String) = send("key.text") { put("del", del); put("ins", ins) }
    fun mediaCmd(a: String) = send("media.cmd") { put("a", a) }
    fun selectMediaSession(id: String) = send("media.session") { put("id", id) }
    fun requestAudioOutputs() = send("audio.outputs")
    fun setAudioOutput(id: String) {
        audioOutputs.value = audioOutputs.value.map { it.copy(active = it.id == id) }
        send("audio.output.set") { put("id", id) }
    }
    fun requestOpenWindows() = send("windows.list")
    fun requestPeekWindows() = send("peek.list")
    fun setScreenTargetFull() {
        screenTarget.value = ScreenTargetState()
        send("screen.target") { put("kind", "full") }
    }
    fun setScreenTargetWindow(hwnd: Long) {
        send("screen.target") {
            put("kind", "window")
            put("hwnd", hwnd)
        }
    }
    fun setScreenTargetCrop(x: Float, y: Float, w: Float, h: Float) {
        val nw = w.coerceIn(0.08f, 1f)
        val nh = h.coerceIn(0.08f, 1f)
        val nx = x.coerceIn(0f, 1f - nw)
        val ny = y.coerceIn(0f, 1f - nh)
        send("screen.target") {
            put("kind", "crop")
            put("x", nx.toDouble())
            put("y", ny.toDouble())
            put("w", nw.toDouble())
            put("h", nh.toDouble())
        }
    }
    fun restorePeekWindow(hwnd: Long) = send("window.restore") { put("hwnd", hwnd) }
    fun requestCursorPos() = send("mouse.pos")

    fun seek(sec: Double) {
        media.value = media.value.copy(pos = sec, at = SystemClock.elapsedRealtime())
        send("media.seek") { put("pos", sec) }
    }

    fun setVol(v: Int) {
        val x = v.coerceIn(0, 100)
        audio.value = audio.value.copy(vol = x, muted = if (x > 0) false else audio.value.muted)
        send("vol.set") { put("v", x) }
    }

    fun stepVol(d: Int) {
        val next = (audio.value.vol + d).coerceIn(0, 100)
        audio.value = audio.value.copy(vol = next, muted = if (next > 0) false else audio.value.muted)
        send("vol.step") { put("d", d) }
    }

    fun toggleMute() {
        audio.value = audio.value.copy(muted = !audio.value.muted)
        send("vol.mute")
    }

    fun requestApps(force: Boolean = false) = send("apps.list") { put("force", force) }
    fun launch(id: String) = send("app.launch") { put("id", id) }
    fun power(a: String) = send("pc.power") { put("a", a) }
    fun setPowerTimer(action: String, min: Int) = send("pc.timer") { put("a", action); put("min", min) }
    fun requestSys() = send("sys.get")
    fun toggleWifi() = send("pc.wifi")
    fun toggleBluetooth() = send("pc.bt")

    fun setPhoneSpeaker(on: Boolean) {
        val myToggle = audioToggleGen.incrementAndGet()
        audioStream.value = on
        if (on) {
            audioStreamMode.value = ""
            AudioStreamService.sync(ctx)
            val host = curHost
            val port = curPort
            val fp = curFp
            val devId = curDeviceId
            val token = curToken
            val sid = curUdpSid
            val key = curUdpKey
            val wifiBind = lastGoodWifiBind
            val online = state.value is Conn.Online && ws != null
            if (online && host.isNotBlank() && sid != 0 && key.isNotBlank()) {
                send("audio.stream") { put("on", true); put("codec", "opus") }
                verifyControlAlive()
                streamExec.execute {
                    if (audioToggleGen.get() != myToggle || !audioStream.value) return@execute
                    audioPlayer.start(host, port, fp, devId, token, sid, key, wifiBind) { m ->
                        if (audioToggleGen.get() == myToggle && audioStream.value) {
                            audioStreamMode.value = m
                            recomputeStreamMode(force = false)
                        }
                    }
                }
            } else if (state.value !is Conn.Unpaired) {
                // Socket kontrol sedang tidak sehat: sambung ulang penuh otomatis lalu hidupkan Speaker HP
                reconnectNow(rediscoverFirst = true)
            }
        } else {
            audioStreamMode.value = ""
            send("audio.stream") { put("on", false) }
            AudioStreamService.sync(ctx)
            streamExec.execute {
                if (audioToggleGen.get() == myToggle && !audioStream.value) {
                    audioPlayer.stop()
                }
            }
        }
    }

    fun togglePhoneSpeaker() = setPhoneSpeaker(!audioStream.value)

    private fun startMicStreamerInternal(host: String, port: Int, sid: Int, key: String, wifiBind: Boolean) {
        val ok = micStreamer.start(
            host = host,
            port = port,
            udpSid = sid,
            udpKeyB64 = key,
            preferWifiBind = wifiBind,
            onWsFallback = { seq, dataB64, muted ->
                if (phoneMicActive.value && ws != null) {
                    send("mic.opus") {
                        put("seq", seq)
                        put("muted", muted)
                        if (!muted && dataB64.isNotEmpty()) put("data", dataB64)
                    }
                }
            },
            onMode = { m ->
                if (phoneMicActive.value) phoneMicMode.value = m
            },
            onError = { msg ->
                errors.tryEmit(msg)
                setPhoneMic(false)
            },
        )
        if (!ok) {
            phoneMicActive.value = false
            phoneMicMode.value = ""
            AudioStreamService.sync(ctx)
        }
    }

    fun setPhoneMic(on: Boolean, initialMuted: Boolean = false) {
        val myToggle = micToggleGen.incrementAndGet()
        phoneMicActive.value = on
        if (on) {
            phoneMicMuted.value = initialMuted
            micStreamer.muted = initialMuted
            phoneMicMode.value = ""
            soundToMic.value = micSoundToMicPref
            AudioStreamService.sync(ctx)
            val host = curHost
            val port = curPort
            val sid = curUdpSid
            val key = curUdpKey
            val wifiBind = lastGoodWifiBind
            val online = state.value is Conn.Online && ws != null
            if (online && host.isNotBlank()) {
                send("mic.stream") {
                    put("on", true)
                    put("autoDefault", micAutoDefaultPref)
                    put("soundToMic", micSoundToMicPref)
                }
                verifyControlAlive()
                streamExec.execute {
                    if (micToggleGen.get() != myToggle || !phoneMicActive.value) return@execute
                    startMicStreamerInternal(host, port, sid, key, wifiBind)
                }
            } else if (state.value !is Conn.Unpaired) {
                reconnectNow(rediscoverFirst = true)
            }
        } else {
            phoneMicMuted.value = false
            micStreamer.muted = false
            phoneMicMode.value = ""
            send("mic.stream") { put("on", false) }
            AudioStreamService.sync(ctx)
            streamExec.execute {
                if (micToggleGen.get() == myToggle && !phoneMicActive.value) {
                    micStreamer.stop()
                }
            }
        }
    }

    fun setPhoneMicMuted(muted: Boolean) {
        phoneMicMuted.value = muted
        micStreamer.muted = muted
    }

    fun updateMicConfig(autoDefault: Boolean, soundToMicVal: Boolean) {
        micAutoDefaultPref = autoDefault
        micSoundToMicPref = soundToMicVal
        if (phoneMicActive.value) {
            soundToMic.value = soundToMicVal
            send("mic.config") {
                put("autoDefault", autoDefault)
                put("soundToMic", soundToMicVal)
            }
        }
    }

    fun setSoundToMic(toMic: Boolean) {
        soundToMic.value = toMic
        send("mic.sound_route") { put("toMic", toMic) }
    }

    fun setWebcamStream(on: Boolean, width: Int = 1920, height: Int = 1080) {
        webcamActive.value = on
        if (on) {
            val host = curHost
            val port = curPort
            val fp = curFp
            val devId = curDeviceId
            val token = curToken
            val wifiBind = lastGoodWifiBind
            val online = state.value is Conn.Online && ws != null
            if (online && host.isNotBlank() && devId.isNotBlank() && token.isNotBlank()) {
                verifyControlAlive()
                streamExec.execute {
                    if (!webcamActive.value) return@execute
                    webcamStreamer.start(host, port, fp, devId, token, width, height, wifiBind) { err ->
                        errors.tryEmit(err)
                        webcamActive.value = false
                    }
                }
            } else {
                webcamActive.value = false
                errors.tryEmit("Not connected to PC")
            }
        } else {
            streamExec.execute { webcamStreamer.stop() }
        }
    }

    fun submitWebcamFrame(image: androidx.camera.core.ImageProxy, mirror: Boolean) {
        webcamStreamer.submitImageProxy(image, mirror)
    }

    fun requestWebcamKeyFrame() = webcamStreamer.requestKeyFrame()

    fun setScreenStream(on: Boolean) {
        screenStream.value = on
        if (on) {
            val host = curHost
            val port = curPort
            val fp = curFp
            val devId = curDeviceId
            val token = curToken
            val wifiBind = lastGoodWifiBind
            if (state.value is Conn.Online && ws != null && host.isNotBlank() && devId.isNotBlank() && token.isNotBlank()) {
                verifyControlAlive()
                streamExec.execute {
                    if (screenStream.value) {
                        screenClient.start(host, port, fp, devId, token, preferWifiBind = wifiBind)
                    }
                }
            } else if (state.value !is Conn.Unpaired) {
                reconnectNow(rediscoverFirst = true)
            }
        } else {
            screenTarget.value = ScreenTargetState()
            Core.screenCropEditing.value = false
            Core.screenCropReturnToSplit.value = false
            Core.screenCropPrevTarget.value = null
            screenClient.frame.value = null
            screenClient.hasVideoFrame.value = false
            screenClient.isH264.value = false
            screenClient.connected.value = false
            streamExec.execute {
                if (!screenStream.value && !extScreenActive.value) screenClient.stop(clearFrame = true)
            }
        }
    }

    fun toggleScreenStream() = setScreenStream(!screenStream.value)

    /** Hemat baterai/Wi-Fi: hentikan sementara stream layar saat aplikasi tidak terlihat, lalu lanjutkan otomatis saat dibuka. */
    fun pauseScreenForBackground() {
        streamExec.execute { screenClient.stop(clearFrame = false) }
    }

    fun resumeScreenIfWanted() {
        val wantMon = when {
            extScreenActive.value -> 1
            screenStream.value -> 0
            else -> -1
        }
        if (wantMon < 0) return
        val host = curHost
        val port = curPort
        val fp = curFp
        val devId = curDeviceId
        val token = curToken
        val wifiBind = lastGoodWifiBind
        if (state.value is Conn.Online && ws != null && host.isNotBlank() && devId.isNotBlank() && token.isNotBlank()) {
            if (!screenClient.isRunning() || screenClient.currentMonitor() != wantMon) {
                streamExec.execute {
                    val curWant = if (extScreenActive.value) 1 else if (screenStream.value) 0 else -1
                    if (curWant == wantMon && (!screenClient.isRunning() || screenClient.currentMonitor() != wantMon)) {
                        screenClient.start(host, port, fp, devId, token, preferWifiBind = wifiBind, mon = wantMon)
                    }
                }
            }
        }
    }

    fun watchMixer(on: Boolean) = send("mixer.watch") { put("on", on) }

    fun watchLiveWindows(on: Boolean) = send("live.watch") { put("on", on) }

    fun focusWindow(hwnd: Long) {
        if (hwnd == 0L) return
        liveWindows.value = liveWindows.value.map {
            if (it.hwnd == hwnd) it.copy(active = true, minimized = false) else it.copy(active = false)
        }
        send("win.focus") { put("hwnd", hwnd) }
    }

    fun windowAction(hwnd: Long, act: String) {
        if (hwnd == 0L) return
        when (act) {
            "focus" -> {
                liveWindows.value = liveWindows.value.map {
                    if (it.hwnd == hwnd) it.copy(active = true, minimized = false) else it.copy(active = false)
                }
            }
            "min" -> {
                liveWindows.value = liveWindows.value.map {
                    if (it.hwnd == hwnd) it.copy(active = false, minimized = true) else it
                }
            }
            "close" -> {
                liveWindows.value = liveWindows.value.filterNot { it.hwnd == hwnd }
            }
        }
        send("win.act") {
            put("hwnd", hwnd)
            put("act", act)
        }
    }

    fun setBrightness(v: Int) {
        val x = v.coerceIn(0, 100)
        sys.value = sys.value.copy(brightness = x)
        send("pc.brightness") { put("v", x) }
    }

    fun mixerSet(m: MixerItem, vol: Int? = null, mute: Boolean? = null) {
        mixer.value = mixer.value.map {
            if (it.pid == m.pid && it.devId == m.devId) it.copy(vol = vol ?: it.vol, muted = mute ?: it.muted) else it
        }
        send("mixer.set") {
            put("pid", m.pid)
            put("name", m.name)
            if (m.devId.isNotBlank()) put("devId", m.devId)
            if (vol != null) put("v", vol)
            if (mute != null) put("m", mute)
        }
    }

    private suspend fun ensureSoundUploaded(id: String): Boolean {
        val w = ws ?: return false
        if (id.isBlank()) return false
        if (id in pcSounds) return true
        val pair = store.readSoundBase64(id)
        if (pair == null) {
            errors.tryEmit("Sound file not found on phone")
            return false
        }
        val waiter = CompletableDeferred<Boolean>()
        pendingSoundSaves[id] = waiter
        val payload = JSONObject()
            .put("t", "sound.upload")
            .put("id", id)
            .put("ext", pair.first)
            .put("data", pair.second)
            .toString()
        val ok = w.send(payload)
        if (!ok) {
            pendingSoundSaves.remove(id)
            if (state.value is Conn.Online) reconnectNow(rediscoverFirst = false)
            return false
        }
        // Tunggu konfirmasi sound.saved dari Windows (maks 8 detik) agar tidak menandai cache terlalu dini bila gagal!
        val confirmed = withTimeoutOrNull(8000L) { waiter.await() }
        if (confirmed == null) {
            pendingSoundSaves.remove(id)
            return id in pcSounds
        }
        return confirmed
    }

    fun playSoundTest(id: String, vol: Int = 100, name: String = "") {
        if (id.isBlank()) return
        if (ws == null) {
            errors.tryEmit("Not connected to PC")
            return
        }
        scope.launch(Dispatchers.IO) {
            if (!ensureSoundUploaded(id)) return@launch
            send("sound.play") {
                put("id", id)
                put("vol", vol.coerceIn(0, 100))
                if (name.isNotBlank()) put("name", name)
            }
        }
    }

    fun stopSounds() {
        soundProg.value = SoundProgress()
        send("sound.stop")
    }

    /** Ekspansi sub-macro (kind="macro") menjadi daftar langkah datar dengan proteksi anti-rekursi & batas 200 langkah. */
    private fun expandMacroSteps(
        steps: List<Step>,
        allMacros: Map<String, Macro>,
        visited: Set<String>,
        depth: Int,
        out: MutableList<Step>,
    ) {
        if (depth > 5 || out.size >= 200) return
        for (s in steps) {
            if (out.size >= 200) break
            if (s.kind == "macro") {
                val targetId = s.v.trim()
                if (targetId.isEmpty() || targetId in visited) continue
                val sub = allMacros[targetId] ?: continue
                val subReps = if (sub.repeat <= 0) 1 else sub.repeat.coerceIn(1, 20)
                val nextVisited = visited + targetId
                repeat(subReps) {
                    if (out.size < 200) {
                        expandMacroSteps(sub.steps, allMacros, nextVisited, depth + 1, out)
                    }
                }
            } else {
                out.add(s)
            }
        }
    }

    fun macroRun(m: Macro, allMacros: List<Macro> = emptyList()) {
        if (ws == null) {
            errors.tryEmit("Not connected to PC")
            return
        }
        // Jalur instan soundboard: 1 langkah suara langsung diputar monofonik & tampil di progres bar suara
        if (m.steps.size == 1 && m.steps[0].kind == "sound" && m.repeat == 1 && m.steps[0].opt != "wait") {
            val s = m.steps[0]
            playSoundTest(s.v, s.ms, m.name.ifBlank { s.name })
            return
        }
        val flatSteps = if (m.steps.any { it.kind == "macro" }) {
            val map = allMacros.associateBy { it.id }
            val out = mutableListOf<Step>()
            expandMacroSteps(m.steps, map, setOf(m.id), 0, out)
            out
        } else {
            m.steps
        }
        if (flatSteps.isEmpty()) {
            errors.tryEmit("Macro has no valid steps")
            return
        }
        val missingSounds = flatSteps.filter { it.kind == "sound" && it.v.isNotBlank() && it.v !in pcSounds }
            .map { it.v }.distinct()
        if (missingSounds.isEmpty()) {
            send("macro.run") {
                put("id", m.id)
                put("name", m.name)
                put("steps", JSONArray(flatSteps.map { it.toJson() }))
                put("repeat", m.repeat)
                put("stepDelay", m.stepDelayMs.coerceIn(0, 20000))
            }
        } else {
            scope.launch(Dispatchers.IO) {
                for (sid in missingSounds) {
                    if (!ensureSoundUploaded(sid)) return@launch
                }
                send("macro.run") {
                    put("id", m.id)
                    put("name", m.name)
                    put("steps", JSONArray(flatSteps.map { it.toJson() }))
                    put("repeat", m.repeat)
                    put("stepDelay", m.stepDelayMs.coerceIn(0, 20000))
                }
            }
        }
    }

    fun macroCancel() {
        macroProg.value = MacroProgress()
        soundProg.value = SoundProgress()
        send("macro.cancel")
    }

    // ---- Snap-to-PC & Continuity Handoff (v26.0) ----
    fun pullHandoff() {
        if (ws == null) {
            errors.tryEmit("Not connected to PC")
            return
        }
        send("handoff.pull")
    }

    suspend fun sendSnap(jpegBytes: ByteArray, action: String, autoPaste: Boolean): SnapResponse {
        val w = ws ?: return SnapResponse(ok = false, action = action, err = "Not connected to PC")
        if (jpegBytes.isEmpty()) return SnapResponse(ok = false, action = action, err = "Empty image")
        if (jpegBytes.size > 5_500_000) return SnapResponse(ok = false, action = action, err = "Image too large")
        val reqId = java.util.UUID.randomUUID().toString()
        val waiter = CompletableDeferred<SnapResponse>()
        pendingSnaps[reqId] = waiter
        val payload = JSONObject()
            .put("t", "handoff.snap")
            .put("reqId", reqId)
            .put("action", action)
            .put("autoPaste", autoPaste)
            .put("data", Base64.encodeToString(jpegBytes, Base64.NO_WRAP))
            .toString()
        if (!w.send(payload)) {
            pendingSnaps.remove(reqId)
            return SnapResponse(ok = false, action = action, err = "Failed to send to PC")
        }
        val res = withTimeoutOrNull(20_000L) { waiter.await() }
        if (res == null) {
            pendingSnaps.remove(reqId)
            return SnapResponse(ok = false, action = action, err = "PC timed out — make sure AllDeck v27.5 is running on Windows")
        }
        return res
    }

    suspend fun sendHandoffText(kind: String, value: String, action: String): HandoffSendResponse {
        val w = ws ?: return HandoffSendResponse(ok = false, err = "Not connected to PC")
        val reqId = java.util.UUID.randomUUID().toString()
        val waiter = CompletableDeferred<HandoffSendResponse>()
        pendingHandoffSends[reqId] = waiter
        val payload = JSONObject()
            .put("t", "handoff.send")
            .put("reqId", reqId)
            .put("kind", kind)
            .put("v", value)
            .put("action", action)
            .toString()
        if (!w.send(payload)) {
            pendingHandoffSends.remove(reqId)
            return HandoffSendResponse(ok = false, err = "Failed to send to PC")
        }
        val res = withTimeoutOrNull(8000L) { waiter.await() }
        if (res == null) {
            pendingHandoffSends.remove(reqId)
            return HandoffSendResponse(ok = false, err = "PC did not respond (update Windows AllDeck to v27.5)")
        }
        return res
    }

    suspend fun sendHandoffFile(
        name: String,
        size: Long,
        action: String,
        autoPaste: Boolean,
        input: java.io.InputStream,
        onProgress: (Float) -> Unit = {},
    ): HandoffFileResponse {
        val w = ws ?: return HandoffFileResponse(ok = false, err = "Not connected to PC")
        if (size > 100L * 1024L * 1024L) return HandoffFileResponse(ok = false, err = "File too large (max 100 MB)")

        val id = java.util.UUID.randomUUID().toString()
        val resWaiter = CompletableDeferred<HandoffFileResponse>()
        pendingFileResults[id] = resWaiter

        val startMsg = JSONObject()
            .put("t", "handoff.file.start")
            .put("id", id)
            .put("name", name)
            .put("size", size.coerceAtLeast(0L))
            .put("action", action)
            .toString()
        if (!w.send(startMsg)) {
            pendingFileResults.remove(id)
            return HandoffFileResponse(ok = false, err = "Failed to start file transfer")
        }

        var completed = false
        try {
            val buf = ByteArray(48 * 1024)
            var seq = 0
            var sentBytes = 0L
            while (true) {
                currentCoroutineContext().ensureActive()
                if (resWaiter.isCompleted) {
                    completed = true
                    return resWaiter.await()
                }
                val n = input.read(buf)
                if (n <= 0) break

                // Backpressure ringan agar socket kontrol & heartbeat tetap responsif pada file puluhan MB
                var waitTicks = 0
                while (w.queueSize() > 384 * 1024 && waitTicks < 100) {
                    delay(20L)
                    waitTicks++
                }

                val b64 = Base64.encodeToString(buf, 0, n, Base64.NO_WRAP)
                val expectAck = ((seq + 1) % 8) == 0
                val ackWaiter = if (expectAck) {
                    CompletableDeferred<Int>().also { pendingFileAcks[id] = it }
                } else null

                val chunkMsg = JSONObject()
                    .put("t", "handoff.file.chunk")
                    .put("id", id)
                    .put("seq", seq)
                    .put("data", b64)
                    .toString()
                if (!w.send(chunkMsg)) {
                    pendingFileAcks.remove(id)
                    return HandoffFileResponse(ok = false, err = "Connection dropped during transfer")
                }

                seq++
                sentBytes += n
                if (size > 0L) onProgress((sentBytes.toFloat() / size.toFloat()).coerceIn(0f, 0.96f))

                if (ackWaiter != null) {
                    val ack = withTimeoutOrNull(12_000L) { ackWaiter.await() }
                    pendingFileAcks.remove(id)
                    if (resWaiter.isCompleted) {
                        completed = true
                        return resWaiter.await()
                    }
                    if (ack == null || ack < 0) {
                        return HandoffFileResponse(ok = false, err = "Transfer interrupted")
                    }
                }
            }

            val endMsg = JSONObject()
                .put("t", "handoff.file.end")
                .put("id", id)
                .put("autoPaste", autoPaste)
                .toString()
            if (!w.send(endMsg)) {
                return HandoffFileResponse(ok = false, err = "Failed to finish transfer")
            }
            onProgress(0.98f)
            val finalRes = withTimeoutOrNull(25_000L) { resWaiter.await() }
            completed = true
            return finalRes ?: HandoffFileResponse(ok = false, err = "PC timed out finalizing file")
        } finally {
            pendingFileAcks.remove(id)
            pendingFileResults.remove(id)
            if (!completed) {
                runCatching {
                    w.send(JSONObject().put("t", "handoff.file.abort").put("id", id).toString())
                }
            }
        }
    }
}
