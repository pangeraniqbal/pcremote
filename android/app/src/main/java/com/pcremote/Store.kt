package com.pcremote

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import android.util.Base64
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

private val Context.ds by preferencesDataStore(name = "pcremote")

private fun strList(a: JSONArray?): List<String> =
    if (a == null) emptyList() else (0 until a.length()).map { a.getString(it) }

private fun objs(s: String?): List<JSONObject> = try {
    if (s.isNullOrBlank()) emptyList() else JSONArray(s).let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
} catch (e: Exception) {
    emptyList()
}

fun Step.toJson(): JSONObject = JSONObject()
    .put("k", kind).put("v", v).put("name", name)
    .put("mods", JSONArray(mods)).put("key", key).put("ms", ms)
    .put("opt", opt).put("x", x).put("y", y).put("x2", x2).put("y2", y2)

private fun JSONObject.toStep() = Step(
    kind = optString("k"), v = optString("v"), name = optString("name"),
    mods = strList(optJSONArray("mods")), key = optString("key"), ms = optInt("ms", 1000),
    opt = optString("opt"), x = optInt("x", 0), y = optInt("y", 0),
    x2 = optInt("x2", 0), y2 = optInt("y2", 0),
)

data class ImportedSound(val id: String, val name: String, val ext: String)
data class RestoreSummary(val apps: Int, val macros: Int, val hotkeys: Int, val sounds: Int)
data class ExtDisplayPrefs(
    val resIdx: Int = 0,
    val side: String = "right",
    val touchMode: Int = 1, // 0 = Pad, 1 = Touch, 2 = None
)
data class GamepadPrefs(
    val preset: Int = 0,
    val camSens: Int = 1,
    val invertY: Boolean = false,
    val rumble: Boolean = true,
    val kbRmb: Boolean = true,
)
data class MicPrefs(
    val gain: Float = 1.0f,
    val noiseGate: Boolean = true,
    val ptt: Boolean = false,
    val autoDefault: Boolean = true,
    val soundToMic: Boolean = true,
)
data class WebcamPrefs(
    val use1080p: Boolean = true,
    val frontCamera: Boolean = false,
    val mirror: Boolean = false,
)

/** Semua yang harus bertahan: sesi pairing (token), daftar aplikasi, macro, hotkey, pengaturan pad, & klip soundboard. */
class Store(private val ctx: Context) {
    companion object {
        private const val MAX_SOUND_BYTES = 4 * 1024 * 1024
        private val ALLOWED_EXT = setOf("mp3", "wav", "m4a", "aac", "wma", "aiff", "flac", "ogg")
    }

    private object K {
        val DEVICE = stringPreferencesKey("device_id")
        val SAVED = stringPreferencesKey("saved")
        val LAST_HOST = stringPreferencesKey("last_host")
        val APPS = stringPreferencesKey("apps")
        val HOTKEYS = stringPreferencesKey("hotkeys")
        val MACROS = stringPreferencesKey("macros")
        val SENS = floatPreferencesKey("pad_sens")
        val NATURAL = booleanPreferencesKey("pad_natural")
        val GYRO_SENS = floatPreferencesKey("gyro_sens")
        val GYRO_HOLD = booleanPreferencesKey("gyro_hold")
        val STREAM_MODE = stringPreferencesKey("stream_mode")
        val SCREEN_CODEC = stringPreferencesKey("screen_codec")
        val VOICE_LANG = stringPreferencesKey("voice_lang")
        val EXT_RES_IDX = intPreferencesKey("ext_res_idx")
        val EXT_SIDE = stringPreferencesKey("ext_side")
        val EXT_DIRECT = booleanPreferencesKey("ext_direct_touch")
        val EXT_TOUCH_MODE = intPreferencesKey("ext_touch_mode")
        val GP_PRESET = intPreferencesKey("gp_preset")
        val GP_CAM_SENS = intPreferencesKey("gp_cam_sens")
        val GP_INVERT_Y = booleanPreferencesKey("gp_invert_y")
        val GP_RUMBLE = booleanPreferencesKey("gp_rumble")
        val GP_KB_RMB = booleanPreferencesKey("gp_kb_rmb")
        val MIC_GAIN = floatPreferencesKey("mic_gain")
        val MIC_GATE = booleanPreferencesKey("mic_gate")
        val MIC_PTT = booleanPreferencesKey("mic_ptt")
        val MIC_AUTO_DEF = booleanPreferencesKey("mic_auto_def")
        val MIC_SOUND = booleanPreferencesKey("mic_sound")
        val WC_1080P = booleanPreferencesKey("wc_1080p")
        val WC_FRONT = booleanPreferencesKey("wc_front")
        val WC_MIRROR = booleanPreferencesKey("wc_mirror")
    }

