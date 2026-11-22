package com.pcremote

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.systemBarsPadding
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
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Keyboard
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
        Text("Atur volume tiap aplikasi di PC tanpa mengubah volume yang lain.", color = Muted, fontSize = 13.sp)
        if (items.isEmpty()) {
            Text("Belum ada aplikasi yang memutar suara. Putar sesuatu di PC, daftar akan muncul otomatis.", color = Muted, fontSize = 13.sp)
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
private fun validStep(s: Step): Boolean = when (s.kind) {
    "launch" -> s.v.isNotBlank()
    "url" -> s.v.startsWith("http://") || s.v.startsWith("https://")
    "text" -> s.v.isNotEmpty()
    "key" -> canonicalKey(s.key) != null
    "delay" -> true
    else -> false
}

private fun stepLabel(s: Step): String = when (s.kind) {
    "launch" -> "Buka " + s.name.ifBlank { "aplikasi" }
    "url" -> "Buka " + s.v
    "text" -> "Ketik teks"
    "key" -> "Hotkey " + comboText(s.mods, s.key)
    else -> "Jeda ${s.ms} ms"
}

@Composable
private fun MacroSection() {
    val macros by Core.store.macros.collectAsStateWithLifecycle(initialValue = emptyList())
    val scope = rememberCoroutineScope()
    var editing by remember { mutableStateOf<Macro?>(null) }
    var creating by remember { mutableStateOf(false) }

    Column(Modifier.fillMaxSize().padding(top = 8.dp)) {
        Text("Satu tombol menjalankan rangkaian aksi berurutan dengan jeda. Tekan lama untuk mengubah.", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(bottom = 10.dp))
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(top = 4.dp, bottom = 24.dp),
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            items(macros, key = { it.id }) { m ->
                Tile(m.name, Icons.Default.Bolt, Modifier.height(96.dp), sub = "${m.steps.size} langkah", onLong = { editing = m }) {
                    Core.conn.macroRun(m)
                    Core.toasts.tryEmit("Menjalankan ${m.name}…")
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
                            onSave(Macro(initial?.id ?: UUID.randomUUID().toString(), name.ifBlank { "Macro" }, clean))
                        },
                        colors = ButtonDefaults.buttonColors(
                            containerColor = Ink, contentColor = Bg,
                            disabledContainerColor = Surf2, disabledContentColor = Muted,
                        ),
                    ) { Text("Simpan") }
                }
                OutlinedTextField(
                    value = name, onValueChange = { name = it }, label = { Text("Nama macro") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                Column(
                    Modifier
                        .fillMaxWidth()
                        .padding(top = 10.dp)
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
            "launch" -> OutlinedButton(onClick = onPickApp) { Text(if (s.name.isBlank()) "Pilih aplikasi dari PC" else "Ganti aplikasi") }
            "url" -> OutlinedTextField(value = s.v, onValueChange = { onChange(s.copy(v = it)) }, label = { Text("Alamat (http/https)") }, singleLine = true, keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
            "text" -> OutlinedTextField(value = s.v, onValueChange = { onChange(s.copy(v = it)) }, label = { Text("Teks yang diketik") }, modifier = Modifier.fillMaxWidth())
            "key" -> HotkeyEditor(s.mods, s.key) { m, k -> onChange(s.copy(mods = m, key = k)) }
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
        Text("Buat tombol pintasan sendiri (Ctrl / Alt / Shift / Win + huruf, angka, atau simbol) tanpa mengubah kode PC. Tekan lama untuk mengubah.", color = Muted, fontSize = 13.sp, modifier = Modifier.padding(bottom = 10.dp))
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
