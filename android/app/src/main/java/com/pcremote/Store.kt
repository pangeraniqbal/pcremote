package com.pcremote

import android.content.Context
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONArray
import org.json.JSONObject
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

private fun JSONObject.toStep() = Step(
    kind = optString("k"), v = optString("v"), name = optString("name"),
    mods = strList(optJSONArray("mods")), key = optString("key"), ms = optInt("ms", 1000),
)

/** Semua yang harus bertahan: sesi pairing (token), daftar aplikasi, macro, hotkey, pengaturan pad. */
class Store(private val ctx: Context) {
    private object K {
        val DEVICE = stringPreferencesKey("device_id")
        val SAVED = stringPreferencesKey("saved")
        val LAST_HOST = stringPreferencesKey("last_host")
        val APPS = stringPreferencesKey("apps")
        val HOTKEYS = stringPreferencesKey("hotkeys")
        val MACROS = stringPreferencesKey("macros")
        val SENS = floatPreferencesKey("pad_sens")
        val NATURAL = booleanPreferencesKey("pad_natural")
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
    val apps: Flow<List<AppItem>> = ctx.ds.data.map { p ->
        objs(p[K.APPS]).map { AppItem(it.optString("id"), it.optString("name"), it.optString("icon")) }
    }

    suspend fun setApps(l: List<AppItem>) {
        ctx.ds.edit { p ->
            p[K.APPS] = JSONArray(l.map { JSONObject().put("id", it.id).put("name", it.name).put("icon", it.icon) }).toString()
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
    val macros: Flow<List<Macro>> = ctx.ds.data.map { p ->
        objs(p[K.MACROS]).map { o ->
            val st = o.optJSONArray("steps")
            Macro(
                id = o.optString("id"),
                name = o.optString("name"),
                steps = if (st == null) emptyList() else (0 until st.length()).map { st.getJSONObject(it).toStep() },
                folder = o.optString("folder"),
                repeat = o.optInt("repeat", 1).coerceIn(1, 50),
            )
        }
    }

    suspend fun setMacros(l: List<Macro>) {
        ctx.ds.edit { p ->
            p[K.MACROS] = JSONArray(l.map {
                JSONObject()
                    .put("id", it.id)
                    .put("name", it.name)
                    .put("folder", it.folder)
                    .put("repeat", it.repeat)
                    .put("steps", JSONArray(it.steps.map { s -> s.toJson() }))
            }).toString()
        }
    }

    // ---- trackpad
    val padSens: Flow<Float> = ctx.ds.data.map { it[K.SENS] ?: 1.4f }
    val padNatural: Flow<Boolean> = ctx.ds.data.map { it[K.NATURAL] ?: true }
    suspend fun setPad(sens: Float, natural: Boolean) {
        ctx.ds.edit { it[K.SENS] = sens; it[K.NATURAL] = natural }
    }
}
