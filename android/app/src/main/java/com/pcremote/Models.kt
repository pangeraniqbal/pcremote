package com.pcremote

sealed interface Conn {
    data object Boot : Conn
    data object Connecting : Conn
    data object Online : Conn
    data object Lost : Conn
    data class Unpaired(val reason: String?) : Conn
}

data class MediaSessionItem(
    val id: String,
    val app: String,
    val title: String = "",
    val playing: Boolean = false,
)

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
    val sessionId: String = "",
    val artId: String = "",
    val artB64: String = "",
    val sessions: List<MediaSessionItem> = emptyList(),
)

data class AudioOutputItem(
    val id: String,
    val name: String,
    val active: Boolean = false,
)

data class OpenWindowItem(
    val proc: String,
    val title: String = "",
)

data class LiveWindowItem(
    val hwnd: Long,
    val proc: String,
    val title: String,
    val iconKey: String = "",
    val icon: String = "",
    val minimized: Boolean = false,
    val active: Boolean = false,
)

data class AudioInfo(val vol: Int = 0, val muted: Boolean = false, val mic: String = "none")
data class SysInfo(
    val wifi: String = "",
    val bt: String = "",
    val brightness: Int = -1,
    val timerAction: String = "",
    val timerSec: Int = 0,
    val timerAt: Long = 0L,
    val loaded: Boolean = false,
)
data class ActiveAppInfo(val proc: String = "", val title: String = "")
data class MixerItem(
    val pid: Int,
    val name: String,
    val vol: Int,
    val muted: Boolean,
    val dev: String = "",
    val devId: String = "",
)
data class AppItem(val id: String, val name: String, val icon: String = "", val folder: String = "")
data class Hotkey(val label: String, val mods: List<String>, val key: String)
data class Step(
    val kind: String,                       // launch|url|cmd|key|text|sys|sound|delay|mouse|window|wait|audio|clipboard|template|key_hold|file|macro|http
    val v: String = "",
    val name: String = "",
    val mods: List<String> = emptyList(),
    val key: String = "",
    val ms: Int = 1000,
    val opt: String = "",
    val x: Int = 0,
    val y: Int = 0,
    val x2: Int = 0,
    val y2: Int = 0,
)
data class Macro(
    val id: String,
    val name: String,
    val steps: List<Step>,
    val folder: String = "",
    val repeat: Int = 1,                    // 0 = loop terus (∞) sampai Stop, 1..99 = jumlah pengulangan
    val stepDelayMs: Int = 100,             // jeda antar-langkah (0..20000 ms)
)
data class MacroProgress(
    val running: Boolean = false,
    val id: String = "",
    val name: String = "",
    val step: Int = 0,
    val totalSteps: Int = 0,
    val loop: Int = 1,
    val totalLoops: Int = 1,
    val label: String = "",
)
data class SoundProgress(
    val playing: Boolean = false,
    val id: String = "",
    val name: String = "",
    val durMs: Int = 0,
    val startedAt: Long = 0L,
)
data class DriversStatus(
    val vigem: Boolean = false,
    val vdd: Boolean = false,
    val vbcable: Boolean = false,
    val vcam: Boolean = false,
    val extActive: Boolean = false,
    val monitors: Int = 1,
    val gamepadActive: Boolean = false,
    val gamepadMode: String = "",
    val micActive: Boolean = false,
    val soundToMic: Boolean = false,
    val webcamActive: Boolean = false,
    val loaded: Boolean = false,
)
data class WebcamStatus(
    val active: Boolean = false,
    val available: Boolean = false,
    val codec: String = "",
    val width: Int = 0,
    val height: Int = 0,
    val fps: Int = 0,
    val err: String = "",
)
data class PhoneMicStatus(
    val active: Boolean = false,
    val mode: String = "",
    val vbcable: Boolean = false,
    val soundToMic: Boolean = false,
    val autoDefault: Boolean = true,
    val err: String = "",
)
data class GamepadStatus(
    val active: Boolean = false,
    val mode: String = "",        // "xbox" | "kb" | ""
    val slot: Int = -1,           // XInput slot 0..3 (-1 bila belum terverifikasi / mode KB)
    val warn: String = "",
)
data class ExtDisplayInfo(
    val active: Boolean = false,
    val width: Int = 0,
    val height: Int = 0,
    val side: String = "right",
    val portrait: Boolean = false,
    val byUs: Boolean = false,
    val vdd: Boolean = false,
    val monitors: Int = 1,
    val err: String = "",
)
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
    data class Ok(
        val token: String,
        val serverId: String,
        val name: String,
        val udpSid: Int = 0,
        val udpKey: String = "",
        val ver: String = "",
    ) : Open
    data class Denied(val reason: String, val retry: Int) : Open
    data class Fail(val msg: String = "") : Open
    data object BadCert : Open
}

sealed interface PairResult {
    data object Ok : PairResult
    data class Err(val msg: String) : PairResult
}

data class SnapResponse(
    val ok: Boolean,
    val action: String = "",
    val text: String = "",
    val path: String = "",
    val err: String = "",
)

data class HandoffSendResponse(
    val ok: Boolean,
    val msg: String = "",
    val err: String = "",
)

data class HandoffFileResponse(
    val ok: Boolean,
    val path: String = "",
    val text: String = "",
    val msg: String = "",
    val err: String = "",
)

data class HandoffIncoming(
    val kind: String,        // "url" | "text" | "image" | "empty"
    val url: String = "",
    val title: String = "",
    val text: String = "",
    val imageB64: String = "",
    val tsSec: Int = 0,
    val source: String = "",
)

data class PeekWindowItem(
    val hwnd: Long,
    val proc: String,
    val title: String,
    val width: Int = 0,
    val height: Int = 0,
    val minimized: Boolean = false,
    val active: Boolean = false,
)

data class ScreenTargetState(
    val kind: String = "full",   // "full" | "window" | "crop"
    val hwnd: Long = 0L,
    val title: String = "",
    val proc: String = "",
    val x: Float = 0f,
    val y: Float = 0f,
    val w: Float = 1f,
    val h: Float = 1f,
    val minimized: Boolean = false,
) {
    val isWindow: Boolean get() = kind == "window" && hwnd != 0L
    val isCrop: Boolean get() = kind == "crop" && (w < 0.99f || h < 0.99f)
    val isActive: Boolean get() = isWindow || isCrop
}

/**
 * Profil kelancaran streaming layar & audio (v19.0):
 * - AUTO: mengukur jitter jaringan nyata & memilih profil optimal otomatis (cepat naik, lambat turun).
 * - SMOOTH: buffer besar — mengorbankan sedikit realtime demi 60fps & audio bebas putus di Wi-Fi padat.
 * - BALANCED: seimbang antara responsivitas dan ketahanan jitter.
 * - REALTIME: latensi serendah mungkin — ideal untuk Wi-Fi 5 GHz sepi atau koneksi kabel USB/ADB.
 */
enum class StreamMode(val key: String, val label: String) {
    AUTO("auto", "Auto"),
    SMOOTH("smooth", "Smooth"),
    BALANCED("balanced", "Balanced"),
    REALTIME("realtime", "Realtime");

    companion object {
        fun fromKey(raw: String?): StreamMode =
            entries.firstOrNull { it.key.equals(raw, ignoreCase = true) } ?: AUTO
    }
}