    private fun soundsDir(): File = File(ctx.filesDir, "sounds").apply { mkdirs() }

    private fun cleanSoundId(id: String): String =
        id.filter { it.isLetterOrDigit() || it == '_' || it == '-' }.take(64)

    private fun cleanExt(raw: String?): String {
        val e = raw?.trim()?.lowercase()?.removePrefix(".") ?: return "mp3"
        val mapped = when (e) {
            "mpeg", "mpga" -> "mp3"
            "mp4", "x-m4a", "m4b" -> "m4a"
            "x-wav", "wave", "vnd.wave" -> "wav"
            "aacp", "x-aac" -> "aac"
            "x-flac" -> "flac"
            "opus", "oga", "x-ogg" -> "ogg"
            "x-ms-wma" -> "wma"
            "x-aiff", "aif" -> "aiff"
            else -> e
        }
        return if (mapped in ALLOWED_EXT) mapped else "mp3"
    }

    suspend fun deviceId(): String {
        var id = ""
        ctx.ds.edit { p -> id = p[K.DEVICE] ?: UUID.randomUUID().toString().also { p[K.DEVICE] = it } }
        return id
    }

    suspend fun saved(): Saved? = ctx.ds.data.first()[K.SAVED]?.let {
        runCatching {
            val o = JSONObject(it)
            Saved(o.getString("sid"), o.getString("name"), o.getString("host"), o.getInt("port"), o.getString("token"), o.optString("fp"))
        }.getOrNull()
    }

    suspend fun save(s: Saved) {
        ctx.ds.edit {
            it[K.SAVED] = JSONObject().put("sid", s.serverId).put("name", s.name).put("host", s.host)
                .put("port", s.port).put("token", s.token).put("fp", s.fp).toString()
            it[K.LAST_HOST] = s.host
        }
    }

    suspend fun clearSaved() { ctx.ds.edit { it.remove(K.SAVED) } }
    suspend fun lastHost(): String? = ctx.ds.data.first()[K.LAST_HOST]

    // ---- aplikasi
    private fun parseApps(raw: String?): List<AppItem> =
        objs(raw).map { AppItem(it.optString("id"), it.optString("name"), it.optString("icon"), it.optString("folder")) }

    private fun encodeApps(l: List<AppItem>): String =
        JSONArray(l.map {
            JSONObject().put("id", it.id).put("name", it.name).put("icon", it.icon).put("folder", it.folder)
        }).toString()

    val apps: Flow<List<AppItem>> = ctx.ds.data.map { p -> parseApps(p[K.APPS]) }

    suspend fun setApps(l: List<AppItem>) {
        ctx.ds.edit { p -> p[K.APPS] = encodeApps(l) }
    }

    suspend fun toggleApp(a: AppItem) {
        ctx.ds.edit { p ->
            val cur = parseApps(p[K.APPS])
            val next = if (cur.any { it.id == a.id }) cur.filter { it.id != a.id } else cur + a
            p[K.APPS] = encodeApps(next)
        }
    }

    suspend fun removeApp(id: String) {
        ctx.ds.edit { p ->
            val cur = parseApps(p[K.APPS])
            p[K.APPS] = encodeApps(cur.filter { it.id != id })
        }
    }

    suspend fun setAppFolder(id: String, folder: String) {
        val f = folder.trim().take(20)
        ctx.ds.edit { p ->
            val cur = parseApps(p[K.APPS])
            p[K.APPS] = encodeApps(cur.map { if (it.id == id) it.copy(folder = f) else it })
        }
    }

    // ---- hotkey
    val hotkeys: Flow<List<Hotkey>> = ctx.ds.data.map { p ->
        objs(p[K.HOTKEYS]).map { Hotkey(it.optString("label"), strList(it.optJSONArray("mods")), it.optString("key")) }
    }

