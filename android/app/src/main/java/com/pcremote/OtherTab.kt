package com.pcremote

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.HourglassEmpty
import androidx.compose.material.icons.filled.Http
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Mouse
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SpeakerGroup
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID

// ============================================================ Volume Mixer Aplikasi & Output Audio V2 (Bottom Sheet)
@Composable
fun AppMixerDialog(onDismiss: () -> Unit) {
    val c = Core.conn
    val st by c.state.collectAsStateWithLifecycle()
    val items by c.mixer.collectAsStateWithLifecycle()
    val outputs by c.audioOutputs.collectAsStateWithLifecycle()
    val landscape = isLandscape()

    LaunchedEffect(st) {
        if (st is Conn.Online) {
            c.watchMixer(true)
            c.requestAudioOutputs()
        }
    }
    DisposableEffect(Unit) {
        onDispose { c.watchMixer(false) }
    }

    V2BottomSheet(onDismiss = onDismiss, scrollable = false) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("App Volume", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            if (outputs.size > 1) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    V2SectionLabel("PC Output Device")
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        outputs.forEach { dev ->
                            Pill(dev.name, dev.active, compact = true, unselectedBg = Surf) {
                                if (!dev.active) {
                                    c.setAudioOutput(dev.id)
                                    Core.toasts.tryEmit("Output: ${dev.name}")
                                }
                            }
                        }
                    }
                }
            }
            if (items.isEmpty()) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Surf)
                        .padding(horizontal = 16.dp, vertical = 22.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("No apps are currently playing audio.", color = Muted, fontSize = 13.5.sp)
                }
            } else {
                val nameCounts = remember(items) { items.groupingBy { it.name }.eachCount() }
                LazyColumn(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(
                        items = items,
                        key = { if ((nameCounts[it.name] ?: 0) > 1) "${it.name}_${it.devId}" else it.name },
                    ) { m ->
                        MixerRow(m, narrow = landscape)
                    }
                }
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Accent)
                    .clickable(onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Text("Done", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun MixerRow(m: MixerItem, modifier: Modifier = Modifier, narrow: Boolean = false) {
    val c = Core.conn
    val hf = LocalHapticFeedback.current
    var local by remember { mutableStateOf<Float?>(null) }
    var last by remember { mutableLongStateOf(0L) }
    var holdUntil by remember { mutableLongStateOf(0L) }
    var localMute by remember { mutableStateOf<Boolean?>(null) }
    var muteHoldUntil by remember { mutableLongStateOf(0L) }
    val now = android.os.SystemClock.elapsedRealtime()
    val shown = if (local != null && (now < holdUntil || holdUntil == 0L)) local!! else m.vol.toFloat()
    val shownMuted = if (localMute != null && now < muteHoldUntil) localMute!! else m.muted

    LaunchedEffect(holdUntil) {
        if (holdUntil > 0L) {
            val wait = (holdUntil - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            if (wait > 0L) delay(wait)
            local = null
            holdUntil = 0L
        }
    }
    LaunchedEffect(muteHoldUntil) {
        if (muteHoldUntil > 0L) {
            val wait = (muteHoldUntil - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            if (wait > 0L) delay(wait)
            localMute = null
            muteHoldUntil = 0L
        }
    }

    Column(
        modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Surf)
            .padding(horizontal = 14.dp, vertical = if (narrow) 8.dp else 11.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(m.name, color = Ink, fontWeight = FontWeight.SemiBold, fontSize = if (narrow) 13.5.sp else 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (m.dev.isNotBlank()) {
                    Text(m.dev, color = Muted, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            IconButton(
                onClick = {
                    val nextMute = !shownMuted
                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    localMute = nextMute
                    muteHoldUntil = android.os.SystemClock.elapsedRealtime() + 450L
                    c.mixerSet(m, mute = nextMute)
                },
                modifier = Modifier.size(34.dp),
            ) {
                Icon(if (shownMuted) Icons.Default.VolumeOff else Icons.Default.VolumeUp, null, tint = if (shownMuted) Danger else Ink, modifier = Modifier.size(20.dp))
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            CleanSlider(
                value = shown,
                onValueChange = {
                    local = it
                    holdUntil = 0L
                    val t = android.os.SystemClock.elapsedRealtime()
                    if (t - last > 50) { last = t; c.mixerSet(m, vol = it.toInt()) }
                },
                onValueChangeFinished = {
                    local?.let { c.mixerSet(m, vol = it.toInt()) }
                    holdUntil = android.os.SystemClock.elapsedRealtime() + 450L
                },
                valueRange = 0f..100f,
                modifier = Modifier.weight(1f),
            )
            Text("${shown.toInt()}%", color = Muted, fontSize = 13.sp, fontWeight = FontWeight.Medium, modifier = Modifier.width(38.dp))
        }
    }
}

// ============================================================ Macro Editor V2 (18 Step Types + Cursor Drag/Slide)
private val SYS_ACTIONS = listOf(
    "playpause" to "Play / Pause Media",
    "next" to "Next Track",
    "prev" to "Previous Track",
    "media_stop" to "Stop Media",
    "mute" to "Mute / Unmute PC Audio",
    "mic_toggle" to "Mute / Unmute PC Mic",
    "vol_set" to "Set PC Volume (%)",
    "bright_set" to "Set Screen Brightness (%)",
    "win_switch" to "Switch Window (Alt+Tab)",
    "close_win" to "Close Active Window (Alt+F4)",
    "desktop" to "Show Desktop",
    "screenshot" to "Screenshot (Win+PrtSc)",
    "snip" to "Screen Snip (Win+Shift+S)",
    "wifi_toggle" to "Toggle PC Wi-Fi",
    "bt_toggle" to "Toggle PC Bluetooth",
    "power_saver" to "Power Plan: Battery Saver",
    "power_balanced" to "Power Plan: Balanced",
    "power_high" to "Power Plan: High Performance",
    "lock" to "Lock PC Screen",
    "sleep" to "Sleep PC",
    "restart" to "Restart PC",
    "shutdown" to "Shutdown PC",
)

private val MOUSE_ACTIONS = listOf(
    "click" to "Left Click",
    "dclick" to "Double Click",
    "rclick" to "Right Click",
    "mclick" to "Middle Click",
    "drag" to "Drag / Slide (Hold Left Click)",
    "move" to "Move Cursor Only",
    "down" to "Hold Left Click",
    "up" to "Release Left Click",
    "scroll" to "Mouse Scroll",
)

private val WINDOW_ACTIONS = listOf(
    "focus" to "Focus Window",
    "maximize" to "Maximize Window",
    "minimize" to "Minimize Window",
    "snap_left" to "Snap Window Left",
    "snap_right" to "Snap Window Right",
    "close" to "Close Window",
    "kill" to "Force Close App",
)

private val WAIT_ACTIONS = listOf(
    "win_open" to "Wait for App to Open",
    "win_close" to "Wait for App to Close",
    "sound_done" to "Wait for Sound to Finish",
)

private val AUDIO_ACTIONS = listOf(
    "output" to "Switch PC Audio Output",
    "app_vol" to "Set App Volume (%)",
    "app_mute" to "Mute App",
    "app_unmute" to "Unmute App",
    "vol_up" to "Volume Up (+%)",
    "vol_down" to "Volume Down (-%)",
)

private val CLIPBOARD_ACTIONS = listOf(
    "paste" to "Instant Paste (Ctrl+V)",
    "paste_keep" to "Paste & Restore Clipboard",
    "copy" to "Copy to PC Clipboard",
)

private val FILE_ACTIONS = listOf(
    "open" to "Open File / Folder",
    "folder" to "Open Folder in Explorer",
    "ps_hidden" to "PowerShell (Hidden)",
    "ps_visible" to "PowerShell (Visible Terminal)",
)

private val TEMPLATE_VARS = listOf(
    "{date}" to "Date",
    "{time}" to "Time",
    "{day}" to "Day",
    "{clipboard}" to "Clipboard",
    "{enter}" to "Enter",
    "{tab}" to "Tab",
)

private val QUICK_FOLDERS = listOf("Soundboard", "Work", "Coding", "Media", "Gaming")

private data class StepCatalogItem(
    val title: String,
    val desc: String,
    val icon: ImageVector,
    val create: () -> Step,
)

private val STEP_CATALOG: List<Pair<String, List<StepCatalogItem>>> = listOf(
    "Basic" to listOf(
        StepCatalogItem("App", "Launch an app from PC Start Menu", Icons.Default.Apps) { Step("launch") },
        StepCatalogItem("URL / Website", "Open a URL in default browser", Icons.Default.OpenInNew) { Step("url", v = "https://") },
        StepCatalogItem("Hotkey", "Press a keyboard shortcut combo", Icons.Default.Keyboard) { Step("key", mods = listOf("ctrl")) },
        StepCatalogItem("Text", "Type text automatically (+ optional Enter)", Icons.Default.Edit) { Step("text") },
        StepCatalogItem("Sound", "Play a soundboard audio clip on PC", Icons.Default.VolumeUp) { Step("sound", ms = 100) },
        StepCatalogItem("Delay", "Wait milliseconds before next step", Icons.Default.Timer) { Step("delay", ms = 1000) },
    ),
    "Input & Screen" to listOf(
        StepCatalogItem("Mouse Action", "Click, drag/slide, move cursor, or scroll", Icons.Default.Mouse) { Step("mouse", opt = "click", x = 500, y = 500, x2 = 700, y2 = 500, ms = 400) },
        StepCatalogItem("Hold Key", "Hold a key for X ms then release", Icons.Default.TouchApp) { Step("key_hold", key = "Space", ms = 500) },
        StepCatalogItem("Clipboard", "Copy or instant-paste text via Ctrl+V", Icons.Default.ContentPaste) { Step("clipboard", opt = "paste") },
        StepCatalogItem("Dynamic Text", "Text with date, time, or clipboard variables", Icons.Default.Code) { Step("template", opt = "type") },
    ),
    "Windows & Audio" to listOf(
        StepCatalogItem("System / Media", "Volume, brightness, Wi-Fi, screenshot, power", Icons.Default.Settings) { Step("sys", v = "playpause", ms = 50) },
        StepCatalogItem("Window & App", "Focus, snap left/right, minimize, close app", Icons.Default.DesktopWindows) { Step("window", opt = "focus") },
        StepCatalogItem("Audio & Output", "Switch output device & per-app volume", Icons.Default.SpeakerGroup) { Step("audio", opt = "output", ms = 50) },
        StepCatalogItem("File / PowerShell", "Open file/folder or run PowerShell script", Icons.Default.FolderOpen) { Step("file", opt = "open") },
        StepCatalogItem("CMD Command", "Run a Command Prompt command silently", Icons.Default.Terminal) { Step("cmd") },
    ),
    "Advanced Automation" to listOf(
        StepCatalogItem("Wait Condition", "Wait for app open/close or sound finish", Icons.Default.HourglassEmpty) { Step("wait", opt = "win_open", ms = 15000) },
        StepCatalogItem("Run Macro", "Chain another saved macro (sub-macro)", Icons.Default.AccountTree) { Step("macro") },
        StepCatalogItem("HTTP / Webhook", "Send GET/POST request (Smart Home / OBS)", Icons.Default.Http) { Step("http", opt = "GET", v = "https://") },
    ),
)

private fun normalizeUrl(raw: String): String {
    val t = raw.trim()
    if (t.isEmpty()) return ""
    return if (t.startsWith("http://", ignoreCase = true) || t.startsWith("https://", ignoreCase = true)) t else "https://$t"
}

private fun validStep(s: Step): Boolean = when (s.kind) {
    "launch" -> s.v.isNotBlank()
    "url", "http" -> {
        val u = s.v.trim()
        u.isNotEmpty() && u != "http://" && u != "https://"
    }
    "text", "clipboard", "template", "cmd", "file" -> s.v.isNotBlank()
    "key", "key_hold" -> canonicalKey(s.key) != null
    "sys" -> SYS_ACTIONS.any { it.first == s.v }
    "sound" -> s.v.isNotBlank()
    "delay" -> true
    "mouse" -> s.opt.isNotBlank()
    "window" -> s.opt != "kill" || s.v.isNotBlank()
    "wait" -> s.opt == "sound_done" || s.v.isNotBlank()
    "audio" -> when (s.opt) {
        "vol_up", "vol_down" -> true
        else -> s.v.isNotBlank()
    }
    "macro" -> s.v.isNotBlank()
    else -> false
}

private fun stepLabel(s: Step): String = when (s.kind) {
    "launch" -> "Open " + s.name.ifBlank { "app" }
    "url" -> "Open " + s.v.take(26)
    "text" -> if (s.key == "enter") "Type text + Enter" else "Type text"
    "key" -> "Hotkey " + comboText(s.mods, s.key)
    "key_hold" -> "Hold ${comboText(s.mods, s.key)} (${s.ms} ms)"
    "cmd" -> "CMD: " + s.v.take(26)
    "sys" -> {
        val label = SYS_ACTIONS.firstOrNull { it.first == s.v }?.second ?: s.v
        if (s.v == "vol_set" || s.v == "bright_set") "$label (${s.ms.coerceIn(0, 100)}%)" else label
    }
    "sound" -> "Sound: " + s.name.ifBlank { "pick file" } + if (s.opt == "wait") " (wait)" else ""
    "delay" -> "Delay ${s.ms} ms"
    "mouse" -> {
        val act = MOUSE_ACTIONS.firstOrNull { it.first == s.opt }?.second ?: "Mouse click"
        when {
            s.opt == "drag" -> "Drag (${s.x / 10}%, ${s.y / 10}% → ${s.x2 / 10}%, ${s.y2 / 10}% · ${(if (s.ms <= 0) 400 else s.ms).coerceIn(50, 10000)}ms)"
            s.opt == "scroll" -> "$act (${if (s.ms >= 0) "+${s.ms}" else "${s.ms}"})"
            s.x < 0 -> "$act (current cursor)"
            else -> "$act (${s.x / 10}%, ${s.y / 10}%)"
        }
    }
    "window" -> {
        val act = WINDOW_ACTIONS.firstOrNull { it.first == s.opt }?.second ?: "Window"
        if (s.v.isNotBlank()) "$act · ${s.v}" else "$act (active)"
    }
    "wait" -> {
        val act = WAIT_ACTIONS.firstOrNull { it.first == s.opt }?.second ?: "Wait"
        if (s.opt == "sound_done") act else "$act: ${s.v.ifBlank { "…" }}"
    }
    "audio" -> {
        val act = AUDIO_ACTIONS.firstOrNull { it.first == s.opt }?.second ?: "Audio"
        when (s.opt) {
            "output" -> "Output: " + s.name.ifBlank { s.v.ifBlank { "select" } }
            "app_vol" -> "Vol ${s.v.ifBlank { "app" }} (${s.ms.coerceIn(0, 100)}%)"
            "vol_up" -> "PC Volume +${s.ms.coerceIn(1, 50)}%"
            "vol_down" -> "PC Volume -${s.ms.coerceIn(1, 50)}%"
            else -> "$act · ${s.v.ifBlank { "…" }}"
        }
    }
    "clipboard" -> CLIPBOARD_ACTIONS.firstOrNull { it.first == s.opt }?.second ?: "Clipboard"
    "template" -> if (s.opt == "paste") "Dynamic Text (Paste)" else "Dynamic Text (Type)"
    "file" -> (FILE_ACTIONS.firstOrNull { it.first == s.opt }?.second ?: "File") + if (s.v.isNotBlank()) ": ${s.v.take(18)}" else ""
    "macro" -> "Macro: " + s.name.ifBlank { "select macro" }
    "http" -> "HTTP ${s.opt.ifBlank { "GET" }} · ${s.v.take(20)}"
    else -> "Step"
}

@Composable
fun MacroEditorHost() {
    val cur = Core.editingMacro.value
    fun close() {
        Core.macroEditorOpen.value = false
    }
    key(cur?.id ?: "new_macro") {
        MacroEditorScreen(
            initial = cur,
            onSave = { m ->
                Core.scope.launch { Core.store.upsertMacro(m) }
                Core.toasts.tryEmit("Macro \"${m.name}\" saved")
                close()
            },
            onDismiss = ::close,
        )
    }
}

private data class EditStep(val uid: String = UUID.randomUUID().toString(), val step: Step)

@Composable
private fun MacroEditorScreen(
    initial: Macro?,
    onSave: (Macro) -> Unit,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)

    val scope = rememberCoroutineScope()
    val allMacros by Core.store.macros.collectAsStateWithLifecycle(initialValue = emptyList())
    val audioOutputs by Core.conn.audioOutputs.collectAsStateWithLifecycle()
    val openWindows by Core.conn.openWindows.collectAsStateWithLifecycle()

    // Konversi slider Ulangi (0 = tidak diulang / 1× jalan, 1..50 = ulang 1..50×, 51 = Loop terus ∞)
    fun repeatToSlider(r: Int): Int = when {
        r == 0 -> 51
        r <= 1 -> 0
        else -> (r - 1).coerceIn(1, 50)
    }
    fun sliderToRepeat(s: Int): Int = when {
        s >= 51 -> 0
        s <= 0 -> 1
        else -> (s + 1).coerceIn(2, 51)
    }
    // Konversi slider Step Delay (0..20 = 0..1000 ms per 50 ms; 21..96 = 1.25..20 s per 250 ms)
    fun stepDelayToSlider(ms: Int): Int {
        val c = ms.coerceIn(0, 20000)
        return if (c <= 1000) ((c + 25) / 50).coerceIn(0, 20)
        else (20 + (c - 1000 + 125) / 250).coerceIn(21, 96)
    }
    fun sliderToStepDelay(pos: Int): Int {
        val p = pos.coerceIn(0, 96)
        return if (p <= 20) p * 50 else 1000 + (p - 20) * 250
    }
    fun formatStepDelay(ms: Int): String = when {
        ms <= 0 -> "0 ms"
        ms < 1000 -> "$ms ms"
        ms % 1000 == 0 -> "${ms / 1000} s"
        ms % 100 == 0 -> "${"%.1f".format(java.util.Locale.US, ms / 1000.0)} s"
        else -> "${"%.2f".format(java.util.Locale.US, ms / 1000.0)} s"
    }
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var folder by remember { mutableStateOf(initial?.folder ?: "") }
    var repeatSlider by remember { mutableIntStateOf(repeatToSlider(initial?.repeat ?: 1)) }
    var stepDelayMs by remember { mutableIntStateOf((initial?.stepDelayMs ?: 100).coerceIn(0, 20000)) }
    var stepDelaySlider by remember { mutableIntStateOf(stepDelayToSlider(initial?.stepDelayMs ?: 100)) }
    val steps = remember {
        mutableStateListOf<EditStep>().also { l ->
            initial?.steps?.forEach { l.add(EditStep(step = it)) }
        }
    }
    var showAllTypes by remember { mutableStateOf(false) }
    var pickAppIdx by remember { mutableIntStateOf(-1) }
    var pickSoundIdx by remember { mutableIntStateOf(-1) }
    var pickWindowIdx by remember { mutableIntStateOf(-1) }
    var pickOutputIdx by remember { mutableIntStateOf(-1) }
    var pickMacroIdx by remember { mutableIntStateOf(-1) }
    var captureCursorIdx by remember { mutableIntStateOf(-1) }
    var captureCursorIsEnd by remember { mutableStateOf(false) }
    var importingSound by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    var addedCount by remember { mutableIntStateOf(0) }
    val landscape = isLandscape()

    LaunchedEffect(Unit) {
        Core.conn.cursorPos.collect { (cx, cy) ->
            val idx = captureCursorIdx
            val isEnd = captureCursorIsEnd
            captureCursorIdx = -1
            captureCursorIsEnd = false
            if (idx in steps.indices) {
                val cur = steps[idx].step
                steps[idx] = steps[idx].copy(
                    step = if (isEnd) cur.copy(x2 = cx, y2 = cy) else cur.copy(x = cx, y = cy),
                )
                val tag = if (isEnd) "End" else if (cur.opt == "drag") "Start" else "Cursor"
                Core.toasts.tryEmit("$tag position picked: ${cx / 10}%, ${cy / 10}%")
            }
        }
    }

    val soundPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        val idx = pickSoundIdx
        pickSoundIdx = -1
        if (uri == null || idx !in steps.indices) return@rememberLauncherForActivityResult
        scope.launch {
            importingSound = true
            val res = Core.store.importSoundUri(uri)
            importingSound = false
            res.onSuccess { imp ->
                if (idx in steps.indices) {
                    val cur = steps[idx].step
                    steps[idx] = steps[idx].copy(step = cur.copy(v = imp.id, name = imp.name, key = imp.ext))
                    if (name.isBlank()) name = imp.name
                    if (folder.isBlank() && steps.all { it.step.kind == "sound" }) folder = "Soundboard"
                    Core.toasts.tryEmit("Sound loaded: ${imp.name}")
                }
            }.onFailure {
                Core.toasts.tryEmit(it.message ?: "Failed to load sound file")
            }
        }
    }

    LaunchedEffect(addedCount, landscape) {
        if (addedCount > 0 && steps.isNotEmpty()) {
            listState.animateScrollToItem(if (landscape) steps.lastIndex else steps.size)
        }
    }

    fun addStep(s: Step) {
        steps.add(EditStep(step = s))
        addedCount++
    }

    fun buildCleanMacro(): Macro? {
        val clean = steps.map { it.step }.filter { validStep(it) }.map { st ->
            when (st.kind) {
                "key", "key_hold" -> st.copy(key = canonicalKey(st.key) ?: st.key, mods = sortMods(st.mods))
                "url", "http" -> st.copy(v = normalizeUrl(st.v))
                else -> st
            }
        }
        if (clean.isEmpty()) return null
        val defaultName = clean.firstOrNull()?.name?.takeIf { it.isNotBlank() } ?: "Macro"
        val cleanRep = sliderToRepeat(repeatSlider)
        return Macro(
            id = initial?.id ?: UUID.randomUUID().toString(),
            name = name.trim().ifBlank { defaultName },
            steps = clean,
            folder = folder.trim(),
            repeat = cleanRep,
            stepDelayMs = stepDelayMs.coerceIn(0, 20000),
        )
    }

    val canSave = !importingSound && steps.isNotEmpty() && steps.all { validStep(it.step) }

    val formPanel: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(if (landscape) 10.dp else 12.dp)) {
            // Kartu Meta terkelompok V2 (Nama, Folder, Ulangi kustom + ∞, Jeda antar-langkah)
            GroupedCard(radius = 16.dp) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    V2SectionLabel("Macro Name")
                    V2TextField(value = name, onValueChange = { name = it }, placeholder = "e.g. Start Coding", bg = Surf2, height = 42.dp, modifier = Modifier.fillMaxWidth())
                }
                InsetDivider(startInset = 14.dp)
                Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    V2SectionLabel("Folder")
                    V2TextField(value = folder, onValueChange = { folder = it.take(20) }, placeholder = "No folder", bg = Surf2, height = 40.dp, modifier = Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        QUICK_FOLDERS.forEach { f ->
                            Pill(f, folder.equals(f, ignoreCase = true), compact = true, unselectedBg = Surf2) {
                                folder = if (folder.equals(f, ignoreCase = true)) "" else f
                            }
                        }
                    }
                }
                InsetDivider(startInset = 14.dp)
                Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        V2SectionLabel("Repeat", Modifier.weight(1f))
                        Text(
                            when {
                                repeatSlider >= 51 -> "Loop Forever"
                                repeatSlider <= 0 -> "0"
                                else -> "${repeatSlider}×"
                            },
                            color = if (repeatSlider >= 51) AccentTint else if (repeatSlider > 0) Ink else Muted,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    CleanSlider(
                        value = repeatSlider.toFloat(),
                        onValueChange = { repeatSlider = kotlin.math.round(it).toInt().coerceIn(0, 51) },
                        valueRange = 0f..51f,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("0", color = Muted, fontSize = 11.sp)
                        Text("Loop Forever", color = Muted, fontSize = 11.sp)
                    }
                }
                InsetDivider(startInset = 14.dp)
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        V2SectionLabel("Step Delay", Modifier.weight(1f))
                        Text(
                            formatStepDelay(stepDelayMs),
                            color = if (stepDelayMs > 0) Ink else Muted,
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                    }
                    CleanSlider(
                        value = stepDelaySlider.toFloat(),
                        onValueChange = {
                            val p = kotlin.math.round(it).toInt().coerceIn(0, 96)
                            stepDelaySlider = p
                            stepDelayMs = sliderToStepDelay(p)
                        },
                        valueRange = 0f..96f,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("0 ms", color = Muted, fontSize = 11.sp)
                        Text("20 s", color = Muted, fontSize = 11.sp)
                    }
                }
            }

            // Grid 2×4 Add Step
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                V2SectionLabel("Add Step", Modifier.padding(horizontal = 4.dp))
                val tileH = if (landscape) 50.dp else 56.dp
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StepAddTile("App", Icons.Default.Apps, Modifier.weight(1f).height(tileH)) { addStep(Step("launch")) }
                    StepAddTile("Hotkey", Icons.Default.Keyboard, Modifier.weight(1f).height(tileH)) { addStep(Step("key", mods = listOf("ctrl"))) }
                    StepAddTile("Sound", Icons.Default.VolumeUp, Modifier.weight(1f).height(tileH)) { addStep(Step("sound", ms = 100)) }
                    StepAddTile("Delay", Icons.Default.Timer, Modifier.weight(1f).height(tileH)) { addStep(Step("delay", ms = 1000)) }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StepAddTile("Mouse", Icons.Default.Mouse, Modifier.weight(1f).height(tileH)) { addStep(Step("mouse", opt = "click", x = 500, y = 500, x2 = 700, y2 = 500, ms = 400)) }
                    StepAddTile("Window", Icons.Default.DesktopWindows, Modifier.weight(1f).height(tileH)) { addStep(Step("window", opt = "focus")) }
                    StepAddTile("System", Icons.Default.Settings, Modifier.weight(1f).height(tileH)) { addStep(Step("sys", v = "playpause", ms = 50)) }
                    StepAddTile("More", Icons.Default.MoreHoriz, Modifier.weight(1f).height(tileH), accent = true) { showAllTypes = true }
                }
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(Bg)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 16.dp, vertical = if (landscape) 6.dp else 8.dp),
    ) {
        // Editor Header V2: Back + Title + Test Run + Save
        Row(
            Modifier.fillMaxWidth().padding(bottom = if (landscape) 8.dp else 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            V2IconCircleBtn(Icons.Default.ArrowBack, "Close", onClick = onDismiss, size = 42.dp)
            Text(
                if (initial == null) "New Macro" else "Edit Macro",
                color = Ink,
                fontSize = if (landscape) 18.sp else 20.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (importingSound) {
                CircularProgressIndicator(color = Accent, strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
            }
            if (canSave) {
                V2IconCircleBtn(
                    icon = Icons.Default.PlayArrow,
                    contentDescription = "Test run macro",
                    onClick = {
                        if (Core.conn.state.value !is Conn.Online) {
                            Core.toasts.tryEmit("Not connected to PC")
                        } else {
                            buildCleanMacro()?.let { testMacro ->
                                val preview = if (testMacro.repeat == 0) testMacro.copy(repeat = 1) else testMacro
                                Core.conn.macroRun(preview, allMacros)
                                Core.toasts.tryEmit("Running macro test…")
                            }
                        }
                    },
                    size = 42.dp,
                    bg = Surf,
                )
            }
            Box(
                Modifier
                    .height(42.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (canSave) Accent else Surf2)
                    .clickable(enabled = canSave) {
                        buildCleanMacro()?.let(onSave)
                    }
                    .padding(horizontal = 16.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("Save", color = if (canSave) Ink else Muted, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
        }
        if (steps.isNotEmpty() && !canSave && !importingSound) {
            Text(
                "Fill in all empty steps to enable Save.",
                color = Danger,
                fontSize = 12.sp,
                modifier = Modifier.padding(bottom = 8.dp),
            )
        }

        val renderStepRow: @Composable (Int, EditStep) -> Unit = { i, item ->
            StepRow(
                s = item.step,
                index = i,
                last = i == steps.lastIndex,
                onChange = { steps[i] = item.copy(step = it) },
                onDelete = { steps.removeAt(i) },
                onMove = { d ->
                    val j = i + d
                    if (j in steps.indices) {
                        val t = steps[i]; steps[i] = steps[j]; steps[j] = t
                    }
                },
                onPickApp = { pickAppIdx = i },
                onPickSound = {
                    pickSoundIdx = i
                    soundPicker.launch(arrayOf("audio/*"))
                },
                onCaptureCursor = {
                    if (Core.conn.state.value !is Conn.Online) {
                        Core.toasts.tryEmit("Not connected to PC")
                    } else {
                        captureCursorIdx = i
                        captureCursorIsEnd = false
                        Core.conn.requestCursorPos()
                    }
                },
                onCaptureCursorEnd = {
                    if (Core.conn.state.value !is Conn.Online) {
                        Core.toasts.tryEmit("Not connected to PC")
                    } else {
                        captureCursorIdx = i
                        captureCursorIsEnd = true
                        Core.conn.requestCursorPos()
                    }
                },
                onPickWindow = {
                    if (Core.conn.state.value !is Conn.Online) {
                        Core.toasts.tryEmit("Not connected to PC")
                    } else {
                        pickWindowIdx = i
                        Core.conn.requestOpenWindows()
                    }
                },
                onPickOutput = {
                    if (Core.conn.state.value !is Conn.Online) {
                        Core.toasts.tryEmit("Not connected to PC")
                    } else {
                        pickOutputIdx = i
                        Core.conn.requestAudioOutputs()
                    }
                },
                onPickMacro = { pickMacroIdx = i },
            )
        }

        if (landscape) {
            Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                Column(
                    Modifier
                        .weight(0.95f)
                        .fillMaxHeight()
                        .verticalScroll(rememberScrollState())
                        .padding(bottom = 24.dp),
                ) {
                    formPanel()
                }
                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(1.05f).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    contentPadding = PaddingValues(top = 2.dp, bottom = 36.dp),
                ) {
                    if (steps.isEmpty()) {
                        item(key = "empty") {
                            Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Surf).padding(16.dp)) {
                                Text("No steps yet", color = Muted, fontSize = 13.5.sp)
                            }
                        }
                    }
                    itemsIndexed(steps, key = { _, item -> item.uid }) { i, item -> renderStepRow(i, item) }
                }
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(top = 2.dp, bottom = 36.dp),
            ) {
                item(key = "form") { formPanel() }
                if (steps.isNotEmpty()) {
                    item(key = "steps_hdr") { V2SectionLabel("Steps (${steps.size})", Modifier.padding(horizontal = 4.dp, vertical = 2.dp)) }
                } else {
                    item(key = "empty") {
                        Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Surf).padding(16.dp)) {
                            Text("No steps yet", color = Muted, fontSize = 13.5.sp)
                        }
                    }
                }
                itemsIndexed(steps, key = { _, item -> item.uid }) { i, item -> renderStepRow(i, item) }
            }
        }
    }

    // Full catalog of 18 step types
    if (showAllTypes) {
        V2BottomSheet(onDismiss = { showAllTypes = false }) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("Select Step Type", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                STEP_CATALOG.forEach { (group, items) ->
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        V2SectionLabel(group, Modifier.padding(horizontal = 4.dp))
                        GroupedCard(radius = 16.dp, bg = Surf) {
                            items.forEachIndexed { idx, it ->
                                if (idx > 0) InsetDivider(startInset = 50.dp)
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clickable {
                                            addStep(it.create())
                                            showAllTypes = false
                                        }
                                        .padding(horizontal = 14.dp, vertical = 11.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    Box(
                                        Modifier.size(32.dp).clip(RoundedCornerShape(9.dp)).background(Surf2),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(it.icon, null, tint = AccentTint, modifier = Modifier.size(18.dp))
                                    }
                                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                                        Text(it.title, color = Ink, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                        Text(it.desc, color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (pickAppIdx >= 0) {
        AppPickerDialog(
            selected = emptySet(),
            onPick = { a ->
                if (pickAppIdx in steps.indices) steps[pickAppIdx] = steps[pickAppIdx].copy(step = steps[pickAppIdx].step.copy(v = a.id, name = a.name))
                pickAppIdx = -1
            },
            onDismiss = { pickAppIdx = -1 },
        )
    }

    if (pickWindowIdx >= 0) {
        V2BottomSheet(onDismiss = { pickWindowIdx = -1 }) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Open Windows on PC", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                if (openWindows.isEmpty()) {
                    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Surf).padding(18.dp), contentAlignment = Alignment.Center) {
                        Text("No open windows detected.", color = Muted, fontSize = 13.5.sp)
                    }
                } else {
                    GroupedCard(radius = 16.dp, bg = Surf) {
                        openWindows.forEachIndexed { idx, w ->
                            if (idx > 0) InsetDivider(startInset = 16.dp)
                            Column(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        val i = pickWindowIdx
                                        if (i in steps.indices) steps[i] = steps[i].copy(step = steps[i].step.copy(v = w.proc, name = w.title.ifBlank { w.proc }))
                                        pickWindowIdx = -1
                                    }
                                    .padding(horizontal = 16.dp, vertical = 11.dp),
                                verticalArrangement = Arrangement.spacedBy(2.dp),
                            ) {
                                Text(w.proc, color = Ink, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (w.title.isNotBlank()) {
                                    Text(w.title, color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (pickOutputIdx >= 0) {
        V2BottomSheet(onDismiss = { pickOutputIdx = -1 }) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("PC Audio Output Devices", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                if (audioOutputs.isEmpty()) {
                    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Surf).padding(18.dp), contentAlignment = Alignment.Center) {
                        Text("Loading audio devices from PC…", color = Muted, fontSize = 13.5.sp)
                    }
                } else {
                    GroupedCard(radius = 16.dp, bg = Surf) {
                        audioOutputs.forEachIndexed { idx, d ->
                            if (idx > 0) InsetDivider(startInset = 16.dp)
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        val i = pickOutputIdx
                                        if (i in steps.indices) steps[i] = steps[i].copy(step = steps[i].step.copy(v = d.id, name = d.name))
                                        pickOutputIdx = -1
                                    }
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Text(d.name, color = Ink, fontSize = 14.5.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (d.active) Icon(Icons.Default.Check, null, tint = Good, modifier = Modifier.size(19.dp))
                            }
                        }
                    }
                }
            }
        }
    }

    if (pickMacroIdx >= 0) {
        val candidates = allMacros.filter { it.id != initial?.id }
        V2BottomSheet(onDismiss = { pickMacroIdx = -1 }) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Select Sub-Macro", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                if (candidates.isEmpty()) {
                    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Surf).padding(18.dp), contentAlignment = Alignment.Center) {
                        Text("No other saved macros yet.", color = Muted, fontSize = 13.5.sp)
                    }
                } else {
                    GroupedCard(radius = 16.dp, bg = Surf) {
                        candidates.forEachIndexed { idx, m ->
                            if (idx > 0) InsetDivider(startInset = 16.dp)
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clickable {
                                        val i = pickMacroIdx
                                        if (i in steps.indices) steps[i] = steps[i].copy(step = steps[i].step.copy(v = m.id, name = m.name))
                                        pickMacroIdx = -1
                                    }
                                    .padding(horizontal = 16.dp, vertical = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                Icon(Icons.Default.Bolt, null, tint = AccentTint, modifier = Modifier.size(18.dp))
                                Column(Modifier.weight(1f)) {
                                    Text(m.name, color = Ink, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("${m.steps.size} steps", color = Muted, fontSize = 12.sp)
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StepAddTile(
    label: String,
    icon: ImageVector,
    modifier: Modifier,
    accent: Boolean = false,
    onClick: () -> Unit,
) {
    val (interaction, scale) = rememberPressInteraction(0.94f)
    Column(
        modifier
            .scaleLayer(scale)
            .clip(RoundedCornerShape(14.dp))
            .background(if (accent) AccentBg else Surf)
            .clickable(interactionSource = interaction, indication = LocalIndication.current, onClick = onClick)
            .padding(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
    ) {
        Icon(icon, null, tint = AccentTint, modifier = Modifier.size(18.dp))
        Text(label, color = if (accent) AccentTint else Ink, fontSize = 11.5.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun OptionDropdown(
    options: List<Pair<String, String>>,
    selected: String,
    placeholder: String,
    onSelect: (String) -> Unit,
) {
    var open by remember { mutableStateOf(false) }
    val curLabel = options.firstOrNull { it.first == selected }?.second ?: placeholder
    Box {
        Box(
            Modifier
                .fillMaxWidth()
                .height(44.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(Surf2)
                .clickable { open = true }
                .padding(horizontal = 14.dp),
            contentAlignment = Alignment.CenterStart,
        ) {
            Text(curLabel, color = Ink, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { (id, label) ->
                DropdownMenuItem(
                    text = { Text(label) },
                    onClick = { onSelect(id); open = false },
                )
            }
        }
    }
}

@Composable
private fun StepRow(
    s: Step,
    index: Int,
    last: Boolean,
    onChange: (Step) -> Unit,
    onDelete: () -> Unit,
    onMove: (Int) -> Unit,
    onPickApp: () -> Unit,
    onPickSound: () -> Unit,
    onCaptureCursor: () -> Unit,
    onCaptureCursorEnd: () -> Unit,
    onPickWindow: () -> Unit,
    onPickOutput: () -> Unit,
    onPickMacro: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(16.dp))
            .background(Surf)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(
                "${index + 1}. " + stepLabel(s),
                color = Ink,
                fontSize = 14.5.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            IconButton(onClick = { onMove(-1) }, enabled = index > 0, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Default.ArrowUpward, "Move up", tint = if (index > 0) Ink else Line, modifier = Modifier.size(18.dp))
            }
            IconButton(onClick = { onMove(1) }, enabled = !last, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Default.ArrowDownward, "Move down", tint = if (!last) Ink else Line, modifier = Modifier.size(18.dp))
            }
            IconButton(onClick = onDelete, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Default.Delete, "Delete step", tint = Danger, modifier = Modifier.size(18.dp))
            }
        }
        when (s.kind) {
            "launch" -> Box(
                Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Surf2)
                    .clickable(onClick = onPickApp)
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(if (s.name.isBlank()) "Select app from PC" else "Change app (${s.name})", color = Ink, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            "url" -> V2TextField(
                value = s.v,
                onValueChange = { onChange(s.copy(v = it)) },
                placeholder = "https://…",
                bg = Surf2,
                height = 44.dp,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                modifier = Modifier.fillMaxWidth(),
            )
            "text" -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                V2TextField(
                    value = s.v,
                    onValueChange = { onChange(s.copy(v = it)) },
                    placeholder = "Text to type (supports {date}, {time}, {clipboard})",
                    bg = Surf2,
                    height = 44.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
                Pill("Press Enter automatically", s.key == "enter", compact = true, unselectedBg = Surf2) {
                    onChange(s.copy(key = if (s.key == "enter") "" else "enter"))
                }
            }
            "key" -> HotkeyEditor(s.mods, s.key) { m, k -> onChange(s.copy(mods = m, key = k)) }
            "key_hold" -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HotkeyEditor(s.mods, s.key) { m, k -> onChange(s.copy(mods = m, key = k)) }
                V2TextField(
                    value = s.ms.toString(),
                    onValueChange = { t -> onChange(s.copy(ms = t.filter { it.isDigit() }.take(5).toIntOrNull()?.coerceIn(50, 15000) ?: 500)) },
                    placeholder = "Hold duration (ms, 50–15000)",
                    bg = Surf2,
                    height = 42.dp,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    listOf(300 to "0.3s", 500 to "0.5s", 1000 to "1s", 2000 to "2s", 5000 to "5s").forEach { (msVal, lbl) ->
                        Pill(lbl, s.ms == msVal, compact = true, unselectedBg = Surf2) { onChange(s.copy(ms = msVal)) }
                    }
                }
            }
            "cmd" -> V2TextField(
                value = s.v,
                onValueChange = { onChange(s.copy(v = it)) },
                placeholder = "CMD command (e.g. notepad, code .)",
                bg = Surf2,
                height = 44.dp,
                modifier = Modifier.fillMaxWidth(),
            )
            "sys" -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OptionDropdown(SYS_ACTIONS, s.v, "Select system action") { id ->
                    onChange(s.copy(v = id, ms = if (s.ms in 0..100) s.ms else 50))
                }
                if (s.v == "vol_set" || s.v == "bright_set") {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        Text("${s.ms.coerceIn(0, 100)}%", color = Muted, fontSize = 13.sp, fontWeight = FontWeight.Medium, modifier = Modifier.width(38.dp))
                        CleanSlider(
                            value = s.ms.coerceIn(0, 100).toFloat(),
                            onValueChange = { onChange(s.copy(ms = it.toInt())) },
                            valueRange = 0f..100f,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
            "sound" -> {
                val vol = s.ms.coerceIn(0, 100)
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Box(
                            Modifier
                                .weight(1f)
                                .height(44.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Surf2)
                                .clickable(onClick = onPickSound)
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Text(
                                if (s.v.isBlank()) "Select sound file (max 4 MB)" else "Change file (${s.name.ifBlank { "sound" }})",
                                color = Ink,
                                fontSize = 14.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (s.v.isNotBlank()) {
                            Box(
                                Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                                    .background(Accent)
                                    .clickable {
                                        Core.conn.playSoundTest(s.v, vol, s.name)
                                        Core.toasts.tryEmit("Playing ${s.name.ifBlank { "sound" }} on PC…")
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(Icons.Default.PlayArrow, "Test sound on PC", tint = Ink, modifier = Modifier.size(22.dp))
                            }
                            Box(
                                Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                                    .background(Surf2)
                                    .clickable { Core.conn.stopSounds() },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(Icons.Default.Stop, "Stop sound", tint = Danger, modifier = Modifier.size(19.dp))
                            }
                        }
                    }
                    if (s.v.isNotBlank()) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("$vol%", color = Muted, fontSize = 13.sp, fontWeight = FontWeight.Medium, modifier = Modifier.width(38.dp))
                            CleanSlider(
                                value = vol.toFloat(),
                                onValueChange = { onChange(s.copy(ms = it.toInt())) },
                                valueRange = 0f..100f,
                                modifier = Modifier.weight(1f),
                            )
                        }
                        Pill("Wait for sound to finish before next step", s.opt == "wait", compact = true, unselectedBg = Surf2) {
                            onChange(s.copy(opt = if (s.opt == "wait") "" else "wait"))
                        }
                    } else {
                        Text("MP3, WAV, M4A, AAC, FLAC, OGG (max 4 MB).", color = Muted, fontSize = 12.sp)
                    }
                }
            }
            "delay" -> V2TextField(
                value = s.ms.toString(),
                onValueChange = { t -> onChange(s.copy(ms = t.filter { it.isDigit() }.take(5).toIntOrNull()?.coerceAtMost(60000) ?: 0)) },
                placeholder = "Delay (milliseconds)",
                bg = Surf2,
                height = 44.dp,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
            "mouse" -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OptionDropdown(MOUSE_ACTIONS, s.opt.ifBlank { "click" }, "Select mouse action") { act ->
                    val next = when (act) {
                        "scroll" -> s.copy(opt = act, ms = if (s.ms == 0 || s.ms > 25) -3 else s.ms)
                        "drag" -> s.copy(
                            opt = act,
                            x = if (s.x < 0) 300 else s.x,
                            y = if (s.y < 0) 500 else s.y,
                            x2 = if (s.x2 == 0 && s.y2 == 0) 700 else s.x2,
                            y2 = if (s.x2 == 0 && s.y2 == 0) 500 else s.y2,
                            ms = if (s.ms in 50..10000) s.ms else 400,
                        )
                        "move" -> s.copy(opt = act, x = if (s.x < 0) 500 else s.x, y = if (s.y < 0) 500 else s.y)
                        else -> s.copy(opt = act)
                    }
                    onChange(next)
                }
                if (s.opt == "drag") {
                    Text("Start Point", color = Muted, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        V2TextField(
                            value = (s.x / 10).coerceIn(0, 100).toString(),
                            onValueChange = { t ->
                                val pct = t.filter { it.isDigit() }.take(3).toIntOrNull()?.coerceIn(0, 100) ?: 0
                                onChange(s.copy(x = pct * 10))
                            },
                            placeholder = "X1 %",
                            bg = Surf2,
                            height = 42.dp,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                        V2TextField(
                            value = (s.y / 10).coerceIn(0, 100).toString(),
                            onValueChange = { t ->
                                val pct = t.filter { it.isDigit() }.take(3).toIntOrNull()?.coerceIn(0, 100) ?: 0
                                onChange(s.copy(y = pct * 10))
                            },
                            placeholder = "Y1 %",
                            bg = Surf2,
                            height = 42.dp,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                        Row(
                            Modifier
                                .height(42.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Accent)
                                .clickable(onClick = onCaptureCursor)
                                .padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Icon(Icons.Default.MyLocation, "Pick start cursor", tint = Ink, modifier = Modifier.size(16.dp))
                            Text("Pick", color = Ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    Text("End Point", color = Muted, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        V2TextField(
                            value = (s.x2 / 10).coerceIn(0, 100).toString(),
                            onValueChange = { t ->
                                val pct = t.filter { it.isDigit() }.take(3).toIntOrNull()?.coerceIn(0, 100) ?: 0
                                onChange(s.copy(x2 = pct * 10))
                            },
                            placeholder = "X2 %",
                            bg = Surf2,
                            height = 42.dp,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                        V2TextField(
                            value = (s.y2 / 10).coerceIn(0, 100).toString(),
                            onValueChange = { t ->
                                val pct = t.filter { it.isDigit() }.take(3).toIntOrNull()?.coerceIn(0, 100) ?: 0
                                onChange(s.copy(y2 = pct * 10))
                            },
                            placeholder = "Y2 %",
                            bg = Surf2,
                            height = 42.dp,
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                            modifier = Modifier.weight(1f),
                        )
                        Row(
                            Modifier
                                .height(42.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Accent)
                                .clickable(onClick = onCaptureCursorEnd)
                                .padding(horizontal = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Icon(Icons.Default.MyLocation, "Pick end cursor", tint = Ink, modifier = Modifier.size(16.dp))
                            Text("Pick", color = Ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    V2TextField(
                        value = if (s.ms <= 0) "" else s.ms.toString(),
                        onValueChange = { t ->
                            val d = t.filter { it.isDigit() }.take(5).toIntOrNull()?.coerceAtMost(10000) ?: 0
                            onChange(s.copy(ms = d))
                        },
                        placeholder = "Drag duration (ms, default 400)",
                        bg = Surf2,
                        height = 42.dp,
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(200 to "200ms", 400 to "400ms", 700 to "700ms", 1200 to "1.2s").forEach { (msVal, lbl) ->
                            Pill(lbl, s.ms == msVal, compact = true, unselectedBg = Surf2) { onChange(s.copy(ms = msVal)) }
                        }
                    }
                } else {
                    val useCurrentPos = s.x < 0
                    if (s.opt != "move") {
                        Pill("At current cursor position", useCurrentPos, compact = true, unselectedBg = Surf2) {
                            onChange(if (useCurrentPos) s.copy(x = 500, y = 500) else s.copy(x = -1, y = -1))
                        }
                    }
                    if (!useCurrentPos) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                            V2TextField(
                                value = (s.x / 10).coerceIn(0, 100).toString(),
                                onValueChange = { t ->
                                    val pct = t.filter { it.isDigit() }.take(3).toIntOrNull()?.coerceIn(0, 100) ?: 0
                                    onChange(s.copy(x = pct * 10))
                                },
                                placeholder = "X %",
                                bg = Surf2,
                                height = 42.dp,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(1f),
                            )
                            V2TextField(
                                value = (s.y / 10).coerceIn(0, 100).toString(),
                                onValueChange = { t ->
                                    val pct = t.filter { it.isDigit() }.take(3).toIntOrNull()?.coerceIn(0, 100) ?: 0
                                    onChange(s.copy(y = pct * 10))
                                },
                                placeholder = "Y %",
                                bg = Surf2,
                                height = 42.dp,
                                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                                modifier = Modifier.weight(1f),
                            )
                            Row(
                                Modifier
                                    .height(42.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Accent)
                                    .clickable(onClick = onCaptureCursor)
                                    .padding(horizontal = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Icon(Icons.Default.MyLocation, "Pick PC cursor", tint = Ink, modifier = Modifier.size(16.dp))
                                Text("Pick", color = Ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }
                    }
                    if (s.opt == "scroll") {
                        val notches = s.ms.coerceIn(-20, 20)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text(if (notches >= 0) "Up +$notches" else "Down $notches", color = Muted, fontSize = 12.5.sp, modifier = Modifier.width(68.dp))
                            CleanSlider(
                                value = notches.toFloat(),
                                onValueChange = { onChange(s.copy(ms = it.toInt())) },
                                valueRange = -20f..20f,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
            "window" -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OptionDropdown(WINDOW_ACTIONS, s.opt.ifBlank { "focus" }, "Select window action") { act ->
                    onChange(s.copy(opt = act))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    V2TextField(
                        value = s.v,
                        onValueChange = { onChange(s.copy(v = it)) },
                        placeholder = if (s.opt == "kill") "Process name (e.g. chrome, spotify)" else "Empty = active window, or app name",
                        bg = Surf2,
                        height = 44.dp,
                        modifier = Modifier.weight(1f),
                    )
                    Box(
                        Modifier
                            .height(44.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Surf2)
                            .clickable(onClick = onPickWindow)
                            .padding(horizontal = 12.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Pick", color = AccentTint, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            "wait" -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OptionDropdown(WAIT_ACTIONS, s.opt.ifBlank { "win_open" }, "Select wait condition") { act ->
                    onChange(s.copy(opt = act, ms = if (s.ms < 1000) 15000 else s.ms))
                }
                if (s.opt != "sound_done") {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        V2TextField(
                            value = s.v,
                            onValueChange = { onChange(s.copy(v = it)) },
                            placeholder = "Process name / window title (e.g. code)",
                            bg = Surf2,
                            height = 44.dp,
                            modifier = Modifier.weight(1f),
                        )
                        Box(
                            Modifier
                                .height(44.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Surf2)
                                .clickable(onClick = onPickWindow)
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("Pick", color = AccentTint, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                V2TextField(
                    value = s.ms.toString(),
                    onValueChange = { t -> onChange(s.copy(ms = t.filter { it.isDigit() }.take(6).toIntOrNull()?.coerceIn(500, 120000) ?: 15000)) },
                    placeholder = "Max timeout (ms, e.g. 15000)",
                    bg = Surf2,
                    height = 42.dp,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            "audio" -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OptionDropdown(AUDIO_ACTIONS, s.opt.ifBlank { "output" }, "Select audio action") { act ->
                    onChange(s.copy(opt = act, ms = if (act == "vol_up" || act == "vol_down") 10 else if (s.ms in 0..100) s.ms else 50))
                }
                when (s.opt) {
                    "output", "" -> Box(
                        Modifier
                            .fillMaxWidth()
                            .height(44.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Surf2)
                            .clickable(onClick = onPickOutput)
                            .padding(horizontal = 14.dp),
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        Text(
                            if (s.name.isBlank() && s.v.isBlank()) "Select PC audio output device" else s.name.ifBlank { s.v },
                            color = Ink,
                            fontSize = 14.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    "app_vol", "app_mute", "app_unmute" -> {
                        V2TextField(
                            value = s.v,
                            onValueChange = { onChange(s.copy(v = it)) },
                            placeholder = "App name (e.g. Spotify, Discord, Chrome)",
                            bg = Surf2,
                            height = 44.dp,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        if (s.opt == "app_vol") {
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                Text("${s.ms.coerceIn(0, 100)}%", color = Muted, fontSize = 13.sp, modifier = Modifier.width(38.dp))
                                CleanSlider(
                                    value = s.ms.coerceIn(0, 100).toFloat(),
                                    onValueChange = { onChange(s.copy(ms = it.toInt())) },
                                    valueRange = 0f..100f,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                    }
                    "vol_up", "vol_down" -> {
                        val stepVal = s.ms.coerceIn(1, 50)
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            Text("${if (s.opt == "vol_up") "+" else "-"}$stepVal%", color = Muted, fontSize = 13.sp, modifier = Modifier.width(44.dp))
                            CleanSlider(
                                value = stepVal.toFloat(),
                                onValueChange = { onChange(s.copy(ms = it.toInt().coerceAtLeast(1))) },
                                valueRange = 1f..50f,
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }
            "clipboard" -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OptionDropdown(CLIPBOARD_ACTIONS, s.opt.ifBlank { "paste" }, "Select clipboard mode") { act ->
                    onChange(s.copy(opt = act))
                }
                V2TextField(
                    value = s.v,
                    onValueChange = { onChange(s.copy(v = it)) },
                    placeholder = "Text to copy / instant-paste…",
                    bg = Surf2,
                    height = 44.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            "template" -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                V2SegmentedControl(
                    options = listOf("Type", "Instant Paste"),
                    selectedIndex = if (s.opt == "paste") 1 else 0,
                    onSelect = { idx -> onChange(s.copy(opt = if (idx == 1) "paste" else "type")) },
                    height = 36.dp,
                    trackBg = Surf2,
                    fontSize = 12.5.sp,
                    modifier = Modifier.fillMaxWidth(),
                )
                V2TextField(
                    value = s.v,
                    onValueChange = { onChange(s.copy(v = it)) },
                    placeholder = "e.g. Report {date} {time}",
                    bg = Surf2,
                    height = 44.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
                Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TEMPLATE_VARS.forEach { (token, lbl) ->
                        Pill("+ $lbl", false, compact = true, unselectedBg = Surf2) {
                            onChange(s.copy(v = s.v + token))
                        }
                    }
                }
                Pill("Press Enter automatically", s.key == "enter", compact = true, unselectedBg = Surf2) {
                    onChange(s.copy(key = if (s.key == "enter") "" else "enter"))
                }
            }
            "file" -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OptionDropdown(FILE_ACTIONS, s.opt.ifBlank { "open" }, "Select file/script action") { act ->
                    onChange(s.copy(opt = act))
                }
                V2TextField(
                    value = s.v,
                    onValueChange = { onChange(s.copy(v = it)) },
                    placeholder = if (s.opt.startsWith("ps")) "PowerShell command / script path…" else "C:\\Folder\\file.pdf",
                    bg = Surf2,
                    height = 44.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            "macro" -> Box(
                Modifier
                    .fillMaxWidth()
                    .height(44.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Surf2)
                    .clickable(onClick = onPickMacro)
                    .padding(horizontal = 14.dp),
                contentAlignment = Alignment.CenterStart,
            ) {
                Text(
                    if (s.name.isBlank()) "Select macro to run" else "Macro: ${s.name}",
                    color = Ink,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            "http" -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                val methods = listOf("GET", "POST", "PUT")
                val mIdx = methods.indexOf(s.opt.uppercase()).coerceAtLeast(0)
                V2SegmentedControl(
                    options = methods,
                    selectedIndex = mIdx,
                    onSelect = { idx -> onChange(s.copy(opt = methods[idx])) },
                    height = 36.dp,
                    trackBg = Surf2,
                    fontSize = 12.5.sp,
                    modifier = Modifier.fillMaxWidth(),
                )
                V2TextField(
                    value = s.v,
                    onValueChange = { onChange(s.copy(v = it)) },
                    placeholder = "https://webhook-or-smarthome-url…",
                    bg = Surf2,
                    height = 44.dp,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (s.opt.equals("POST", ignoreCase = true) || s.opt.equals("PUT", ignoreCase = true)) {
                    V2TextField(
                        value = s.key,
                        onValueChange = { onChange(s.copy(key = it)) },
                        placeholder = "JSON / text body (optional)",
                        bg = Surf2,
                        height = 42.dp,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                V2TextField(
                    value = s.name,
                    onValueChange = { onChange(s.copy(name = it)) },
                    placeholder = "Optional header (e.g. Authorization: Bearer xxx)",
                    bg = Surf2,
                    height = 42.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

// ============================================================ Custom Hotkey Mapper V2
@Composable
fun HotkeyEditor(mods: List<String>, key: String, onChange: (List<String>, String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("ctrl" to "Ctrl", "alt" to "Alt", "shift" to "Shift", "win" to "Win").forEach { (id, label) ->
                val active = id in mods
                val (modInt, modScale) = rememberPressInteraction(0.94f)
                val bg by animateColorAsState(if (active) Accent else Surf2, tween(150), label = "hkModBg")
                Box(
                    Modifier
                        .weight(1f)
                        .scaleLayer(modScale)
                        .height(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(bg)
                        .clickable(interactionSource = modInt, indication = LocalIndication.current) {
                            onChange(if (active) mods - id else mods + id, key)
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(label, color = Ink, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            V2TextField(
                value = key,
                onValueChange = { onChange(mods, it.take(12)) },
                placeholder = "Key (A-Z, 0-9, symbol)",
                bg = Surf2,
                height = 44.dp,
                modifier = Modifier.weight(1f),
            )
            Box {
                Box(
                    Modifier
                        .height(44.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Surf2)
                        .clickable { open = true }
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("Special", color = AccentTint, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    SPECIAL_KEYS.forEach { k ->
                        DropdownMenuItem(text = { Text(k) }, onClick = { onChange(mods, k); open = false })
                    }
                }
            }
        }
        if (key.isNotEmpty() && canonicalKey(key) == null) {
            Text("Unknown key. Use a letter, number, symbol, or pick \"Special\".", color = Danger, fontSize = 12.sp)
        }
    }
}

@Composable
fun HotkeyDialog(initial: Hotkey?, onSave: (Hotkey) -> Unit, onDelete: (() -> Unit)?, onDismiss: () -> Unit) {
    var title by remember { mutableStateOf(initial?.label ?: "") }
    var mods by remember { mutableStateOf(initial?.mods ?: listOf("ctrl")) }
    var key by remember { mutableStateOf(initial?.key ?: "") }
    val ck = canonicalKey(key)

    V2BottomSheet(onDismiss = onDismiss) {
        Column(
            Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(if (initial == null) "New Hotkey" else "Edit Hotkey", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            V2TextField(
                value = title,
                onValueChange = { title = it.take(24) },
                placeholder = "Button label",
                bg = Surf,
                modifier = Modifier.fillMaxWidth(),
            )
            HotkeyEditor(mods, key) { m, k -> mods = m; key = k }
            if (ck != null) {
                Text("Will press: ${comboText(mods, ck)}", color = AccentTint, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    Modifier
                        .weight(1f)
                        .height(48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Surf2)
                        .clickable(onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("Cancel", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
                Box(
                    Modifier
                        .weight(1f)
                        .height(48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (ck != null) Accent else Surf2)
                        .clickable(enabled = ck != null) {
                            val k = ck ?: return@clickable
                            onSave(Hotkey(title.ifBlank { comboText(mods, k) }, sortMods(mods), k))
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("Save", color = if (ck != null) Ink else Muted, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
            }
            if (onDelete != null) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Surf)
                        .clickable(onClick = onDelete),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("Delete Hotkey", color = Danger, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}
