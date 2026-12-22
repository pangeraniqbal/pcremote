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
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.ContentCopy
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
import androidx.compose.material.icons.filled.Remove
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
        c.watchMixer(true)
        c.requestAudioOutputs()
        onDispose { c.watchMixer(false) }
    }

    V2BottomSheet(onDismiss = onDismiss, scrollable = false) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Volume aplikasi", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            if (outputs.size > 1) {
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    V2SectionLabel("Perangkat output PC")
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
                    Text("Belum ada aplikasi yang memutar suara.", color = Muted, fontSize = 13.5.sp)
                }
            } else {
                LazyColumn(
                    Modifier
                        .fillMaxWidth()
                        .weight(1f, fill = false),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    items(items, key = { "${it.name}_${it.devId}" }) { m ->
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
                Text("Selesai", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun MixerRow(m: MixerItem, modifier: Modifier = Modifier, narrow: Boolean = false) {
    val c = Core.conn
    var local by remember { mutableStateOf<Float?>(null) }
    var last by remember { mutableLongStateOf(0L) }
    var holdUntil by remember { mutableLongStateOf(0L) }
    val now = android.os.SystemClock.elapsedRealtime()
    val shown = if (local != null && (now < holdUntil || holdUntil == 0L)) local!! else m.vol.toFloat()

    LaunchedEffect(holdUntil) {
        if (holdUntil > 0L) {
            val wait = (holdUntil - android.os.SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            if (wait > 0L) delay(wait)
            local = null
            holdUntil = 0L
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
            IconButton(onClick = { c.mixerSet(m, mute = !m.muted) }, modifier = Modifier.size(34.dp)) {
                Icon(if (m.muted) Icons.Default.VolumeOff else Icons.Default.VolumeUp, null, tint = if (m.muted) Danger else Ink, modifier = Modifier.size(20.dp))
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            CleanSlider(
                value = shown,
                onValueChange = {
                    local = it
                    holdUntil = 0L
                    val t = android.os.SystemClock.elapsedRealtime()
                    if (t - last > 40) { last = t; c.mixerSet(m, vol = it.toInt()) }
                },
                onValueChangeFinished = {
                    local?.let { c.mixerSet(m, vol = it.toInt()) }
                    holdUntil = android.os.SystemClock.elapsedRealtime() + 350L
                },
                valueRange = 0f..100f,
                modifier = Modifier.weight(1f),
            )
            Text("${shown.toInt()}%", color = Muted, fontSize = 13.sp, fontWeight = FontWeight.Medium, modifier = Modifier.width(38.dp))
        }
    }
}

// ============================================================ Macro Editor V2 (18 Jenis Langkah Lengkap)
private val SYS_ACTIONS = listOf(
    "playpause" to "Play / Pause Media",
    "next" to "Lagu / Video Berikutnya",
    "prev" to "Lagu / Video Sebelumnya",
    "media_stop" to "Hentikan Media (Stop)",
    "mute" to "Mute / Unmute Audio PC",
    "mic_toggle" to "Mute / Unmute Mikrofon PC",
    "vol_set" to "Set Volume PC (%)",
    "bright_set" to "Set Kecerahan Layar (%)",
    "win_switch" to "Pindah Jendela (Alt+Tab)",
    "close_win" to "Tutup Jendela Aktif (Alt+F4)",
    "desktop" to "Tampilkan Desktop",
    "screenshot" to "Screenshot Layar (Win+PrtSc)",
    "snip" to "Snip Layar (Win+Shift+S)",
    "wifi_toggle" to "Toggle Wi-Fi PC",
    "bt_toggle" to "Toggle Bluetooth PC",
    "power_saver" to "Mode Daya: Hemat Baterai",
    "power_balanced" to "Mode Daya: Seimbang",
    "power_high" to "Mode Daya: Performa Tinggi",
    "lock" to "Kunci Layar PC (Lock)",
    "sleep" to "Tidurkan PC (Sleep)",
    "restart" to "Restart PC",
    "shutdown" to "Matikan PC (Shutdown)",
)

private val MOUSE_ACTIONS = listOf(
    "click" to "Klik kiri",
    "dclick" to "Klik ganda",
    "rclick" to "Klik kanan",
    "mclick" to "Klik tengah",
    "move" to "Pindah kursor saja",
    "down" to "Tahan klik kiri",
    "up" to "Lepas klik kiri",
    "scroll" to "Scroll mouse",
)

private val WINDOW_ACTIONS = listOf(
    "focus" to "Fokuskan jendela",
    "maximize" to "Maksimalkan jendela",
    "minimize" to "Minimalkan jendela",
    "snap_left" to "Snap ke kiri layar",
    "snap_right" to "Snap ke kanan layar",
    "close" to "Tutup jendela (lembut)",
    "kill" to "Tutup paksa aplikasi",
)

private val WAIT_ACTIONS = listOf(
    "win_open" to "Tunggu aplikasi terbuka",
    "win_close" to "Tunggu aplikasi tertutup",
    "sound_done" to "Tunggu suara selesai",
)

private val AUDIO_ACTIONS = listOf(
    "output" to "Ganti output audio PC",
    "app_vol" to "Set volume aplikasi (%)",
    "app_mute" to "Mute aplikasi tertentu",
    "app_unmute" to "Unmute aplikasi tertentu",
    "vol_up" to "Naikkan volume PC (+%)",
    "vol_down" to "Turunkan volume PC (-%)",
)

private val CLIPBOARD_ACTIONS = listOf(
    "paste" to "Tempel teks instan (Ctrl+V)",
    "paste_keep" to "Tempel & kembalikan clipboard",
    "copy" to "Salin ke clipboard PC saja",
)

private val FILE_ACTIONS = listOf(
    "open" to "Buka file / folder",
    "folder" to "Buka folder di Explorer",
    "ps_hidden" to "PowerShell (tersembunyi)",
    "ps_visible" to "PowerShell (terminal terlihat)",
)

private val TEMPLATE_VARS = listOf(
    "{date}" to "Tanggal",
    "{time}" to "Jam",
    "{day}" to "Hari",
    "{clipboard}" to "Clipboard",
    "{enter}" to "Enter",
    "{tab}" to "Tab",
)

private val QUICK_FOLDERS = listOf("Soundboard", "Kerja", "Coding", "Media", "Gaming")

private data class StepCatalogItem(
    val title: String,
    val desc: String,
    val icon: ImageVector,
    val create: () -> Step,
)

private val STEP_CATALOG: List<Pair<String, List<StepCatalogItem>>> = listOf(
    "Dasar" to listOf(
        StepCatalogItem("Aplikasi", "Buka aplikasi dari menu Start PC", Icons.Default.Apps) { Step("launch") },
        StepCatalogItem("URL / Website", "Buka alamat web di browser default", Icons.Default.OpenInNew) { Step("url", v = "https://") },
        StepCatalogItem("Hotkey", "Tekan kombinasi tombol keyboard", Icons.Default.Keyboard) { Step("key", mods = listOf("ctrl")) },
        StepCatalogItem("Teks", "Ketik kalimat otomatis (+ opsional Enter)", Icons.Default.Edit) { Step("text") },
        StepCatalogItem("Suara", "Putar efek suara / soundboard di PC", Icons.Default.VolumeUp) { Step("sound", ms = 100) },
        StepCatalogItem("Jeda", "Tunggu sekian milidetik sebelum lanjut", Icons.Default.Timer) { Step("delay", ms = 1000) },
    ),
    "Input & Layar" to listOf(
        StepCatalogItem("Aksi Mouse", "Klik kiri/kanan/ganda, pindah titik, atau scroll", Icons.Default.Mouse) { Step("mouse", opt = "click", x = 500, y = 500, ms = 3) },
        StepCatalogItem("Tahan Tombol", "Tahan tombol keyboard selama X ms lalu lepas", Icons.Default.TouchApp) { Step("key_hold", key = "Space", ms = 500) },
        StepCatalogItem("Clipboard", "Salin atau tempel teks instan via Ctrl+V", Icons.Default.ContentPaste) { Step("clipboard", opt = "paste") },
        StepCatalogItem("Teks Dinamis", "Teks dengan variabel tanggal, jam, clipboard", Icons.Default.Code) { Step("template", opt = "type") },
    ),
    "Windows & Audio" to listOf(
        StepCatalogItem("Sistem / Media", "Volume, kecerahan, Wi-Fi, screenshot, daya", Icons.Default.Settings) { Step("sys", v = "playpause", ms = 50) },
        StepCatalogItem("Jendela & App", "Fokus, snap kiri/kanan, minimize, tutup app", Icons.Default.DesktopWindows) { Step("window", opt = "focus") },
        StepCatalogItem("Audio & Output", "Ganti Earphone/Bluetooth & volume per-app", Icons.Default.SpeakerGroup) { Step("audio", opt = "output", ms = 50) },
        StepCatalogItem("File / PowerShell", "Buka file/folder atau jalankan skrip PowerShell", Icons.Default.FolderOpen) { Step("file", opt = "open") },
        StepCatalogItem("Perintah CMD", "Jalankan perintah Command Prompt diam-diam", Icons.Default.Terminal) { Step("cmd") },
    ),
    "Otomasi Lanjutan" to listOf(
        StepCatalogItem("Tunggu Kondisi", "Tunggu app buka/tutup atau suara selesai", Icons.Default.HourglassEmpty) { Step("wait", opt = "win_open", ms = 15000) },
        StepCatalogItem("Panggil Macro", "Gabungkan macro lain (sub-macro)", Icons.Default.AccountTree) { Step("macro") },
        StepCatalogItem("HTTP / Webhook", "Kirim request GET/POST (Smart Home / OBS)", Icons.Default.Http) { Step("http", opt = "GET", v = "https://") },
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
    "launch" -> "Buka " + s.name.ifBlank { "aplikasi" }
    "url" -> "Buka " + s.v.take(26)
    "text" -> if (s.key == "enter") "Ketik teks + Enter" else "Ketik teks"
    "key" -> "Hotkey " + comboText(s.mods, s.key)
    "key_hold" -> "Tahan ${comboText(s.mods, s.key)} (${s.ms} ms)"
    "cmd" -> "CMD: " + s.v.take(26)
    "sys" -> {
        val label = SYS_ACTIONS.firstOrNull { it.first == s.v }?.second ?: s.v
        if (s.v == "vol_set" || s.v == "bright_set") "$label (${s.ms.coerceIn(0, 100)}%)" else label
    }
    "sound" -> "Suara: " + s.name.ifBlank { "pilih file" } + if (s.opt == "wait") " (tunggu)" else ""
    "delay" -> "Jeda ${s.ms} ms"
    "mouse" -> {
        val act = MOUSE_ACTIONS.firstOrNull { it.first == s.opt }?.second ?: "Klik mouse"
        if (s.opt == "scroll") "$act (${if (s.ms >= 0) "+${s.ms}" else "${s.ms}"})"
        else if (s.x < 0) "$act (kursor aktif)"
        else "$act (${s.x / 10}%, ${s.y / 10}%)"
    }
    "window" -> {
        val act = WINDOW_ACTIONS.firstOrNull { it.first == s.opt }?.second ?: "Jendela"
        if (s.v.isNotBlank()) "$act · ${s.v}" else "$act (aktif)"
    }
    "wait" -> {
        val act = WAIT_ACTIONS.firstOrNull { it.first == s.opt }?.second ?: "Tunggu"
        if (s.opt == "sound_done") act else "$act: ${s.v.ifBlank { "…" }}"
    }
    "audio" -> {
        val act = AUDIO_ACTIONS.firstOrNull { it.first == s.opt }?.second ?: "Audio"
        when (s.opt) {
            "output" -> "Output: " + s.name.ifBlank { s.v.ifBlank { "pilih" } }
            "app_vol" -> "Vol ${s.v.ifBlank { "app" }} (${s.ms.coerceIn(0, 100)}%)"
            "vol_up" -> "Volume PC +${s.ms.coerceIn(1, 50)}%"
            "vol_down" -> "Volume PC -${s.ms.coerceIn(1, 50)}%"
            else -> "$act · ${s.v.ifBlank { "…" }}"
        }
    }
    "clipboard" -> CLIPBOARD_ACTIONS.firstOrNull { it.first == s.opt }?.second ?: "Clipboard"
    "template" -> if (s.opt == "paste") "Teks Dinamis (Tempel)" else "Teks Dinamis (Ketik)"
    "file" -> (FILE_ACTIONS.firstOrNull { it.first == s.opt }?.second ?: "File") + if (s.v.isNotBlank()) ": ${s.v.take(18)}" else ""
    "macro" -> "Macro: " + s.name.ifBlank { "pilih macro" }
    "http" -> "HTTP ${s.opt.ifBlank { "GET" }} · ${s.v.take(20)}"
    else -> "Langkah"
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
                Core.toasts.tryEmit("Macro \"${m.name}\" tersimpan")
                close()
            },
            onDuplicate = if (cur != null) ({ m ->
                val dup = m.copy(
                    id = UUID.randomUUID().toString(),
                    name = "${m.name} (Salinan)",
                )
                Core.scope.launch { Core.store.upsertMacro(dup) }
                Core.toasts.tryEmit("Macro diduplikat: ${dup.name}")
                close()
            }) else null,
            onDelete = if (cur != null) ({
                Core.scope.launch { Core.store.deleteMacro(cur.id) }
                Core.toasts.tryEmit("Macro dihapus")
                close()
            }) else null,
            onDismiss = ::close,
        )
    }
}

private data class EditStep(val uid: String = UUID.randomUUID().toString(), val step: Step)

@Composable
private fun MacroEditorScreen(
    initial: Macro?,
    onSave: (Macro) -> Unit,
    onDuplicate: ((Macro) -> Unit)?,
    onDelete: (() -> Unit)?,
    onDismiss: () -> Unit,
) {
    BackHandler(onBack = onDismiss)

    val scope = rememberCoroutineScope()
    val allMacros by Core.store.macros.collectAsStateWithLifecycle(initialValue = emptyList())
    val audioOutputs by Core.conn.audioOutputs.collectAsStateWithLifecycle()
    val openWindows by Core.conn.openWindows.collectAsStateWithLifecycle()

    var name by remember { mutableStateOf(initial?.name ?: "") }
    var folder by remember { mutableStateOf(initial?.folder ?: "") }
    var repeat by remember { mutableIntStateOf(initial?.repeat ?: 1) }
    var stepDelayMs by remember { mutableIntStateOf(initial?.stepDelayMs ?: 100) }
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
    var importingSound by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    var addedCount by remember { mutableIntStateOf(0) }
    val landscape = isLandscape()

    LaunchedEffect(Unit) {
        Core.conn.cursorPos.collect { (cx, cy) ->
            val idx = captureCursorIdx
            captureCursorIdx = -1
            if (idx in steps.indices) {
                val cur = steps[idx].step
                steps[idx] = steps[idx].copy(step = cur.copy(x = cx, y = cy))
                Core.toasts.tryEmit("Posisi kursor diambil: ${cx / 10}%, ${cy / 10}%")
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
                    Core.toasts.tryEmit("Suara dimuat: ${imp.name}")
                }
            }.onFailure {
                Core.toasts.tryEmit(it.message ?: "Gagal memuat file suara")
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
        val cleanRep = if (repeat == 0) 0 else repeat.coerceIn(1, 99)
        return Macro(
            id = initial?.id ?: UUID.randomUUID().toString(),
            name = name.trim().ifBlank { defaultName },
            steps = clean,
            folder = folder.trim(),
            repeat = cleanRep,
            stepDelayMs = stepDelayMs.coerceIn(0, 2000),
        )
    }

    val canSave = !importingSound && steps.isNotEmpty() && steps.all { validStep(it.step) }

    val footerActions: @Composable () -> Unit = {
        if (onDuplicate != null || onDelete != null) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                if (onDuplicate != null) {
                    Row(
                        Modifier
                            .weight(1f)
                            .height(46.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Surf)
                            .clickable(enabled = canSave) {
                                buildCleanMacro()?.let(onDuplicate)
                            },
                        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Default.ContentCopy, null, tint = if (canSave) AccentTint else Muted, modifier = Modifier.size(18.dp))
                        Text("Duplikat", color = if (canSave) Ink else Muted, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                if (onDelete != null) {
                    Box(
                        Modifier
                            .weight(1f)
                            .height(46.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Surf2)
                            .clickable(onClick = onDelete),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Hapus macro", color = Danger, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }

    val formPanel: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(if (landscape) 10.dp else 12.dp)) {
            // Kartu Meta terkelompok V2 (Nama, Folder, Ulangi kustom + ∞, Jeda antar-langkah)
            GroupedCard(radius = 16.dp) {
                Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    V2SectionLabel("Nama macro")
                    V2TextField(value = name, onValueChange = { name = it }, placeholder = "Contoh: Mulai Coding", bg = Surf2, height = 42.dp, modifier = Modifier.fillMaxWidth())
                }
                InsetDivider(startInset = 14.dp)
                Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    V2SectionLabel("Folder")
                    V2TextField(value = folder, onValueChange = { folder = it.take(20) }, placeholder = "Tanpa folder", bg = Surf2, height = 40.dp, modifier = Modifier.fillMaxWidth())
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        QUICK_FOLDERS.forEach { f ->
                            Pill(f, folder.equals(f, ignoreCase = true), compact = true, unselectedBg = Surf2) {
                                folder = if (folder.equals(f, ignoreCase = true)) "" else f
                            }
                        }
                    }
                }
                InsetDivider(startInset = 14.dp)
                Column(Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        V2SectionLabel("Ulangi", Modifier.weight(1f))
                        // Stepper angka kustom 1..99 (nonaktif saat mode ∞)
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Box(
                                Modifier
                                    .size(28.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Surf2)
                                    .clickable {
                                        repeat = if (repeat == 0) 1 else (repeat - 1).coerceAtLeast(1)
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(Icons.Default.Remove, "Kurangi", tint = Ink, modifier = Modifier.size(16.dp))
                            }
                            Text(
                                if (repeat == 0) "∞" else "${repeat}×",
                                color = if (repeat == 0) AccentTint else Ink,
                                fontSize = 14.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                            Box(
                                Modifier
                                    .size(28.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(Surf2)
                                    .clickable {
                                        repeat = if (repeat == 0) 2 else (repeat + 1).coerceAtMost(99)
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(Icons.Default.Add, "Tambah", tint = Ink, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                    Row(Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(1, 2, 3, 5, 10).forEach { r ->
                            Pill("${r}×", repeat == r, compact = true, unselectedBg = Surf2) { repeat = r }
                        }
                        Pill("∞ Loop terus", repeat == 0, compact = true, unselectedBg = Surf2) { repeat = 0 }
                    }
                }
                InsetDivider(startInset = 14.dp)
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    V2SectionLabel("Jeda langkah")
                    Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(0, 50, 100, 150, 300).forEach { d ->
                            Pill(if (d == 0) "0 ms" else "${d}ms", stepDelayMs == d, compact = true, unselectedBg = Surf2) { stepDelayMs = d }
                        }
                    }
                }
            }

            // Grid 2×4 Tambah langkah (7 cepat + "Lainnya" membuka katalog lengkap 18 jenis langkah)
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                V2SectionLabel("Tambah langkah", Modifier.padding(horizontal = 4.dp))
                val tileH = if (landscape) 50.dp else 56.dp
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StepAddTile("Aplikasi", Icons.Default.Apps, Modifier.weight(1f).height(tileH)) { addStep(Step("launch")) }
                    StepAddTile("Hotkey", Icons.Default.Keyboard, Modifier.weight(1f).height(tileH)) { addStep(Step("key", mods = listOf("ctrl"))) }
                    StepAddTile("Suara", Icons.Default.VolumeUp, Modifier.weight(1f).height(tileH)) { addStep(Step("sound", ms = 100)) }
                    StepAddTile("Jeda", Icons.Default.Timer, Modifier.weight(1f).height(tileH)) { addStep(Step("delay", ms = 1000)) }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StepAddTile("Mouse", Icons.Default.Mouse, Modifier.weight(1f).height(tileH)) { addStep(Step("mouse", opt = "click", x = 500, y = 500, ms = 3)) }
                    StepAddTile("Jendela", Icons.Default.DesktopWindows, Modifier.weight(1f).height(tileH)) { addStep(Step("window", opt = "focus")) }
                    StepAddTile("Sistem", Icons.Default.Settings, Modifier.weight(1f).height(tileH)) { addStep(Step("sys", v = "playpause", ms = 50)) }
                    StepAddTile("Lainnya", Icons.Default.MoreHoriz, Modifier.weight(1f).height(tileH), accent = true) { showAllTypes = true }
                }
            }

            if (landscape) {
                footerActions()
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
        // Header Editor V2: Back + Judul + Tes Jalankan + Simpan biru
        Row(
            Modifier.fillMaxWidth().padding(bottom = if (landscape) 8.dp else 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            V2IconCircleBtn(Icons.Default.ArrowBack, "Tutup", onClick = onDismiss, size = 42.dp)
            Text(
                if (initial == null) "Macro baru" else "Ubah macro",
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
                    contentDescription = "Tes jalankan macro",
                    onClick = {
                        if (Core.conn.state.value !is Conn.Online) {
                            Core.toasts.tryEmit("Belum terhubung ke PC")
                        } else {
                            buildCleanMacro()?.let { testMacro ->
                                val preview = if (testMacro.repeat == 0) testMacro.copy(repeat = 1) else testMacro
                                Core.conn.macroRun(preview, allMacros)
                                Core.toasts.tryEmit("Menjalankan tes macro…")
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
                Text("Simpan", color = if (canSave) Ink else Muted, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
            }
        }
        if (steps.isNotEmpty() && !canSave && !importingSound) {
            Text(
                "Lengkapi semua langkah yang masih kosong agar tombol Simpan aktif.",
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
                        Core.toasts.tryEmit("Belum terhubung ke PC")
                    } else {
                        captureCursorIdx = i
                        Core.conn.requestCursorPos()
                    }
                },
                onPickWindow = {
                    if (Core.conn.state.value !is Conn.Online) {
                        Core.toasts.tryEmit("Belum terhubung ke PC")
                    } else {
                        pickWindowIdx = i
                        Core.conn.requestOpenWindows()
                    }
                },
                onPickOutput = {
                    if (Core.conn.state.value !is Conn.Online) {
                        Core.toasts.tryEmit("Belum terhubung ke PC")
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
                                Text("Belum ada langkah. Pilih jenis langkah di kiri atau tekan Lainnya untuk 18 jenis aksi.", color = Muted, fontSize = 13.5.sp)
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
                    item(key = "steps_hdr") { V2SectionLabel("Langkah (${steps.size})", Modifier.padding(horizontal = 4.dp, vertical = 2.dp)) }
                } else {
                    item(key = "empty") {
                        Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Surf).padding(16.dp)) {
                            Text("Belum ada langkah. Pilih tombol cepat di atas atau tekan Lainnya untuk melihat 18 jenis langkah.", color = Muted, fontSize = 13.5.sp)
                        }
                    }
                }
                itemsIndexed(steps, key = { _, item -> item.uid }) { i, item -> renderStepRow(i, item) }
                if (onDuplicate != null || onDelete != null) {
                    item(key = "footer_actions") {
                        Spacer(Modifier.height(4.dp))
                        footerActions()
                    }
                }
            }
        }
    }

    // Katalog lengkap 18 jenis langkah dalam V2BottomSheet
    if (showAllTypes) {
        V2BottomSheet(onDismiss = { showAllTypes = false }) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                Text("Pilih jenis langkah", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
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
                Text("Jendela terbuka di PC", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                if (openWindows.isEmpty()) {
                    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Surf).padding(18.dp), contentAlignment = Alignment.Center) {
                        Text("Tidak ada jendela terbuka yang terdeteksi.", color = Muted, fontSize = 13.5.sp)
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
                Text("Perangkat output audio PC", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                if (audioOutputs.isEmpty()) {
                    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Surf).padding(18.dp), contentAlignment = Alignment.Center) {
                        Text("Memuat perangkat audio dari PC…", color = Muted, fontSize = 13.5.sp)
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
                Text("Pilih sub-macro", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                if (candidates.isEmpty()) {
                    Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Surf).padding(18.dp), contentAlignment = Alignment.Center) {
                        Text("Belum ada macro lain yang tersimpan.", color = Muted, fontSize = 13.5.sp)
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
                                    Text("${m.steps.size} langkah", color = Muted, fontSize = 12.sp)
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
                Icon(Icons.Default.ArrowUpward, "Naik", tint = if (index > 0) Ink else Line, modifier = Modifier.size(18.dp))
            }
            IconButton(onClick = { onMove(1) }, enabled = !last, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Default.ArrowDownward, "Turun", tint = if (!last) Ink else Line, modifier = Modifier.size(18.dp))
            }
            IconButton(onClick = onDelete, modifier = Modifier.size(34.dp)) {
                Icon(Icons.Default.Delete, "Hapus langkah", tint = Danger, modifier = Modifier.size(18.dp))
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
                Text(if (s.name.isBlank()) "Pilih aplikasi dari PC" else "Ganti aplikasi (${s.name})", color = Ink, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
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
                    placeholder = "Teks yang diketik (dukung {date}, {time}, {clipboard})",
                    bg = Surf2,
                    height = 44.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
                Pill("Tekan Enter otomatis", s.key == "enter", compact = true, unselectedBg = Surf2) {
                    onChange(s.copy(key = if (s.key == "enter") "" else "enter"))
                }
            }
            "key" -> HotkeyEditor(s.mods, s.key) { m, k -> onChange(s.copy(mods = m, key = k)) }
            "key_hold" -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                HotkeyEditor(s.mods, s.key) { m, k -> onChange(s.copy(mods = m, key = k)) }
                V2TextField(
                    value = s.ms.toString(),
                    onValueChange = { t -> onChange(s.copy(ms = t.filter { it.isDigit() }.take(5).toIntOrNull()?.coerceIn(50, 15000) ?: 500)) },
                    placeholder = "Durasi tahan (ms, 50–15000)",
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
                placeholder = "Perintah CMD (mis. notepad, code .)",
                bg = Surf2,
                height = 44.dp,
                modifier = Modifier.fillMaxWidth(),
            )
            "sys" -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OptionDropdown(SYS_ACTIONS, s.v, "Pilih aksi sistem") { id ->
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
                                if (s.v.isBlank()) "Pilih file suara (maks 4 MB)" else "Ganti file (${s.name.ifBlank { "suara" }})",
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
                                        Core.toasts.tryEmit("Memutar ${s.name.ifBlank { "suara" }} di PC…")
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(Icons.Default.PlayArrow, "Tes suara di PC", tint = Ink, modifier = Modifier.size(22.dp))
                            }
                            Box(
                                Modifier
                                    .size(44.dp)
                                    .clip(CircleShape)
                                    .background(Surf2)
                                    .clickable { Core.conn.stopSounds() },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(Icons.Default.Stop, "Stop suara", tint = Danger, modifier = Modifier.size(19.dp))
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
                        Pill("Tunggu suara selesai sebelum langkah berikut", s.opt == "wait", compact = true, unselectedBg = Surf2) {
                            onChange(s.copy(opt = if (s.opt == "wait") "" else "wait"))
                        }
                    } else {
                        Text("MP3, WAV, M4A, AAC, FLAC, OGG (maks 4 MB).", color = Muted, fontSize = 12.sp)
                    }
                }
            }
            "delay" -> V2TextField(
                value = s.ms.toString(),
                onValueChange = { t -> onChange(s.copy(ms = t.filter { it.isDigit() }.take(5).toIntOrNull()?.coerceAtMost(60000) ?: 0)) },
                placeholder = "Jeda (milidetik)",
                bg = Surf2,
                height = 44.dp,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
            "mouse" -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OptionDropdown(MOUSE_ACTIONS, s.opt.ifBlank { "click" }, "Pilih aksi mouse") { act ->
                    onChange(s.copy(opt = act, ms = if (act == "scroll" && s.ms == 0) -3 else s.ms))
                }
                val useCurrentPos = s.x < 0
                if (s.opt != "move") {
                    Pill("Di posisi kursor saat ini", useCurrentPos, compact = true, unselectedBg = Surf2) {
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
                            Icon(Icons.Default.MyLocation, "Ambil kursor PC", tint = Ink, modifier = Modifier.size(16.dp))
                            Text("Ambil", color = Ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                if (s.opt == "scroll") {
                    val notches = s.ms.coerceIn(-20, 20)
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Text(if (notches >= 0) "Naik +$notches" else "Turun $notches", color = Muted, fontSize = 12.5.sp, modifier = Modifier.width(68.dp))
                        CleanSlider(
                            value = notches.toFloat(),
                            onValueChange = { onChange(s.copy(ms = it.toInt())) },
                            valueRange = -20f..20f,
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }
            "window" -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OptionDropdown(WINDOW_ACTIONS, s.opt.ifBlank { "focus" }, "Pilih aksi jendela") { act ->
                    onChange(s.copy(opt = act))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    V2TextField(
                        value = s.v,
                        onValueChange = { onChange(s.copy(v = it)) },
                        placeholder = if (s.opt == "kill") "Nama proses (mis. chrome, spotify)" else "Kosong = jendela aktif, atau nama app",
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
                        Text("Pilih", color = AccentTint, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            "wait" -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OptionDropdown(WAIT_ACTIONS, s.opt.ifBlank { "win_open" }, "Pilih kondisi tunggu") { act ->
                    onChange(s.copy(opt = act, ms = if (s.ms < 1000) 15000 else s.ms))
                }
                if (s.opt != "sound_done") {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                        V2TextField(
                            value = s.v,
                            onValueChange = { onChange(s.copy(v = it)) },
                            placeholder = "Nama proses / judul jendela (mis. code)",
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
                            Text("Pilih", color = AccentTint, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                V2TextField(
                    value = s.ms.toString(),
                    onValueChange = { t -> onChange(s.copy(ms = t.filter { it.isDigit() }.take(6).toIntOrNull()?.coerceIn(500, 120000) ?: 15000)) },
                    placeholder = "Batas tunggu maks (ms, mis. 15000)",
                    bg = Surf2,
                    height = 42.dp,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            "audio" -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OptionDropdown(AUDIO_ACTIONS, s.opt.ifBlank { "output" }, "Pilih aksi audio") { act ->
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
                            if (s.name.isBlank() && s.v.isBlank()) "Pilih perangkat output audio PC" else s.name.ifBlank { s.v },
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
                            placeholder = "Nama aplikasi (mis. Spotify, Discord, Chrome)",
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
                OptionDropdown(CLIPBOARD_ACTIONS, s.opt.ifBlank { "paste" }, "Pilih mode clipboard") { act ->
                    onChange(s.copy(opt = act))
                }
                V2TextField(
                    value = s.v,
                    onValueChange = { onChange(s.copy(v = it)) },
                    placeholder = "Teks untuk disalin / ditempel instan…",
                    bg = Surf2,
                    height = 44.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
            "template" -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                V2SegmentedControl(
                    options = listOf("Ketik", "Tempel instan"),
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
                    placeholder = "Contoh: Laporan {date} {time}",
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
                Pill("Tekan Enter otomatis", s.key == "enter", compact = true, unselectedBg = Surf2) {
                    onChange(s.copy(key = if (s.key == "enter") "" else "enter"))
                }
            }
            "file" -> Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OptionDropdown(FILE_ACTIONS, s.opt.ifBlank { "open" }, "Pilih aksi file/skrip") { act ->
                    onChange(s.copy(opt = act))
                }
                V2TextField(
                    value = s.v,
                    onValueChange = { onChange(s.copy(v = it)) },
                    placeholder = if (s.opt.startsWith("ps")) "Perintah / path skrip PowerShell…" else "C:\\Folder\\file.pdf",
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
                    if (s.name.isBlank()) "Pilih macro yang akan dipanggil" else "Macro: ${s.name}",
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
                    placeholder = "https://alamat-webhook-atau-smarthome…",
                    bg = Surf2,
                    height = 44.dp,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                if (s.opt.equals("POST", ignoreCase = true) || s.opt.equals("PUT", ignoreCase = true)) {
                    V2TextField(
                        value = s.key,
                        onValueChange = { onChange(s.copy(key = it)) },
                        placeholder = "Body JSON / teks (opsional)",
                        bg = Surf2,
                        height = 42.dp,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                V2TextField(
                    value = s.name,
                    onValueChange = { onChange(s.copy(name = it)) },
                    placeholder = "Header opsional (mis. Authorization: Bearer xxx)",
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
                placeholder = "Tombol (A-Z, 0-9, simbol)",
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
                    Text("Khusus", color = AccentTint, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    SPECIAL_KEYS.forEach { k ->
                        DropdownMenuItem(text = { Text(k) }, onClick = { onChange(mods, k); open = false })
                    }
                }
            }
        }
        if (key.isNotEmpty() && canonicalKey(key) == null) {
            Text("Tombol tidak dikenal. Pakai satu huruf, angka, simbol, atau pilih \"Khusus\".", color = Danger, fontSize = 12.sp)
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
            Text(if (initial == null) "Hotkey baru" else "Ubah hotkey", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            V2TextField(
                value = title,
                onValueChange = { title = it.take(24) },
                placeholder = "Nama tombol",
                bg = Surf,
                modifier = Modifier.fillMaxWidth(),
            )
            HotkeyEditor(mods, key) { m, k -> mods = m; key = k }
            if (ck != null) {
                Text("Akan menekan: ${comboText(mods, ck)}", color = AccentTint, fontSize = 13.sp, fontWeight = FontWeight.Medium)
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
                    Text("Batal", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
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
                    Text("Simpan", color = if (ck != null) Ink else Muted, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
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
                    Text("Hapus hotkey", color = Danger, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}