    suspend fun setHotkeys(l: List<Hotkey>) {
        ctx.ds.edit { p ->
            p[K.HOTKEYS] = JSONArray(l.map {
                JSONObject().put("label", it.label).put("mods", JSONArray(it.mods)).put("key", it.key)
            }).toString()
        }
    }

    // ---- macro
    private fun normRepeat(raw: Int): Int = if (raw == 0) 0 else raw.coerceIn(1, 99)

    private fun parseMacros(raw: String?): List<Macro> =
        objs(raw).map { o ->
            val st = o.optJSONArray("steps")
            Macro(
                id = o.optString("id"),
                name = o.optString("name"),
                steps = if (st == null) emptyList() else (0 until st.length()).map { st.getJSONObject(it).toStep() },
                folder = o.optString("folder"),
                repeat = normRepeat(o.optInt("repeat", 1)),
                stepDelayMs = o.optInt("stepDelayMs", 100).coerceIn(0, 20000),
            )
        }

    private fun encodeMacros(l: List<Macro>): String =
        JSONArray(l.map {
            JSONObject()
                .put("id", it.id)
                .put("name", it.name)
                .put("folder", it.folder)
                .put("repeat", normRepeat(it.repeat))
                .put("stepDelayMs", it.stepDelayMs.coerceIn(0, 20000))
                .put("steps", JSONArray(it.steps.map { s -> s.toJson() }))
        }).toString()

    val macros: Flow<List<Macro>> = ctx.ds.data.map { p -> parseMacros(p[K.MACROS]) }

    suspend fun setMacros(l: List<Macro>) {
        ctx.ds.edit { p -> p[K.MACROS] = encodeMacros(l) }
        cleanupUnusedSounds(l)
    }

    suspend fun upsertMacro(m: Macro) {
        var result: List<Macro> = emptyList()
        ctx.ds.edit { p ->
            val cur = parseMacros(p[K.MACROS])
            result = if (cur.any { it.id == m.id }) cur.map { if (it.id == m.id) m else it } else cur + m
            p[K.MACROS] = encodeMacros(result)
        }
        cleanupUnusedSounds(result)
    }

    suspend fun deleteMacro(id: String) {
        var result: List<Macro> = emptyList()
        ctx.ds.edit { p ->
            val cur = parseMacros(p[K.MACROS])
            result = cur.filter { it.id != id }
            p[K.MACROS] = encodeMacros(result)
        }
        cleanupUnusedSounds(result)
    }

    // ---- trackpad, gyro & mode streaming
    val padSens: Flow<Float> = ctx.ds.data.map { it[K.SENS] ?: 1.4f }
    val padNatural: Flow<Boolean> = ctx.ds.data.map { it[K.NATURAL] ?: true }
    suspend fun setPad(sens: Float, natural: Boolean) {
        ctx.ds.edit { it[K.SENS] = sens; it[K.NATURAL] = natural }
    }

    val gyroSens: Flow<Float> = ctx.ds.data.map { (it[K.GYRO_SENS] ?: 1.2f).coerceIn(0.4f, 3.0f) }
    val gyroHoldMode: Flow<Boolean> = ctx.ds.data.map { it[K.GYRO_HOLD] ?: true } // true = Tahan bidik (default), false = Toggle aktif
    suspend fun setGyro(sens: Float, holdMode: Boolean) {
        ctx.ds.edit {
            it[K.GYRO_SENS] = sens.coerceIn(0.4f, 3.0f)
            it[K.GYRO_HOLD] = holdMode
        }
    }

    val streamMode: Flow<StreamMode> = ctx.ds.data.map { StreamMode.fromKey(it[K.STREAM_MODE]) }
    suspend fun setStreamMode(mode: StreamMode) {
        ctx.ds.edit { it[K.STREAM_MODE] = mode.key }
    }

    /** Codec layar pilihan user: "auto" (H.264 GPU + fallback JPEG otomatis) atau "jpeg" (kompatibel klasik). */
    val screenCodec: Flow<String> = ctx.ds.data.map { raw ->
        if (raw[K.SCREEN_CODEC] == "jpeg") "jpeg" else "auto"
    }
    suspend fun setScreenCodec(codec: String) {
        val clean = if (codec == "jpeg") "jpeg" else "auto"
        ctx.ds.edit { it[K.SCREEN_CODEC] = clean }
    }

