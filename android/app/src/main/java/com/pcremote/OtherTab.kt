package com.pcremote

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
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
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID

// ============================================================ App Volume Mixer (Real-Time Semua Output, tampil di bawah Volume Musik)
@Composable
fun AppMixerPanel(narrow: Boolean = false) {
    val c = Core.conn
    val st by c.state.collectAsStateWithLifecycle()
    val items by c.mixer.collectAsStateWithLifecycle()

    LaunchedEffect(st) {
        if (st is Conn.Online) c.watchMixer(true)
    }
    DisposableEffect(Unit) {
        c.watchMixer(true)
        onDispose { c.watchMixer(false) }
    }

    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(if (narrow) 6.dp else 8.dp),
    ) {
        if (items.isEmpty()) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(Surf)
                    .padding(horizontal = 14.dp, vertical = 14.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text("Belum ada aplikasi yang memutar suara.", color = Muted, fontSize = 13.sp)
            }
        } else {
            items.forEach { m -> key("${m.name}_${m.devId}") { MixerRow(m, narrow = narrow) } }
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

    Column(modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Surf).padding(horizontal = if (narrow) 10.dp else 14.dp, vertical = if (narrow) 6.dp else 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(m.name, color = Ink, fontWeight = FontWeight.Medium, fontSize = if (narrow) 13.sp else 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (m.dev.isNotBlank()) {
                    Text(m.dev, color = Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            Text("${shown.toInt()}%", color = Muted, fontSize = if (narrow) 12.sp else 13.sp)
            IconButton(onClick = { c.mixerSet(m, mute = !m.muted) }, modifier = if (narrow) Modifier.size(36.dp) else Modifier) {
                Icon(if (m.muted) Icons.Default.VolumeOff else Icons.Default.VolumeUp, null, tint = if (m.muted) Danger else Ink)
            }
        }
        Slider(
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
            colors = sliderColors(),
        )
    }
}

// ============================================================ Macro
private val SYS_ACTIONS = listOf(
    "playpause" to "Play / Pause Media",
    "next" to "Lagu / Video Berikutnya",
    "prev" to "Lagu / Video Sebelumnya",
    "mute" to "Mute / Unmute Audio PC",
    "mic_toggle" to "Mute / Unmute Mikrofon PC",
    "vol_set" to "Set Volume PC (%)",
    "bright_set" to "Set Kecerahan Layar (%)",
    "win_switch" to "Pindah Jendela (Alt+Tab)",
    "desktop" to "Tampilkan Desktop",
    "lock" to "Kunci Layar PC (Lock)",
    "sleep" to "Tidurkan PC (Sleep)",
)

private val QUICK_FOLDERS = listOf("Soundboard", "Kerja", "Coding", "Media", "Gaming")

private fun validStep(s: Step): Boolean = when (s.kind) {
    "launch" -> s.v.isNotBlank()
    "url" -> s.v.startsWith("http://") || s.v.startsWith("https://")
    "text" -> s.v.isNotEmpty()
    "key" -> canonicalKey(s.key) != null
    "cmd" -> s.v.isNotBlank()
    "sys" -> SYS_ACTIONS.any { it.first == s.v }
    "sound" -> s.v.isNotBlank()
    "delay" -> true
    else -> false
}

private fun stepLabel(s: Step): String = when (s.kind) {
    "launch" -> "Buka " + s.name.ifBlank { "aplikasi" }
    "url" -> "Buka " + s.v
    "text" -> if (s.key == "enter") "Ketik teks + Enter" else "Ketik teks"
    "key" -> "Hotkey " + comboText(s.mods, s.key)
    "cmd" -> "Perintah: " + s.v.take(28)
    "sys" -> {
        val label = SYS_ACTIONS.firstOrNull { it.first == s.v }?.second ?: s.v
        if (s.v == "vol_set" || s.v == "bright_set") "$label (${s.ms.coerceIn(0, 100)}%)" else label
    }
    "sound" -> "Suara: " + s.name.ifBlank { "pilih file" }
    else -> "Jeda ${s.ms} ms"
}

@Composable
private fun FolderPill(name: String, count: Int, selected: Boolean, compact: Boolean = false, onClick: () -> Unit) {
    Row(
        Modifier
            .height(if (compact) 30.dp else 40.dp)
            .clip(RoundedCornerShape(if (compact) 15.dp else 20.dp))
            .background(if (selected) Ink else Surf)
            .clickable(onClick = onClick)
            .padding(horizontal = if (compact) 12.dp else 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Icon(Icons.Default.Folder, null, tint = if (selected) Bg else Ink, modifier = Modifier.size(if (compact) 14.dp else 16.dp))
        Text("$name ($count)", color = if (selected) Bg else Ink, fontSize = if (compact) 12.sp else 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false)
    }
}

@Composable
fun MacroSection() {
    val macros by Core.store.macros.collectAsStateWithLifecycle(initialValue = emptyList())
    val prog by Core.conn.macroProg.collectAsStateWithLifecycle()
    val wide = isWideLayout()
    val narrow = isNarrowPane()
    val compact = isCompactChrome()
    var curFolder by rememberSaveable { mutableStateOf("") }

    val folders = remember(macros) {
        macros.map { it.folder.trim() }.filter { it.isNotEmpty() }.distinct().sorted()
    }
    val hasSoundMacros = remember(macros) {
        macros.any { m -> m.steps.any { it.kind == "sound" } }
    }
    LaunchedEffect(folders) {
        if (curFolder.isNotEmpty() && curFolder !in folders) curFolder = ""
    }
    val visibleMacros = remember(macros, curFolder) {
        if (curFolder.isEmpty()) macros else macros.filter { it.folder.trim().equals(curFolder, ignoreCase = true) }
    }

    Column(Modifier.fillMaxSize().padding(top = if (compact) 4.dp else 6.dp)) {
        if (prog.running) {
            val totalOps = (prog.totalSteps * prog.totalLoops).coerceAtLeast(1)
            val doneOps = ((prog.loop - 1).coerceAtLeast(0) * prog.totalSteps + prog.step).coerceIn(0, totalOps)
            val fraction = doneOps.toFloat() / totalOps.toFloat()
            Column(
                Modifier
                    .fillMaxWidth()
                    .padding(bottom = 10.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Surf)
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Bolt, null, tint = Good, modifier = Modifier.size(18.dp))
                    Column(Modifier.weight(1f).padding(horizontal = 8.dp)) {
                        Text(prog.name.ifBlank { "Macro" }, color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        val stepInfo = buildString {
                            append("Langkah ${prog.step}/${prog.totalSteps}")
                            if (prog.totalLoops > 1) append(" · Putaran ${prog.loop}/${prog.totalLoops}")
                            if (prog.label.isNotBlank()) append(" · ${prog.label}")
                        }
                        Text(stepInfo, color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(12.dp))
                            .background(Surf2)
                            .clickable {
                                Core.conn.macroCancel()
                                Core.toasts.tryEmit("Macro dihentikan")
                            }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(Icons.Default.Stop, null, tint = Danger, modifier = Modifier.size(16.dp))
                        Text("Stop", color = Danger, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                LinearProgressIndicator(
                    progress = { fraction },
                    modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(3.dp)),
                    color = Ink,
                    trackColor = Surf2,
                )
            }
        }
        if (folders.isNotEmpty() || hasSoundMacros) {
            Row(
                Modifier.fillMaxWidth().padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (folders.isNotEmpty()) {
                        Pill("Semua (${macros.size})", curFolder.isEmpty(), compact = narrow) { curFolder = "" }
                        folders.forEach { f ->
                            val count = macros.count { it.folder.trim().equals(f, ignoreCase = true) }
                            FolderPill(f, count, curFolder.equals(f, ignoreCase = true), compact = narrow) { curFolder = f }
                        }
                    } else {
                        Text("Soundboard", color = Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 4.dp))
                    }
                }
                if (hasSoundMacros) {
                    Row(
                        Modifier
                            .height(if (narrow) 30.dp else 36.dp)
                            .clip(RoundedCornerShape(if (narrow) 12.dp else 14.dp))
                            .background(Surf2)
                            .clickable {
                                Core.conn.stopSounds()
                                Core.toasts.tryEmit("Semua suara dihentikan")
                            }
                            .padding(horizontal = if (narrow) 8.dp else 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(Icons.Default.Stop, "Stop suara", tint = Danger, modifier = Modifier.size(if (narrow) 14.dp else 16.dp))
                        Text("Stop", color = Danger, fontSize = if (narrow) 11.5.sp else 12.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    }
                }
            }
        }
        LazyVerticalGrid(
            columns = GridCells.Fixed(if (wide) 3 else 2),
            horizontalArrangement = Arrangement.spacedBy(if (narrow) 8.dp else if (compact) 10.dp else 12.dp),
            verticalArrangement = Arrangement.spacedBy(if (narrow) 8.dp else if (compact) 10.dp else 12.dp),
            contentPadding = PaddingValues(top = 4.dp, bottom = if (compact) 14.dp else 24.dp),
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            items(visibleMacros, key = { it.id }) { m ->
                val isRunning = prog.running && prog.id == m.id
                val isPureSound = m.steps.size == 1 && m.steps[0].kind == "sound"
                val hasSound = m.steps.any { it.kind == "sound" }
                val sub = if (isRunning) {
                    "Berjalan · ${prog.step}/${prog.totalSteps}"
                } else if (isPureSound) {
                    buildString {
                        if (m.folder.isNotBlank() && curFolder.isEmpty()) append("${m.folder} · ")
                        append("Suara ${m.steps[0].ms.coerceIn(0, 100)}%")
                    }
                } else {
                    buildString {
                        if (m.folder.isNotBlank() && curFolder.isEmpty()) append("${m.folder} · ")
                        append("${m.steps.size} langkah")
                        if (m.repeat > 1) append(" · ${m.repeat}×")
                    }
                }
                Tile(
                    label = m.name,
                    icon = if (hasSound) Icons.Default.VolumeUp else Icons.Default.Bolt,
                    modifier = Modifier.height(if (narrow) 74.dp else if (compact) 80.dp else 96.dp),
                    active = isRunning,
                    sub = sub,
                    onLong = {
                        Core.editingMacro.value = m
                        Core.macroEditorOpen.value = true
                    },
                ) {
                    if (isRunning && !isPureSound) {
                        Core.conn.macroCancel()
                        Core.toasts.tryEmit("Macro dihentikan")
                    } else {
                        Core.conn.macroRun(m)
                        Core.toasts.tryEmit(if (isPureSound) "Memutar ${m.name}…" else "Menjalankan ${m.name}…")
                    }
                }
            }
            item(key = "add_macro") {
                Tile("Macro baru", Icons.Default.Add, Modifier.height(if (narrow) 74.dp else if (compact) 80.dp else 96.dp)) {
                    Core.editingMacro.value = null
                    Core.macroEditorOpen.value = true
                }
            }
        }
    }
}

/**
 * Host layar penuh Macro Editor yang dirender langsung di dalam MainActivity (bukan Dialog)
 * sehingga bebas dari pergeseran camera cutout / potongan sisi kanan pada mode landscape.
 */
@Composable
fun MacroEditorHost() {
    val macros by Core.store.macros.collectAsStateWithLifecycle(initialValue = emptyList())
    val scope = rememberCoroutineScope()
    val cur = Core.editingMacro.value
    fun close() {
        Core.macroEditorOpen.value = false
        Core.editingMacro.value = null
    }
    key(cur?.id ?: "new_macro") {
        MacroEditorScreen(
            initial = cur,
            onSave = { m ->
                scope.launch {
                    Core.store.setMacros(if (macros.any { it.id == m.id }) macros.map { if (it.id == m.id) m else it } else macros + m)
                }
                close()
            },
            onDelete = if (cur != null) ({
                scope.launch { Core.store.setMacros(macros.filter { it.id != cur.id }) }
                close()
            }) else null,
            onDismiss = ::close,
        )
    }
}

private data class EditStep(val uid: String = UUID.randomUUID().toString(), val step: Step)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MacroEditorScreen(initial: Macro?, onSave: (Macro) -> Unit, onDelete: (() -> Unit)?, onDismiss: () -> Unit) {
    BackHandler(onBack = onDismiss)

    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var folder by remember { mutableStateOf(initial?.folder ?: "") }
    var repeat by remember { mutableIntStateOf(initial?.repeat ?: 1) }
    val steps = remember {
        mutableStateListOf<EditStep>().also { l ->
            initial?.steps?.forEach { l.add(EditStep(step = it)) }
        }
    }
    var pick by remember { mutableIntStateOf(-1) }
    var pickSound by remember { mutableIntStateOf(-1) }
    var importingSound by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    var addedCount by remember { mutableIntStateOf(0) }
    val landscape = isLandscape()

    val soundPicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        val idx = pickSound
        pickSound = -1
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
            // Di portrait index 0 adalah formPanel, jadi target scroll = steps.size
            listState.animateScrollToItem(if (landscape) steps.lastIndex else steps.size)
        }
    }

    fun addStep(s: Step) {
        steps.add(EditStep(step = s))
        addedCount++
    }

    val canSave = !importingSound && steps.isNotEmpty() && steps.all { validStep(it.step) }

    val formPanel: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(if (landscape) 8.dp else 10.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    value = name, onValueChange = { name = it }, label = { Text("Nama macro") },
                    singleLine = true, modifier = Modifier.weight(1.2f),
                )
                OutlinedTextField(
                    value = folder, onValueChange = { folder = it.take(20) }, label = { Text("Folder / Grup") },
                    singleLine = true, modifier = Modifier.weight(1f),
                )
            }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text("Folder:", color = Muted, fontSize = 12.sp)
                QUICK_FOLDERS.forEach { f ->
                    Pill(f, folder.equals(f, ignoreCase = true), compact = true) {
                        folder = if (folder.equals(f, ignoreCase = true)) "" else f
                    }
                }
                Text(" · Ulangi:", color = Muted, fontSize = 12.sp)
                listOf(1, 2, 3, 5, 10).forEach { r ->
                    Pill("${r}×", repeat == r, compact = true) { repeat = r }
                }
            }
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(16.dp))
                    .background(Surf)
                    .padding(if (landscape) 10.dp else 12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Tambah langkah", color = Muted, fontSize = 12.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                    if (onDelete != null) {
                        TextButton(
                            onClick = onDelete,
                            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 0.dp),
                        ) { Text("Hapus macro", color = Danger, fontSize = 13.sp) }
                    }
                }
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(if (landscape) 6.dp else 8.dp),
                    verticalArrangement = Arrangement.spacedBy(if (landscape) 6.dp else 8.dp),
                ) {
                    Pill("+ Aplikasi", false, compact = landscape, unselectedBg = Surf2) { addStep(Step("launch")) }
                    Pill("+ URL", false, compact = landscape, unselectedBg = Surf2) { addStep(Step("url", v = "https://")) }
                    Pill("+ Hotkey", false, compact = landscape, unselectedBg = Surf2) { addStep(Step("key", mods = listOf("ctrl"))) }
                    Pill("+ Teks", false, compact = landscape, unselectedBg = Surf2) { addStep(Step("text")) }
                    Pill("+ Perintah", false, compact = landscape, unselectedBg = Surf2) { addStep(Step("cmd")) }
                    Pill("+ Sistem", false, compact = landscape, unselectedBg = Surf2) { addStep(Step("sys", v = "playpause", ms = 50)) }
                    Pill("+ Suara", false, compact = landscape, unselectedBg = Surf2) { addStep(Step("sound", ms = 100)) }
                    Pill("+ Jeda", false, compact = landscape, unselectedBg = Surf2) { addStep(Step("delay", ms = 1000)) }
                }
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .background(Bg)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 16.dp, vertical = if (landscape) 4.dp else 8.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(bottom = if (landscape) 6.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            IconButton(onClick = onDismiss, modifier = Modifier.size(36.dp)) {
                Icon(Icons.Default.ArrowBack, "Tutup", tint = Ink)
            }
            Text(
                if (initial == null) "Macro baru" else "Ubah macro",
                style = if (landscape) MaterialTheme.typography.titleMedium else MaterialTheme.typography.titleLarge,
                color = Ink,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (importingSound) {
                CircularProgressIndicator(color = Ink, strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
            }
            Button(
                enabled = canSave,
                contentPadding = PaddingValues(horizontal = 16.dp, vertical = 6.dp),
                onClick = {
                    val clean = steps.map { it.step }.filter { validStep(it) }.map { st ->
                        if (st.kind == "key") st.copy(key = canonicalKey(st.key) ?: st.key, mods = sortMods(st.mods)) else st
                    }
                    onSave(Macro(initial?.id ?: UUID.randomUUID().toString(), name.ifBlank { "Macro" }, clean, folder.trim(), repeat.coerceIn(1, 50)))
                },
                colors = ButtonDefaults.buttonColors(
                    containerColor = Ink, contentColor = Bg,
                    disabledContainerColor = Surf2, disabledContentColor = Muted,
                ),
            ) { Text("Simpan", maxLines = 1) }
        }

        if (landscape) {
            Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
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
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(top = 2.dp, bottom = 36.dp),
                ) {
                    if (steps.isEmpty()) {
                        item(key = "empty") {
                            Box(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Surf).padding(16.dp),
                            ) {
                                Text(
                                    "Belum ada langkah. Pilih salah satu tombol di kiri (termasuk + Suara untuk soundboard PC).",
                                    color = Muted, fontSize = 13.sp,
                                )
                            }
                        }
                    }
                    itemsIndexed(steps, key = { _, item -> item.uid }) { i, item ->
                        StepRow(
                            s = item.step, index = i, last = i == steps.lastIndex,
                            onChange = { steps[i] = item.copy(step = it) },
                            onDelete = { steps.removeAt(i) },
                            onMove = { d ->
                                val j = i + d
                                if (j in steps.indices) {
                                    val t = steps[i]; steps[i] = steps[j]; steps[j] = t
                                }
                            },
                            onPickApp = { pick = i },
                            onPickSound = {
                                pickSound = i
                                soundPicker.launch(arrayOf("audio/*"))
                            },
                        )
                    }
                }
            }
        } else {
            LazyColumn(
                state = listState,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
                contentPadding = PaddingValues(top = 2.dp, bottom = 48.dp),
            ) {
                item(key = "form") { formPanel() }
                if (steps.isEmpty()) {
                    item(key = "empty") {
                        Text(
                            "Belum ada langkah. Pilih salah satu tombol di atas (termasuk + Suara untuk soundboard PC).",
                            color = Muted, fontSize = 13.sp, modifier = Modifier.padding(vertical = 10.dp),
                        )
                    }
                }
                itemsIndexed(steps, key = { _, item -> item.uid }) { i, item ->
                    StepRow(
                        s = item.step, index = i, last = i == steps.lastIndex,
                        onChange = { steps[i] = item.copy(step = it) },
                        onDelete = { steps.removeAt(i) },
                        onMove = { d ->
                            val j = i + d
                            if (j in steps.indices) {
                                val t = steps[i]; steps[i] = steps[j]; steps[j] = t
                            }
                        },
                        onPickApp = { pick = i },
                        onPickSound = {
                            pickSound = i
                            soundPicker.launch(arrayOf("audio/*"))
                        },
                    )
                }
            }
        }
    }

    if (pick >= 0) {
        AppPickerDialog(
            selected = emptySet(),
            onPick = { a ->
                if (pick in steps.indices) steps[pick] = steps[pick].copy(step = steps[pick].step.copy(v = a.id, name = a.name))
                pick = -1
            },
            onDismiss = { pick = -1 },
        )
    }
}

