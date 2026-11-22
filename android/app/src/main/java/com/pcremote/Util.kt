package com.pcremote

val SPECIAL_KEYS = listOf(
    "F1", "F2", "F3", "F4", "F5", "F6", "F7", "F8", "F9", "F10", "F11", "F12",
    "Enter", "Esc", "Tab", "Space", "Backspace", "Delete", "Insert",
    "Home", "End", "PageUp", "PageDown", "Left", "Right", "Up", "Down", "PrintScreen",
)

private val MOD_ORDER = listOf("ctrl", "alt", "shift", "win")

fun sortMods(m: List<String>): List<String> = MOD_ORDER.filter { it in m }

/** Huruf/angka/simbol tunggal atau nama khusus (F5, Enter, ...) -> bentuk baku; selain itu null. */
fun canonicalKey(k: String): String? {
    val t = k.trim()
    if (t.isEmpty()) return null
    SPECIAL_KEYS.firstOrNull { it.equals(t, ignoreCase = true) }?.let { return it }
    if (t.length == 1) {
        val c = t[0]
        if (c.isLetter()) return t.uppercase()
        if (!c.isISOControl() && !c.isWhitespace()) return t
    }
    return null
}

fun comboText(mods: List<String>, key: String): String =
    (sortMods(mods).map { it.replaceFirstChar { c -> c.uppercase() } } + key).joinToString("+")

fun fmtTime(sec: Double): String {
    val t = sec.toInt().coerceAtLeast(0)
    return if (t >= 3600) "%d:%02d:%02d".format(t / 3600, (t % 3600) / 60, t % 60)
    else "%d:%02d".format(t / 60, t % 60)
}
