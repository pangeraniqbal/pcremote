package com.pcremote

import android.annotation.SuppressLint
import android.content.Context
import android.net.wifi.WifiManager
import android.os.Build
import android.os.SystemClock
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.security.MessageDigest
import java.security.cert.CertificateException
import java.security.cert.X509Certificate
import java.util.concurrent.TimeUnit
import javax.net.ssl.SSLContext
import javax.net.ssl.TrustManager
import javax.net.ssl.X509TrustManager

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
            throw CertificateException("Sidik jari sertifikat PC berubah")
        }
    }

    override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
}

class Opened(val res: Open, val ws: WebSocket, val trust: PinTrust)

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
    val media = MutableStateFlow(MediaInfo())
    val audio = MutableStateFlow(AudioInfo())
    val sys = MutableStateFlow(SysInfo())
    val activeApp = MutableStateFlow(ActiveAppInfo())
    val pcApps = MutableStateFlow<List<AppItem>?>(null)
    val mixer = MutableStateFlow<List<MixerItem>>(emptyList())
    val outputs = MutableStateFlow<List<AudioOutput>>(emptyList())
    val macroProg = MutableStateFlow(MacroProgress())
    val errors = MutableSharedFlow<String>(extraBufferCapacity = 8)

    private val base = OkHttpClient.Builder()
        .pingInterval(10, TimeUnit.SECONDS)
        .connectTimeout(4, TimeUnit.SECONDS)
        .retryOnConnectionFailure(false)
        .build()

    @Volatile private var ws: WebSocket? = null
    private var job: Job? = null
    private var wifiLock: WifiManager.WifiLock? = null

    // ------------------------------------------------------------------ lifecycle
    fun start() {
        if (job?.isActive == true) return
        job = scope.launch { runLoop() }
    }

    fun stop() {
        job?.cancel()
        job = null
        ws?.close(1000, null)
        ws = null
        releaseLock()
    }

    fun reconnectNow() {
        stop()
        start()
    }

    /** Hapus pairing di HP dan minta PC melupakan perangkat ini. */
    fun forget() {
        scope.launch {
            send("unpair")
            delay(200)
            stop()
            store.clearSaved()
            state.value = Conn.Unpaired(null)
        }
    }

    // ------------------------------------------------------------------ connect loop
    private fun backoff(n: Int) = minOf(600L * n, 3000L)

    private suspend fun runLoop() {
        val first = store.saved()
        if (first == null) {
            state.value = Conn.Unpaired(null)
            return
        }
        var cur: Saved = first
        serverName.value = cur.name
        state.value = Conn.Connecting
        val id = store.deviceId()
        var fails = 0

        while (true) {
            currentCoroutineContext().ensureActive()
            val closed = CompletableDeferred<Unit>()
            val hello = JSONObject().put("t", "hello").put("id", id).put("token", cur.token).put("name", Build.MODEL)
            val o = open(cur.host, cur.port, cur.fp, hello, closed)

            when (val r = o.res) {
                is Open.Ok -> {
                    val sock = o.ws
                    ws = sock
                    fails = 0
                    state.value = Conn.Online
                    acquireLock()
                    try {
                        coroutineScope {
                            val pinger = launch {
                                while (true) {
                                    delay(4000)
                                    sock.send("{\"t\":\"ping\"}")
                                }
                            }
                            closed.await()
                            pinger.cancel()
                        }
                    } finally {
                        if (ws === sock) ws = null
                        sock.cancel()
                    }
                    releaseLock()
                    state.value = Conn.Lost
                    delay(300)
                }

                is Open.Denied -> {
                    o.ws.cancel()
                    if (r.reason == "bad_token") {
                        store.clearSaved()
                        state.value = Conn.Unpaired("PC tidak mengenali HP ini lagi. Pasangkan ulang dengan PIN.")
                        return
                    }
                    fails++
                    delay(backoff(fails))
                }

                is Open.BadCert -> {
                    o.ws.cancel()
                    store.clearSaved()
                    state.value = Conn.Unpaired("Identitas PC berubah (sertifikat baru). Pasangkan ulang dengan PIN.")
                    return
                }

                is Open.Fail -> {
                    o.ws.cancel()
                    fails++
                    state.value = if (fails < 3) Conn.Connecting else Conn.Lost
                    // IP PC mungkin berubah (DHCP): cari ulang berdasarkan ID server.
                    if (fails % 2 == 0) rediscover(cur)?.let { cur = it }
                    delay(backoff(fails))
                }
            }
        }
    }

    private suspend fun rediscover(s: Saved): Saved? {
        val f = Discovery.scan(ctx, 1500, s.serverId).firstOrNull { it.id == s.serverId } ?: return null
        if (f.host == s.host && f.port == s.port) return null
        val n = s.copy(host = f.host, port = f.port)
        store.save(n)
        return n
    }

    // ------------------------------------------------------------------ socket
    private fun clientFor(trust: PinTrust): OkHttpClient {
        val sc = SSLContext.getInstance("TLS")
        sc.init(null, arrayOf<TrustManager>(trust), null)
        val b = base.newBuilder()
            .sslSocketFactory(sc.socketFactory, trust)
            .hostnameVerifier { _, _ -> true }       // identitas dijamin lewat pin sidik jari, bukan hostname
        Net.wifi(ctx)?.let { b.socketFactory(it.socketFactory) }
        return b.build()
    }

    private suspend fun open(host: String, port: Int, fp: String?, first: JSONObject, closed: CompletableDeferred<Unit>): Opened {
        val trust = PinTrust(fp)
        val http = clientFor(trust)
        val authed = CompletableDeferred<Open>()
        val req = Request.Builder().url("https://$host:$port/").build()
        val sock = http.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                webSocket.send(first.toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                onMsg(text, authed)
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
        val res = withTimeoutOrNull(7000) { authed.await() } ?: Open.Fail("timeout")
        return Opened(res, sock, trust)
    }

    private fun onMsg(text: String, authed: CompletableDeferred<Open>) {
        val o = try { JSONObject(text) } catch (e: Exception) { return }
        when (o.optString("t")) {
            "auth" -> authed.complete(
                if (o.optBoolean("ok")) Open.Ok(o.optString("token", ""), o.optString("serverId"), o.optString("name"))
                else Open.Denied(o.optString("reason"), o.optInt("retry"))
            )
            "media" -> media.value = MediaInfo(
                o.optBoolean("active"), o.optString("title"), o.optString("artist"), o.optString("app"),
                o.optBoolean("playing"), o.optDouble("pos", 0.0), o.optDouble("dur", 0.0),
                o.optBoolean("canSeek"), SystemClock.elapsedRealtime(),
            )
            "audio" -> audio.value = AudioInfo(o.optInt("vol"), o.optBoolean("muted"), o.optString("mic", "none"))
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
                    MixerItem(it.optInt("pid"), it.optString("name"), it.optInt("vol"), it.optBoolean("muted"))
                }
                o.optJSONArray("outputs")?.let { arr ->
                    outputs.value = list(arr) {
                        AudioOutput(it.optString("id"), it.optString("name"), it.optBoolean("active"))
                    }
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
            "err" -> errors.tryEmit(o.optString("msg"))
        }
    }

    private fun <T> list(a: JSONArray?, f: (JSONObject) -> T): List<T> =
        if (a == null) emptyList() else (0 until a.length()).map { f(a.getJSONObject(it)) }

    // ------------------------------------------------------------------ pairing (sekali saja)
    suspend fun pair(host: String, port: Int, pin: String): PairResult {
        val closed = CompletableDeferred<Unit>()
        val msg = JSONObject().put("t", "pair").put("pin", pin).put("id", store.deviceId()).put("name", Build.MODEL)
        val o = open(host, port, null, msg, closed)
        o.ws.close(1000, null)
        return when (val r = o.res) {
            is Open.Ok ->
                if (r.token.isEmpty()) PairResult.Err("Respons PC tidak valid")
                else {
                    store.save(Saved(r.serverId, r.name, host, port, r.token, o.trust.seen ?: ""))
                    start()
                    PairResult.Ok
                }
            is Open.Denied -> PairResult.Err(
                when (r.reason) {
                    "bad_pin" -> "PIN salah. Periksa PIN yang tampil di PC."
                    "locked" -> "Terlalu banyak percobaan. Coba lagi dalam ${r.retry} detik (PIN di PC sudah diganti)."
                    else -> "Pairing ditolak PC."
                }
            )
            is Open.BadCert, is Open.Fail -> PairResult.Err(
                "Tidak bisa terhubung ke $host. Pastikan HP & PC satu Wi-Fi, PC Remote berjalan di Windows, dan firewall sudah diizinkan."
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
        val w = ws ?: return
        w.send(JSONObject().put("t", t).apply(build).toString())
    }

    fun combo(key: String, vararg mods: String) = send("key.combo") {
        put("key", key)
        put("mods", JSONArray(mods.toList()))
    }

    fun typeText(del: Int, ins: String) = send("key.text") { put("del", del); put("ins", ins) }
    fun mediaCmd(a: String) = send("media.cmd") { put("a", a) }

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
        audio.value = audio.value.copy(vol = (audio.value.vol + d).coerceIn(0, 100))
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

    fun setAudioOutput(id: String) {
        outputs.value = outputs.value.map { it.copy(active = it.id == id) }
        send("audio.out") { put("id", id) }
    }

    fun setBrightness(v: Int) {
        val x = v.coerceIn(0, 100)
        sys.value = sys.value.copy(brightness = x)
        send("pc.brightness") { put("v", x) }
    }

    fun mixerSet(pid: Int, vol: Int? = null, mute: Boolean? = null) {
        mixer.value = mixer.value.map {
            if (it.pid == pid) it.copy(vol = vol ?: it.vol, muted = mute ?: it.muted) else it
        }
        send("mixer.set") {
            put("pid", pid)
            if (vol != null) put("v", vol)
            if (mute != null) put("m", mute)
        }
    }

    fun macroRun(m: Macro) = send("macro.run") {
        put("id", m.id)
        put("name", m.name)
        put("steps", JSONArray(m.steps.map { it.toJson() }))
        put("repeat", m.repeat)
    }

    fun macroCancel() {
        macroProg.value = MacroProgress()
        send("macro.cancel")
    }
}
