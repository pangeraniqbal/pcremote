package com.pcremote

sealed interface Conn {
    data object Boot : Conn
    data object Connecting : Conn
    data object Online : Conn
    data object Lost : Conn
    data class Unpaired(val reason: String?) : Conn
}

data class MediaInfo(
    val active: Boolean = false,
    val title: String = "",
    val artist: String = "",
    val app: String = "",
    val playing: Boolean = false,
    val pos: Double = 0.0,
    val dur: Double = 0.0,
    val canSeek: Boolean = false,
    val at: Long = 0L,            // SystemClock.elapsedRealtime() saat pesan diterima
)

data class AudioInfo(val vol: Int = 0, val muted: Boolean = false, val mic: String = "none")
data class SysInfo(val wifi: String = "", val bt: String = "", val brightness: Int = -1, val loaded: Boolean = false)
data class ActiveAppInfo(val proc: String = "", val title: String = "")
data class MixerItem(val pid: Int, val name: String, val vol: Int, val muted: Boolean)
data class AppItem(val id: String, val name: String)
data class Hotkey(val label: String, val mods: List<String>, val key: String)
data class Step(
    val kind: String,                       // launch | url | key | text | delay
    val v: String = "",
    val name: String = "",
    val mods: List<String> = emptyList(),
    val key: String = "",
    val ms: Int = 1000,
)
data class Macro(val id: String, val name: String, val steps: List<Step>)
data class Saved(
    val serverId: String,
    val name: String,
    val host: String,
    val port: Int,
    val token: String,
    val fp: String,
)
data class Found(val id: String, val name: String, val host: String, val port: Int)

sealed interface Open {
    data class Ok(val token: String, val serverId: String, val name: String) : Open
    data class Denied(val reason: String, val retry: Int) : Open
    data class Fail(val msg: String = "") : Open
    data object BadCert : Open
}

sealed interface PairResult {
    data object Ok : PairResult
    data class Err(val msg: String) : PairResult
}
