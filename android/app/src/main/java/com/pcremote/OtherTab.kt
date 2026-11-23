package com.pcremote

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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Headphones
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Speaker
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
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
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.UUID

@Composable
fun OtherTab() {
    var sec by rememberSaveable { mutableIntStateOf(0) }
    Column(Modifier.fillMaxSize()) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Pill("App Mixer", sec == 0) { sec = 0 }
            Pill("Macro", sec == 1) { sec = 1 }
            Pill("Hotkey", sec == 2) { sec = 2 }
        }
        when (sec) {
            0 -> MixerSection()
            1 -> MacroSection()
            else -> HotkeySection()
        }
    }
}

// ============================================================ App Mixer
@Composable
private fun MixerSection() {
    val c = Core.conn
    val items by c.mixer.collectAsStateWithLifecycle()
    val outputs by c.outputs.collectAsStateWithLifecycle()
    LaunchedEffect(Unit) {
        while (true) {
            c.send("mixer.get")
            delay(2000)
        }
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(top = 8.dp, bottom = 16.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        if (outputs.isNotEmpty()) {
            Column(
                Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Surf).padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Icon(Icons.Default.Speaker, null, tint = Ink, modifier = Modifier.size(18.dp))
                    Text("Perangkat Output Audio PC", color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                }
                outputs.forEach { out ->
                    val isHeadset = out.name.contains("head", ignoreCase = true) || out.name.contains("buds", ignoreCase = true) || out.name.contains("airpods", ignoreCase = true)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (out.active) Ink else Surf2)
                            .clickable {
                                if (!out.active) {
                                    c.setAudioOutput(out.id)
                                    Core.toasts.tryEmit("Output audio: ${out.name}")
                                }
                            }
                            .padding(horizontal = 12.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Icon(
                            if (isHeadset) Icons.Default.Headphones else Icons.Default.Speaker,
                            null,
                            tint = if (out.active) Bg else Ink,
                            modifier = Modifier.size(18.dp),
                        )
                        Text(
                            out.name,
                            color = if (out.active) Bg else Ink,
                            fontWeight = if (out.active) FontWeight.SemiBold else FontWeight.Normal,
                            fontSize = 13.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f),
                        )
                        if (out.active) {
                            Icon(Icons.Default.Check, null, tint = Bg, modifier = Modifier.size(18.dp))
                        }
                    }
                }
            }
        }
        if (items.isEmpty()) {
            Text("Belum ada aplikasi yang memutar suara.", color = Muted, fontSize = 13.sp)
        }
        items.forEach { m -> key(m.pid) { MixerRow(m) } }
    }
}