@Composable
private fun StepRow(
    s: Step, index: Int, last: Boolean,
    onChange: (Step) -> Unit, onDelete: () -> Unit, onMove: (Int) -> Unit,
    onPickApp: () -> Unit, onPickSound: () -> Unit,
) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Surf).padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${index + 1}. " + stepLabel(s), color = Ink, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            IconButton(onClick = { onMove(-1) }, enabled = index > 0) { Icon(Icons.Default.ArrowUpward, "Naik", tint = if (index > 0) Ink else Line) }
            IconButton(onClick = { onMove(1) }, enabled = !last) { Icon(Icons.Default.ArrowDownward, "Turun", tint = if (!last) Ink else Line) }
            IconButton(onClick = onDelete) { Icon(Icons.Default.Delete, "Hapus langkah", tint = Danger) }
        }
        when (s.kind) {
            "launch" -> OutlinedButton(onClick = onPickApp) { Text(if (s.name.isBlank()) "Pilih aplikasi dari PC" else "Ganti aplikasi (${s.name})") }
            "url" -> OutlinedTextField(value = s.v, onValueChange = { onChange(s.copy(v = it)) }, label = { Text("Alamat (http/https)") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
            "text" -> Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                OutlinedTextField(value = s.v, onValueChange = { onChange(s.copy(v = it)) }, label = { Text("Teks yang diketik") }, modifier = Modifier.fillMaxWidth())
                FilterChip(
                    selected = s.key == "enter",
                    onClick = { onChange(s.copy(key = if (s.key == "enter") "" else "enter")) },
                    label = { Text("Tekan Enter otomatis setelah mengetik") },
                    colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Ink, selectedLabelColor = Bg),
                )
            }
            "key" -> HotkeyEditor(s.mods, s.key) { m, k -> onChange(s.copy(mods = m, key = k)) }
            "cmd" -> OutlinedTextField(
                value = s.v,
                onValueChange = { onChange(s.copy(v = it)) },
                label = { Text("Perintah CMD / PowerShell (mis. notepad, calc, code .)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth(),
            )
            "sys" -> {
                var openSys by remember { mutableStateOf(false) }
                val curLabel = SYS_ACTIONS.firstOrNull { it.first == s.v }?.second ?: "Pilih aksi sistem"
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box {
                        OutlinedButton(onClick = { openSys = true }) { Text(curLabel) }
                        DropdownMenu(expanded = openSys, onDismissRequest = { openSys = false }) {
                            SYS_ACTIONS.forEach { (id, label) ->
                                DropdownMenuItem(
                                    text = { Text(label) },
                                    onClick = {
                                        onChange(s.copy(v = id, ms = if (s.ms in 0..100) s.ms else 50))
                                        openSys = false
                                    },
                                )
                            }
                        }
                    }
                    if (s.v == "vol_set" || s.v == "bright_set") {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Nilai: ${s.ms.coerceIn(0, 100)}%", color = Ink, fontSize = 13.sp)
                            Slider(
                                value = s.ms.coerceIn(0, 100).toFloat(),
                                onValueChange = { onChange(s.copy(ms = it.toInt())) },
                                valueRange = 0f..100f,
                                colors = sliderColors(),
                                modifier = Modifier.weight(1f),
                            )
                        }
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
                        OutlinedButton(onClick = onPickSound, modifier = Modifier.weight(1f)) {
                            Text(
                                if (s.v.isBlank()) "Pilih file suara (maks 4 MB)" else "Ganti (${s.name.ifBlank { "suara" }})",
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (s.v.isNotBlank()) {
                            Box(
                                Modifier
                                    .size(38.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Ink)
                                    .clickable {
                                        Core.conn.playSoundTest(s.v, vol)
                                        Core.toasts.tryEmit("Memutar ${s.name.ifBlank { "suara" }} di PC…")
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(Icons.Default.PlayArrow, "Tes suara di PC", tint = Bg, modifier = Modifier.size(20.dp))
                            }
                            Box(
                                Modifier
                                    .size(38.dp)
                                    .clip(RoundedCornerShape(12.dp))
                                    .background(Surf2)
                                    .clickable { Core.conn.stopSounds() },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(Icons.Default.Stop, "Stop suara", tint = Danger, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                    if (s.v.isNotBlank()) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Text("Volume: $vol%", color = Ink, fontSize = 13.sp)
                            Slider(
                                value = vol.toFloat(),
                                onValueChange = { onChange(s.copy(ms = it.toInt())) },
                                valueRange = 0f..100f,
                                colors = sliderColors(),
                                modifier = Modifier.weight(1f),
                            )
                        }
                    } else {
                        Text(
                            "Mendukung MP3, WAV, M4A, AAC, FLAC, OGG — otomatis dikirim dan diputar di speaker Windows.",
                            color = Muted,
                            fontSize = 11.5.sp,
                        )
                    }
                }
            }
            "delay" -> OutlinedTextField(
                value = s.ms.toString(),
                onValueChange = { t -> onChange(s.copy(ms = t.filter { it.isDigit() }.take(5).toIntOrNull()?.coerceAtMost(60000) ?: 0)) },
                label = { Text("Jeda (milidetik)") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number), modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

// ============================================================ Custom Hotkey Mapper
@Composable
fun HotkeyEditor(mods: List<String>, key: String, onChange: (List<String>, String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            listOf("ctrl" to "Ctrl", "alt" to "Alt", "shift" to "Shift", "win" to "Win").forEach { (id, label) ->
                FilterChip(
                    selected = id in mods,
                    onClick = { onChange(if (id in mods) mods - id else mods + id, key) },
                    label = { Text(label) },
                    colors = FilterChipDefaults.filterChipColors(selectedContainerColor = Ink, selectedLabelColor = Bg),
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = key, onValueChange = { onChange(mods, it.take(12)) },
                label = { Text("Tombol (huruf/angka/simbol)") }, singleLine = true, modifier = Modifier.weight(1f),
            )
            Box {
                OutlinedButton(onClick = { open = true }) { Text("Khusus") }
                DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
                    SPECIAL_KEYS.forEach { k ->
                        DropdownMenuItem(text = { Text(k) }, onClick = { onChange(mods, k); open = false })
                    }
                }
            }
        }
        if (key.isNotEmpty() && canonicalKey(key) == null) Text("Tombol tidak dikenal. Pakai satu huruf, angka, simbol (mis. @, *, /), atau pilih dari \"Khusus\".", color = Danger, fontSize = 12.sp)
    }
}

@Composable
fun HotkeyDialog(initial: Hotkey?, onSave: (Hotkey) -> Unit, onDelete: (() -> Unit)?, onDismiss: () -> Unit) {
    var title by remember { mutableStateOf(initial?.label ?: "") }
    var mods by remember { mutableStateOf(initial?.mods ?: listOf("ctrl")) }
    var key by remember { mutableStateOf(initial?.key ?: "") }
    val ck = canonicalKey(key)

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (initial == null) "Hotkey baru" else "Ubah hotkey") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(value = title, onValueChange = { title = it.take(24) }, label = { Text("Nama tombol") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                HotkeyEditor(mods, key) { m, k -> mods = m; key = k }
                if (ck != null) Text("Akan menekan: " + comboText(mods, ck), color = Muted, fontSize = 13.sp)
            }
        },
        confirmButton = {
            TextButton(enabled = ck != null, onClick = {
                val k = ck ?: return@TextButton
                onSave(Hotkey(title.ifBlank { comboText(mods, k) }, sortMods(mods), k))
            }) { Text("Simpan") }
        },
        dismissButton = {
            Row {
                if (onDelete != null) TextButton(onClick = onDelete) { Text("Hapus", color = Danger) }
                TextButton(onClick = onDismiss) { Text("Batal") }
            }
        },
    )
}