    val extDisplayPrefs: Flow<ExtDisplayPrefs> = ctx.ds.data.map { p ->
        val side = when (p[K.EXT_SIDE]) {
            "left", "top", "bottom" -> p[K.EXT_SIDE]!!
            else -> "right"
        }
        val mode = p[K.EXT_TOUCH_MODE]?.coerceIn(0, 2)
            ?: if (p[K.EXT_DIRECT] ?: true) 1 else 0
        ExtDisplayPrefs(
            resIdx = (p[K.EXT_RES_IDX] ?: 0).coerceIn(0, 4),
            side = side,
            touchMode = mode,
        )
    }
    suspend fun setExtDisplayPrefs(resIdx: Int, side: String, touchMode: Int) {
        val cleanSide = when (side) {
            "left", "top", "bottom" -> side
            else -> "right"
        }
        val cleanMode = touchMode.coerceIn(0, 2)
        ctx.ds.edit {
            it[K.EXT_RES_IDX] = resIdx.coerceIn(0, 4)
            it[K.EXT_SIDE] = cleanSide
            it[K.EXT_TOUCH_MODE] = cleanMode
            it[K.EXT_DIRECT] = cleanMode == 1
        }
    }

    val gamepadPrefs: Flow<GamepadPrefs> = ctx.ds.data.map { p ->
        GamepadPrefs(
            preset = (p[K.GP_PRESET] ?: 0).coerceIn(0, 2),
            camSens = (p[K.GP_CAM_SENS] ?: 1).coerceIn(0, 2),
            invertY = p[K.GP_INVERT_Y] ?: false,
            rumble = p[K.GP_RUMBLE] ?: true,
            kbRmb = p[K.GP_KB_RMB] ?: true,
        )
    }
    suspend fun setGamepadPrefs(preset: Int, camSens: Int, invertY: Boolean, rumble: Boolean, kbRmb: Boolean) {
        ctx.ds.edit {
            it[K.GP_PRESET] = preset.coerceIn(0, 2)
            it[K.GP_CAM_SENS] = camSens.coerceIn(0, 2)
            it[K.GP_INVERT_Y] = invertY
            it[K.GP_RUMBLE] = rumble
            it[K.GP_KB_RMB] = kbRmb
        }
    }

    val micPrefs: Flow<MicPrefs> = ctx.ds.data.map { p ->
        MicPrefs(
            gain = (p[K.MIC_GAIN] ?: 1.0f).coerceIn(0.5f, 2.5f),
            noiseGate = p[K.MIC_GATE] ?: true,
            ptt = p[K.MIC_PTT] ?: false,
            autoDefault = p[K.MIC_AUTO_DEF] ?: true,
            soundToMic = p[K.MIC_SOUND] ?: true,
        )
    }
    suspend fun setMicPrefs(gain: Float, noiseGate: Boolean, ptt: Boolean, autoDefault: Boolean, soundToMic: Boolean) {
        ctx.ds.edit {
            it[K.MIC_GAIN] = gain.coerceIn(0.5f, 2.5f)
            it[K.MIC_GATE] = noiseGate
            it[K.MIC_PTT] = ptt
            it[K.MIC_AUTO_DEF] = autoDefault
            it[K.MIC_SOUND] = soundToMic
        }
    }

    val webcamPrefs: Flow<WebcamPrefs> = ctx.ds.data.map { p ->
        WebcamPrefs(
            use1080p = p[K.WC_1080P] ?: true,
            frontCamera = p[K.WC_FRONT] ?: false,
            mirror = p[K.WC_MIRROR] ?: false,
        )
    }
    suspend fun setWebcamPrefs(use1080p: Boolean, frontCamera: Boolean, mirror: Boolean) {
        ctx.ds.edit {
            it[K.WC_1080P] = use1080p
            it[K.WC_FRONT] = frontCamera
            it[K.WC_MIRROR] = mirror
        }
    }

    val voiceLang: Flow<String> = ctx.ds.data.map { raw ->
        when (raw[K.VOICE_LANG]) {
            "auto", "en-US", "id-ID" -> raw[K.VOICE_LANG]!!
            else -> "id-ID"
        }
    }
    suspend fun setVoiceLang(lang: String) {
        val clean = when (lang) {
            "auto", "en-US", "id-ID" -> lang
            else -> "id-ID"
        }
        ctx.ds.edit { it[K.VOICE_LANG] = clean }
    }