@Composable
private fun MixerRow(m: MixerItem) {
    val c = Core.conn
    var local by remember { mutableStateOf<Float?>(null) }
    var last by remember { mutableLongStateOf(0L) }
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(18.dp)).background(Surf).padding(horizontal = 14.dp, vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(m.name, color = Ink, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${(local ?: m.vol.toFloat()).toInt()}%", color = Muted, fontSize = 13.sp)
            IconButton(onClick = { c.mixerSet(m.pid, mute = !m.muted) }) {
                Icon(if (m.muted) Icons.Default.VolumeOff else Icons.Default.VolumeUp, null, tint = if (m.muted) Danger else Ink)
            }
        }
        Slider(
            value = local ?: m.vol.toFloat(),
            onValueChange = {
                local = it
                val t = android.os.SystemClock.elapsedRealtime()
                if (t - last > 80) { last = t; c.mixerSet(m.pid, vol = it.toInt()) }
            },
            onValueChangeFinished = {
                local?.let { c.mixerSet(m.pid, vol = it.toInt()) }
                local = null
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

private val QUICK_FOLDERS = listOf("Kerja", "Coding", "Media", "Gaming", "Stream")

private fun validStep(s: Step): Boolean = when (s.kind) {
    "launch" -> s.v.isNotBlank()
    "url" -> s.v.startsWith("http://") || s.v.startsWith("https://")
    "text" -> s.v.isNotEmpty()
    "key" -> canonicalKey(s.key) != null
    "cmd" -> s.v.isNotBlank()
    "sys" -> SYS_ACTIONS.any { it.first == s.v }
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
    else -> "Jeda ${s.ms} ms"
}

@Composable
private fun FolderPill(name: String, count: Int, selected: Boolean, onClick: () -> Unit) {
    Row(
        Modifier
            .height(40.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(if (selected) Ink else Surf)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Icon(Icons.Default.Folder, null, tint = if (selected) Bg else Ink, modifier = Modifier.size(16.dp))
        Text("$name ($count)", color = if (selected) Bg else Ink, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, softWrap = false)
    }
}

@Composable
private fun MacroSection() {
    val macros by Core.store.macros.collectAsStateWithLifecycle(initialValue = emptyList())
    val prog by Core.conn.macroProg.collectAsStateWithLifecycle()
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf<Macro?>(null) }
    var creating by remember { mutableStateOf(false) }
    var curFolder by rememberSaveable { mutableStateOf("") }

    val folders = remember(macros) {
        macros.map { it.folder.trim() }.filter { it.isNotEmpty() }.distinct().sorted()
    }
    LaunchedEffect(folders) {
        if (curFolder.isNotEmpty() && curFolder !in folders) curFolder = ""
    }
    val visibleMacros = remember(macros, curFolder) {
        if (curFolder.isEmpty()) macros else macros.filter { it.folder.trim().equals(curFolder, ignoreCase = true) }
    }

    Column(Modifier.fillMaxSize().padding(top = 8.dp)) {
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
        if (folders.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Pill("Semua (${macros.size})", curFolder.isEmpty()) { curFolder = "" }
                folders.forEach { f ->
                    val count = macros.count { it.folder.trim().equals(f, ignoreCase = true) }
                    FolderPill(f, count, curFolder.equals(f, ignoreCase = true)) { curFolder = f }
                }
            }
        }
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(top = 4.dp, bottom = 24.dp),
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            items(visibleMacros, key = { it.id }) { m ->
                val isRunning = prog.running && prog.id == m.id
                val sub = if (isRunning) {
                    "Berjalan · ${prog.step}/${prog.totalSteps}"
                } else {
                    buildString {
                        if (m.folder.isNotBlank() && curFolder.isEmpty()) append("${m.folder} · ")
                        append("${m.steps.size} langkah")
                        if (m.repeat > 1) append(" · ${m.repeat}×")
                    }
                }
                Tile(m.name, Icons.Default.Bolt, Modifier.height(96.dp), active = isRunning, sub = sub, onLong = { editing = m }) {
                    if (isRunning) {
                        Core.conn.macroCancel()
                        Core.toasts.tryEmit("Macro dihentikan")
                    } else {
                        Core.conn.macroRun(m)
                        Core.toasts.tryEmit("Menjalankan ${m.name}…")
                    }
                }
            }
            item(key = "add_macro") { Tile("Macro baru", Icons.Default.Add, Modifier.height(96.dp)) { creating = true } }
        }
    }

    if (creating || editing != null) {
        val cur = editing
        MacroEditor(
            initial = cur,
            onSave = { m ->
                scope.launch {
                    Core.store.setMacros(if (macros.any { it.id == m.id }) macros.map { if (it.id == m.id) m else it } else macros + m)
                }
                creating = false; editing = null
            },
            onDelete = if (cur != null) ({
                scope.launch { Core.store.setMacros(macros.filter { it.id != cur.id }) }
                creating = false; editing = null
            }) else null,
            onDismiss = { creating = false; editing = null },
        )
    }
}

private data class EditStep(val uid: String = UUID.randomUUID().toString(), val step: Step)

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun MacroEditor(initial: Macro?, onSave: (Macro) -> Unit, onDelete: (() -> Unit)?, onDismiss: () -> Unit) {
    var name by remember { mutableStateOf(initial?.name ?: "") }
    var folder by remember { mutableStateOf(initial?.folder ?: "") }
    var repeat by remember { mutableIntStateOf(initial?.repeat ?: 1) }
    val steps = remember {
        mutableStateListOf<EditStep>().also { l ->
            initial?.steps?.forEach { l.add(EditStep(step = it)) }
        }
    }
    var pick by remember { mutableIntStateOf(-1) }
    val listState = rememberLazyListState()
    var addedCount by remember { mutableIntStateOf(0) }

    LaunchedEffect(addedCount) {
        if (addedCount > 0 && steps.isNotEmpty()) listState.animateScrollToItem(steps.lastIndex)
    }

    fun addStep(s: Step) {
        steps.add(EditStep(step = s))
        addedCount++
    }

    val canSave = steps.isNotEmpty() && steps.all { validStep(it.step) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(Modifier.fillMaxSize(), color = Bg) {
            Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().padding(horizontal = 16.dp, vertical = 12.dp)) {
                Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        if (initial == null) "Macro baru" else "Ubah macro",
                        style = MaterialTheme.typography.titleLarge, color = Ink,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(onClick = onDismiss) { Text("Batal") }
                    Button(
                        enabled = canSave,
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
                    ) { Text("Simpan") }
                }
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
                    Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Folder:", color = Muted, fontSize = 12.sp)
                    QUICK_FOLDERS.forEach { f ->
                        Pill(f, folder.equals(f, ignoreCase = true)) {
                            folder = if (folder.equals(f, ignoreCase = true)) "" else f
                        }
                    }
                    Text(" · Ulangi:", color = Muted, fontSize = 12.sp)
                    listOf(1, 2, 3, 5, 10).forEach { r ->
                        Pill("${r}×", repeat == r) { repeat = r }
                    }
                }
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Surf)
                        .padding(12.dp),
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
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Pill("+ Aplikasi", false) { addStep(Step("launch")) }
                        Pill("+ URL", false) { addStep(Step("url", v = "https://")) }
                        Pill("+ Hotkey", false) { addStep(Step("key", mods = listOf("ctrl"))) }
                        Pill("+ Teks", false) { addStep(Step("text")) }
                        Pill("+ Perintah", false) { addStep(Step("cmd")) }
                        Pill("+ Sistem/Media", false) { addStep(Step("sys", v = "playpause", ms = 50)) }
                        Pill("+ Jeda", false) { addStep(Step("delay", ms = 1000)) }
                    }
                }
                LazyColumn(
                    state = listState,
                    modifier = Modifier.weight(1f).fillMaxWidth().padding(top = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(top = 4.dp, bottom = 48.dp),
                ) {
                    if (steps.isEmpty()) {
                        item(key = "empty") {
                            Text(
                                "Belum ada langkah. Pilih salah satu tombol di atas untuk menambahkan aksi.",
                                color = Muted, fontSize = 13.sp, modifier = Modifier.padding(vertical = 12.dp),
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
                        )
                    }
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
    onChange: (Step) -> Unit, onDelete: () -> Unit, onMove: (Int) -> Unit, onPickApp: () -> Unit,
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
private fun HotkeySection() {
    val keys by Core.store.hotkeys.collectAsStateWithLifecycle(initialValue = emptyList())
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf<Hotkey?>(null) }
    var creating by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().padding(top = 8.dp)) {
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(top = 4.dp, bottom = 24.dp),
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            items(keys) { h ->
                Tile(h.label, Icons.Default.Keyboard, Modifier.height(96.dp), sub = comboText(h.mods, h.key), onLong = { editing = h }) {
                    Core.conn.combo(h.key, *h.mods.toTypedArray())
                }
            }
            item(key = "add_hotkey") { Tile("Hotkey baru", Icons.Default.Add, Modifier.height(96.dp)) { creating = true } }
        }
    }

    if (creating || editing != null) {
        val cur = editing
        HotkeyDialog(
            initial = cur,
            onSave = { h ->
                scope.launch { Core.store.setHotkeys(if (cur != null) keys.map { if (it == cur) h else it } else keys + h) }
                creating = false; editing = null
            },
            onDelete = if (cur != null) ({
                scope.launch { Core.store.setHotkeys(keys.filter { it != cur }) }
                creating = false; editing = null
            }) else null,
            onDismiss = { creating = false; editing = null },
        )
    }
}

@Composable
private fun HotkeyDialog(initial: Hotkey?, onSave: (Hotkey) -> Unit, onDelete: (() -> Unit)?, onDismiss: () -> Unit) {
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
