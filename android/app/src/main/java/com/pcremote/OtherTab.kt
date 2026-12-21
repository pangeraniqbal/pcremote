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
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.ArrowUpward
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Timer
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

// ============================================================ Volume Mixer Aplikasi V2 (Bottom Sheet — Figma 788:5578)
@Composable
fun AppMixerDialog(onDismiss: () -> Unit) {
    val c = Core.conn
    val st by c.state.collectAsStateWithLifecycle()
    val items by c.mixer.collectAsStateWithLifecycle()
    val landscape = isLandscape()

    LaunchedEffect(st) {
        if (st is Conn.Online) c.watchMixer(true)
    }
    DisposableEffect(Unit) {
        c.watchMixer(true)
        onDispose { c.watchMixer(false) }
    }

    V2BottomSheet(onDismiss = onDismiss, scrollable = false) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Volume aplikasi", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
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
                        .weight(1f, fill = false)
                        .heightIn(max = 420.dp),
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

// ============================================================ Macro Editor V2 (Figma 788:5131 & 788:5239)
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

private fun normalizeUrl(raw: String): String {
    val t = raw.trim()
    if (t.isEmpty()) return ""
    return if (t.startsWith("http://", ignoreCase = true) || t.startsWith("https://", ignoreCase = true)) t else "https://$t"
}

private fun validStep(s: Step): Boolean = when (s.kind) {
    "launch" -> s.v.isNotBlank()
    "url" -> {
        val u = s.v.trim()
        u.isNotEmpty() && u != "http://" && u != "https://"
    }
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
            listState.animateScrollToItem(if (landscape) steps.lastIndex else steps.size)
        }
    }

    fun addStep(s: Step) {
        steps.add(EditStep(step = s))
        addedCount++
    }

    val canSave = !importingSound && steps.isNotEmpty() && steps.all { validStep(it.step) }

    val deleteBtn: @Composable () -> Unit = {
        if (onDelete != null) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Surf2)
                    .clickable(onClick = onDelete),
                contentAlignment = Alignment.Center,
            ) {
                Text("Hapus macro", color = Danger, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }

    val formPanel: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(if (landscape) 10.dp else 14.dp)) {
            // Kartu Meta terkelompok V2 (Nama, Folder, Ulangi)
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
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    V2SectionLabel("Ulangi")
                    Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        listOf(1, 2, 3, 5, 10).forEach { r ->
                            Pill("${r}×", repeat == r, compact = true, unselectedBg = Surf2) { repeat = r }
                        }
                    }
                }
            }

            // Grid 2×4 Tambah langkah V2
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                V2SectionLabel("Tambah langkah", Modifier.padding(horizontal = 4.dp))
                val tileH = if (landscape) 50.dp else 58.dp
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StepAddTile("Aplikasi", Icons.Default.Apps, Modifier.weight(1f).height(tileH)) { addStep(Step("launch")) }
                    StepAddTile("URL", Icons.Default.OpenInNew, Modifier.weight(1f).height(tileH)) { addStep(Step("url", v = "https://")) }
                    StepAddTile("Hotkey", Icons.Default.Keyboard, Modifier.weight(1f).height(tileH)) { addStep(Step("key", mods = listOf("ctrl"))) }
                    StepAddTile("Teks", Icons.Default.Edit, Modifier.weight(1f).height(tileH)) { addStep(Step("text")) }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StepAddTile("Perintah", Icons.Default.Terminal, Modifier.weight(1f).height(tileH)) { addStep(Step("cmd")) }
                    StepAddTile("Sistem", Icons.Default.Settings, Modifier.weight(1f).height(tileH)) { addStep(Step("sys", v = "playpause", ms = 50)) }
                    StepAddTile("Suara", Icons.Default.VolumeUp, Modifier.weight(1f).height(tileH)) { addStep(Step("sound", ms = 100)) }
                    StepAddTile("Jeda", Icons.Default.Timer, Modifier.weight(1f).height(tileH)) { addStep(Step("delay", ms = 1000)) }
                }
            }

            if (landscape) {
                deleteBtn()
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
        // Header Editor V2: Back lingkaran + Judul + Simpan biru #0A6CDB
        Row(
            Modifier.fillMaxWidth().padding(bottom = if (landscape) 8.dp else 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            V2IconCircleBtn(Icons.Default.ArrowBack, "Tutup", onClick = onDismiss, size = 44.dp)
            Text(
                if (initial == null) "Macro baru" else "Ubah macro",
                color = Ink,
                fontSize = if (landscape) 19.sp else 21.sp,
                fontWeight = FontWeight.Bold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            if (importingSound) {
                CircularProgressIndicator(color = Accent, strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
            }
            Box(
                Modifier
                    .height(42.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(if (canSave) Accent else Surf2)
                    .clickable(enabled = canSave) {
                        val clean = steps.map { it.step }.filter { validStep(it) }.map { st ->
                            when (st.kind) {
                                "key" -> st.copy(key = canonicalKey(st.key) ?: st.key, mods = sortMods(st.mods))
                                "url" -> st.copy(v = normalizeUrl(st.v))
                                else -> st
                            }
                        }
                        if (clean.isEmpty()) return@clickable
                        val defaultName = clean.firstOrNull()?.name?.takeIf { it.isNotBlank() } ?: "Macro"
                        onSave(Macro(initial?.id ?: UUID.randomUUID().toString(), name.trim().ifBlank { defaultName }, clean, folder.trim(), repeat.coerceIn(1, 50)))
                    }
                    .padding(horizontal = 18.dp),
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
                            Box(
                                Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Surf).padding(16.dp),
                            ) {
                                Text("Belum ada langkah. Pilih jenis langkah di kiri (termasuk Suara untuk soundboard PC).", color = Muted, fontSize = 13.5.sp)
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
                verticalArrangement = Arrangement.spacedBy(10.dp),
                contentPadding = PaddingValues(top = 2.dp, bottom = 36.dp),
            ) {
                item(key = "form") { formPanel() }
                if (steps.isNotEmpty()) {
                    item(key = "steps_hdr") { V2SectionLabel("Langkah (${steps.size})", Modifier.padding(horizontal = 4.dp, vertical = 2.dp)) }
                } else {
                    item(key = "empty") {
                        Box(Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).background(Surf).padding(16.dp)) {
                            Text("Belum ada langkah. Pilih jenis langkah di atas (termasuk Suara untuk soundboard PC).", color = Muted, fontSize = 13.5.sp)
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
                if (onDelete != null) {
                    item(key = "delete") {
                        Spacer(Modifier.height(4.dp))
                        deleteBtn()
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
private fun StepAddTile(label: String, icon: ImageVector, modifier: Modifier, onClick: () -> Unit) {
    val (interaction, scale) = rememberPressInteraction(0.94f)
    Column(
        modifier
            .scaleLayer(scale)
            .clip(RoundedCornerShape(14.dp))
            .background(Surf)
            .clickable(interactionSource = interaction, indication = LocalIndication.current, onClick = onClick)
            .padding(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
    ) {
        Icon(icon, null, tint = AccentTint, modifier = Modifier.size(18.dp))
        Text(label, color = Ink, fontSize = 11.5.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun StepRow(
    s: Step, index: Int, last: Boolean,
    onChange: (Step) -> Unit, onDelete: () -> Unit, onMove: (Int) -> Unit,
    onPickApp: () -> Unit, onPickSound: () -> Unit,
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
                    placeholder = "Teks yang diketik",
                    bg = Surf2,
                    height = 44.dp,
                    modifier = Modifier.fillMaxWidth(),
                )
                Pill("Tekan Enter otomatis", s.key == "enter", compact = true, unselectedBg = Surf2) {
                    onChange(s.copy(key = if (s.key == "enter") "" else "enter"))
                }
            }
            "key" -> HotkeyEditor(s.mods, s.key) { m, k -> onChange(s.copy(mods = m, key = k)) }
            "cmd" -> V2TextField(
                value = s.v,
                onValueChange = { onChange(s.copy(v = it)) },
                placeholder = "Perintah CMD / PowerShell (mis. notepad, code .)",
                bg = Surf2,
                height = 44.dp,
                modifier = Modifier.fillMaxWidth(),
            )
            "sys" -> {
                var openSys by remember { mutableStateOf(false) }
                val curLabel = SYS_ACTIONS.firstOrNull { it.first == s.v }?.second ?: "Pilih aksi sistem"
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Box {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .height(44.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Surf2)
                                .clickable { openSys = true }
                                .padding(horizontal = 14.dp),
                            contentAlignment = Alignment.CenterStart,
                        ) {
                            Text(curLabel, color = Ink, fontSize = 14.sp)
                        }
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
                        .height(46.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Surf)
                        .clickable(onClick = onDelete),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("Hapus hotkey", color = Danger, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}