    // ---- soundboard (penyimpanan file audio lokal + upload ke PC)
    suspend fun importSoundUri(uri: Uri): Result<ImportedSound> = withContext(Dispatchers.IO) {
        runCatching {
            val cr = ctx.contentResolver
            var displayName = "sound.mp3"
            cr.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) c.getString(idx)?.takeIf { it.isNotBlank() }?.let { displayName = it }
                }
            }
            val dot = displayName.lastIndexOf('.')
            val rawExt = if (dot > 0 && dot < displayName.length - 1) displayName.substring(dot + 1) else null
            val mimeExt = cr.getType(uri)?.substringAfterLast('/')?.substringBefore(';')
            val ext = cleanExt(rawExt ?: mimeExt)
            val bytes = cr.openInputStream(uri)?.use { it.readBytes() }
                ?: error("Cannot read sound file")
            if (bytes.isEmpty()) error("Sound file is empty")
            if (bytes.size > MAX_SOUND_BYTES) error("Maximum file size is 4 MB")

            val id = "snd_" + UUID.randomUUID().toString().replace("-", "").take(12)
            File(soundsDir(), "$id.$ext").writeBytes(bytes)
            val cleanName = if (dot > 0) displayName.substring(0, dot) else displayName
            ImportedSound(id, cleanName.take(36).ifBlank { "Sound" }, ext)
        }
    }

    fun readSoundBase64(id: String): Pair<String, String>? {
        val cid = cleanSoundId(id)
        if (cid.isEmpty()) return null
        val f = soundsDir().listFiles()?.firstOrNull { it.nameWithoutExtension == cid } ?: return null
        return runCatching {
            val bytes = f.readBytes()
            if (bytes.isEmpty() || bytes.size > MAX_SOUND_BYTES) return null
            cleanExt(f.extension) to Base64.encodeToString(bytes, Base64.NO_WRAP)
        }.getOrNull()
    }

    fun hasSoundFile(id: String): Boolean {
        val cid = cleanSoundId(id)
        if (cid.isEmpty()) return false
        return soundsDir().listFiles()?.any { it.nameWithoutExtension == cid } == true
    }

    private suspend fun cleanupUnusedSounds(macros: List<Macro>) = withContext(Dispatchers.IO) {
        val used = macros.flatMap { it.steps }
            .filter { it.kind == "sound" }
            .map { cleanSoundId(it.v) }
            .filter { it.isNotEmpty() }
            .toSet()
        runCatching {
            soundsDir().listFiles()?.forEach { f ->
                if (f.nameWithoutExtension !in used) f.delete()
            }
        }
    }

    // ---- backup & restore (semua aplikasi, macro, hotkey, trackpad, & file suara soundboard)
    suspend fun exportBackupJson(): String = withContext(Dispatchers.IO) {
        val prefs = ctx.ds.data.first()
        val appList = objs(prefs[K.APPS])
        val hotkeyList = objs(prefs[K.HOTKEYS])
        val macroList = objs(prefs[K.MACROS])
        val sens = prefs[K.SENS] ?: 1.4f
        val natural = prefs[K.NATURAL] ?: true
        val gyroSens = (prefs[K.GYRO_SENS] ?: 1.2f).coerceIn(0.4f, 3.0f)
        val gyroHold = prefs[K.GYRO_HOLD] ?: true
        val mode = StreamMode.fromKey(prefs[K.STREAM_MODE])
        val scrCodec = if (prefs[K.SCREEN_CODEC] == "jpeg") "jpeg" else "auto"
        val vLang = prefs[K.VOICE_LANG] ?: "id-ID"
        val extRes = (prefs[K.EXT_RES_IDX] ?: 0).coerceIn(0, 4)
        val extSide = prefs[K.EXT_SIDE] ?: "right"
        val extTouchMode = prefs[K.EXT_TOUCH_MODE]?.coerceIn(0, 2)
            ?: if (prefs[K.EXT_DIRECT] ?: true) 1 else 0
        val gpPreset = (prefs[K.GP_PRESET] ?: 0).coerceIn(0, 2)
        val gpCamSens = (prefs[K.GP_CAM_SENS] ?: 1).coerceIn(0, 2)
        val gpInvertY = prefs[K.GP_INVERT_Y] ?: false
        val gpRumble = prefs[K.GP_RUMBLE] ?: true
        val gpKbRmb = prefs[K.GP_KB_RMB] ?: true
        val micGain = (prefs[K.MIC_GAIN] ?: 1.0f).coerceIn(0.5f, 2.5f)
        val micGate = prefs[K.MIC_GATE] ?: true
        val micPtt = prefs[K.MIC_PTT] ?: false
        val micAutoDef = prefs[K.MIC_AUTO_DEF] ?: true
        val micSound = prefs[K.MIC_SOUND] ?: true
        val wc1080p = prefs[K.WC_1080P] ?: true
        val wcFront = prefs[K.WC_FRONT] ?: false
        val wcMirror = prefs[K.WC_MIRROR] ?: false

        val soundIds = LinkedHashSet<String>()
        for (m in macroList) {
            val st = m.optJSONArray("steps") ?: continue
            for (i in 0 until st.length()) {
                val s = st.optJSONObject(i) ?: continue
                if (s.optString("k") == "sound") {
                    val cid = cleanSoundId(s.optString("v"))
                    if (cid.isNotEmpty()) soundIds.add(cid)
                }
            }
        }
        val soundsArr = JSONArray()
        for (sid in soundIds) {
            val pair = readSoundBase64(sid) ?: continue
            soundsArr.put(JSONObject().put("id", sid).put("ext", pair.first).put("data", pair.second))
        }

        JSONObject()
            .put("format", "alldeck-backup")
            .put("version", 25)
            .put("exportedAt", System.currentTimeMillis())
            .put("apps", JSONArray(appList))
            .put("hotkeys", JSONArray(hotkeyList))
            .put("macros", JSONArray(macroList))
            .put(
                "pad",
                JSONObject()
                    .put("sens", sens.toDouble())
                    .put("natural", natural)
                    .put("gyroSens", gyroSens.toDouble())
                    .put("gyroHold", gyroHold)
                    .put("voiceLang", vLang),
            )
            .put("streamMode", mode.key)
            .put("screenCodec", scrCodec)
            .put(
                "extDisplay",
                JSONObject()
                    .put("resIdx", extRes)
                    .put("side", extSide)
                    .put("touchMode", extTouchMode)
                    .put("directTouch", extTouchMode == 1),
            )
            .put(
                "gamepad",
                JSONObject()
                    .put("preset", gpPreset)
                    .put("camSens", gpCamSens)
                    .put("invertY", gpInvertY)
                    .put("rumble", gpRumble)
                    .put("kbRmb", gpKbRmb),
            )
            .put(
                "mic",
                JSONObject()
                    .put("gain", micGain.toDouble())
                    .put("noiseGate", micGate)
                    .put("ptt", micPtt)
                    .put("autoDefault", micAutoDef)
                    .put("soundToMic", micSound),
            )
            .put(
                "webcam",
                JSONObject()
                    .put("use1080p", wc1080p)
                    .put("frontCamera", wcFront)
                    .put("mirror", wcMirror),
            )
            .put("sounds", soundsArr)
            .toString(2)
    }

    suspend fun importBackupJson(raw: String): Result<RestoreSummary> = withContext(Dispatchers.IO) {
        runCatching {
            val o = JSONObject(raw)
            val fmt = o.optString("format")
            val validFmt = fmt == "alldeck-backup" || fmt == "pcremote-backup" ||
                o.has("apps") || o.has("macros") || o.has("hotkeys")
            if (!validFmt) error("Unrecognized backup file format")

            val newApps = o.optJSONArray("apps")?.let { a ->
                (0 until a.length()).mapNotNull { i ->
                    val x = a.optJSONObject(i) ?: return@mapNotNull null
                    val id = x.optString("id")
                    val name = x.optString("name")
                    if (id.isBlank() || name.isBlank()) null else AppItem(id, name, x.optString("icon"), x.optString("folder"))
                }
            }
            val newHotkeys = o.optJSONArray("hotkeys")?.let { a ->
                (0 until a.length()).mapNotNull { i ->
                    val x = a.optJSONObject(i) ?: return@mapNotNull null
                    val key = x.optString("key")
                    if (key.isBlank()) null
                    else Hotkey(x.optString("label").ifBlank { key }, strList(x.optJSONArray("mods")), key)
                }
            }
            val newMacros = o.optJSONArray("macros")?.let { a ->
                (0 until a.length()).mapNotNull { i ->
                    val x = a.optJSONObject(i) ?: return@mapNotNull null
                    val st = x.optJSONArray("steps")
                    val steps = if (st == null) emptyList() else (0 until st.length()).mapNotNull { j ->
                        st.optJSONObject(j)?.toStep()
                    }
                    if (steps.isEmpty()) null
                    else Macro(
                        id = x.optString("id").ifBlank { UUID.randomUUID().toString() },
                        name = x.optString("name").ifBlank { "Macro" },
                        steps = steps,
                        folder = x.optString("folder"),
                        repeat = normRepeat(x.optInt("repeat", 1)),
                        stepDelayMs = x.optInt("stepDelayMs", 100).coerceIn(0, 20000),
                    )
                }
            }

            var soundCount = 0
            o.optJSONArray("sounds")?.let { arr ->
                val dir = soundsDir()
                for (i in 0 until arr.length()) {
                    val s = arr.optJSONObject(i) ?: continue
                    val cid = cleanSoundId(s.optString("id"))
                    val ext = cleanExt(s.optString("ext"))
                    val data = s.optString("data")
                    if (cid.isEmpty() || data.isBlank()) continue
                    val bytes = runCatching { Base64.decode(data, Base64.DEFAULT) }.getOrNull() ?: continue
                    if (bytes.isEmpty() || bytes.size > MAX_SOUND_BYTES) continue
                    dir.listFiles()?.filter { it.nameWithoutExtension == cid }?.forEach { it.delete() }
                    File(dir, "$cid.$ext").writeBytes(bytes)
                    soundCount++
                }
            }

            if (newApps != null) setApps(newApps)
            if (newHotkeys != null) setHotkeys(newHotkeys)
            if (newMacros != null) setMacros(newMacros)
            o.optJSONObject("pad")?.let { p ->
                val sens = p.optDouble("sens", 1.4).toFloat().coerceIn(0.5f, 3.5f)
                val nat = p.optBoolean("natural", true)
                setPad(sens, nat)
                if (p.has("gyroSens") || p.has("gyroHold")) {
                    val gs = p.optDouble("gyroSens", 1.2).toFloat().coerceIn(0.4f, 3.0f)
                    val gh = p.optBoolean("gyroHold", true)
                    setGyro(gs, gh)
                }
                if (p.has("voiceLang")) {
                    setVoiceLang(p.optString("voiceLang", "id-ID"))
                }
            }
            if (o.has("streamMode")) {
                setStreamMode(StreamMode.fromKey(o.optString("streamMode")))
            }
            if (o.has("screenCodec")) {
                setScreenCodec(o.optString("screenCodec", "auto"))
            }
            o.optJSONObject("extDisplay")?.let { ed ->
                val tm = if (ed.has("touchMode")) {
                    ed.optInt("touchMode", 1).coerceIn(0, 2)
                } else {
                    if (ed.optBoolean("directTouch", true)) 1 else 0
                }
                setExtDisplayPrefs(
                    resIdx = ed.optInt("resIdx", 0),
                    side = ed.optString("side", "right"),
                    touchMode = tm,
                )
            }
            o.optJSONObject("gamepad")?.let { gp ->
                setGamepadPrefs(
                    preset = gp.optInt("preset", 0),
                    camSens = gp.optInt("camSens", 1),
                    invertY = gp.optBoolean("invertY", false),
                    rumble = gp.optBoolean("rumble", true),
                    kbRmb = gp.optBoolean("kbRmb", true),
                )
            }
            o.optJSONObject("mic")?.let { mc ->
                setMicPrefs(
                    gain = mc.optDouble("gain", 1.0).toFloat(),
                    noiseGate = mc.optBoolean("noiseGate", true),
                    ptt = mc.optBoolean("ptt", false),
                    autoDefault = mc.optBoolean("autoDefault", true),
                    soundToMic = mc.optBoolean("soundToMic", true),
                )
            }
            o.optJSONObject("webcam")?.let { wc ->
                setWebcamPrefs(
                    use1080p = wc.optBoolean("use1080p", true),
                    frontCamera = wc.optBoolean("frontCamera", false),
                    mirror = wc.optBoolean("mirror", false),
                )
            }

            RestoreSummary(
                apps = newApps?.size ?: 0,
                macros = newMacros?.size ?: 0,
                hotkeys = newHotkeys?.size ?: 0,
                sounds = soundCount,
            )
        }
    }
}
