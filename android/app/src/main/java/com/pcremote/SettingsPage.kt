package com.pcremote

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Halaman Pengaturan penuh (dirender langsung di MainActivity, bukan Dialog,
 * sehingga bebas dari potongan notch/cutout di mode portrait maupun landscape).
 */
@Composable
fun SettingsPage(onBack: () -> Unit) {
    BackHandler(onBack = onBack)

    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val st by Core.conn.state.collectAsStateWithLifecycle()
    val pcName by Core.conn.serverName.collectAsStateWithLifecycle()
    val apps by Core.store.apps.collectAsStateWithLifecycle(initialValue = emptyList())
    val macros by Core.store.macros.collectAsStateWithLifecycle(initialValue = emptyList())
    val hotkeys by Core.store.hotkeys.collectAsStateWithLifecycle(initialValue = emptyList())
    val sens by Core.store.padSens.collectAsStateWithLifecycle(initialValue = 1.4f)
    val natural by Core.store.padNatural.collectAsStateWithLifecycle(initialValue = true)
    val soundMic by Core.conn.soundMic.collectAsStateWithLifecycle()

    var savedHost by remember { mutableStateOf("") }
    var editIp by remember { mutableStateOf(false) }
    var ipText by remember { mutableStateOf("") }
    var confirmForget by remember { mutableStateOf(false) }
    var backupBusy by remember { mutableStateOf(false) }

    LaunchedEffect(st) {
        savedHost = Core.store.lastHost().orEmpty()
    }
    LaunchedEffect(editIp) {
        if (editIp) ipText = Core.store.lastHost().orEmpty()
    }

    val backupLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            backupBusy = true
            val res = runCatching {
                val json = Core.store.exportBackupJson()
                withContext(Dispatchers.IO) {
                    ctx.contentResolver.openOutputStream(uri)?.use { out ->
                        out.write(json.toByteArray(Charsets.UTF_8))
                        out.flush()
                    } ?: error("Tidak bisa menulis file backup")
                }
            }
            backupBusy = false
            res.onSuccess {
                Core.toasts.tryEmit("Backup tersimpan")
            }.onFailure {
                Core.toasts.tryEmit("Gagal backup: ${it.message ?: "error"}")
            }
        }
    }

    val restoreLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            backupBusy = true
            val res = runCatching {
                val raw = withContext(Dispatchers.IO) {
                    ctx.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        ?: error("Tidak bisa membaca file backup")
                }
                Core.store.importBackupJson(raw).getOrThrow()
            }
            backupBusy = false
            res.onSuccess { s ->
                val soundPart = if (s.sounds > 0) ", ${s.sounds} suara" else ""
                Core.toasts.tryEmit("Dipulihkan: ${s.apps} aplikasi, ${s.macros} macro, ${s.hotkeys} hotkey$soundPart")
            }.onFailure {
                Core.toasts.tryEmit("Gagal restore: ${it.message ?: "format tidak valid"}")
            }
        }
    }

    val (statusLabel, statusColor) = when (st) {
        is Conn.Online -> "Terhubung" to Good
        is Conn.Connecting -> "Menghubungkan…" to Muted
        else -> "Terputus — mencoba lagi…" to Danger
    }

    val deviceCard: @Composable () -> Unit = {
        SettingsCard(title = "Perangkat PC", icon = Icons.Default.Computer) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Surf2)
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(Modifier.size(10.dp).clip(CircleShape).background(statusColor))
                Column(Modifier.weight(1f)) {
                    Text(
                        pcName.ifBlank { "PC" },
                        color = Ink,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        statusLabel,
                        color = if (st is Conn.Lost) Danger else Muted,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (savedHost.isNotBlank()) {
                        Text(savedHost, color = Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                SettingsActionBtn(
                    label = "Hubungkan ulang",
                    icon = Icons.Default.Refresh,
                    modifier = Modifier.weight(1.3f),
                    primary = true,
                ) {
                    Core.conn.reconnectNow()
                    Core.toasts.tryEmit("Menghubungkan ulang…")
                }
                SettingsActionBtn(
                    label = "Ganti IP",
                    icon = Icons.Default.Edit,
                    modifier = Modifier.weight(1f),
                ) {
                    editIp = true
                }
            }
            SettingsActionBtn(
                label = "Lupakan PC ini",
                icon = Icons.Default.Delete,
                modifier = Modifier.fillMaxWidth(),
                danger = true,
            ) {
                confirmForget = true
            }
        }
    }

    val trackpadCard: @Composable () -> Unit = {
        SettingsCard(title = "Pengaturan Trackpad", icon = Icons.Default.TouchApp) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Kecepatan kursor", color = Ink, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Text("${"%.1f".format(sens)}×", color = Muted, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                }
                Slider(
                    value = sens,
                    valueRange = 0.5f..3.5f,
                    onValueChange = { v -> scope.launch { Core.store.setPad(v, natural) } },
                    colors = sliderColors(),
                )
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Scroll natural", color = Ink, fontSize = 13.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f).padding(end = 10.dp))
                Switch(
                    checked = natural,
                    onCheckedChange = { v -> scope.launch { Core.store.setPad(sens, v) } },
                    colors = SwitchDefaults.colors(checkedThumbColor = Bg, checkedTrackColor = Ink),
                )
            }
        }
    }

    val soundMicCard: @Composable () -> Unit = {
        val online = st is Conn.Online
        SettingsCard(title = "Soundboard → Mic", icon = Icons.Default.Mic) {
            if (!online) {
                Text("Hubungkan ke PC untuk mengatur mikrofon Soundboard.", color = Muted, fontSize = 12.sp)
            } else if (!soundMic.installed) {
                Text(
                    "Pasang VB-Cable (gratis) di PC agar suara Soundboard masuk ke Mic Discord / Game / Call, lalu klik Cek Ulang.",
                    color = Muted,
                    fontSize = 12.sp,
                )
                SettingsActionBtn(
                    label = "Cek Ulang di PC",
                    icon = Icons.Default.Refresh,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Core.conn.refreshSoundMic()
                    Core.toasts.tryEmit("Mengecek perangkat virtual mic di PC…")
                }
            } else {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Surf2)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(if (soundMic.enabled) Good else Muted))
                    Column(Modifier.weight(1f)) {
                        Text(
                            soundMic.cableName.ifBlank { "Virtual Cable" },
                            color = Ink,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        if (soundMic.micName.isNotBlank()) {
                            Text(
                                "Mic: ${soundMic.micName}",
                                color = Muted,
                                fontSize = 11.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Kirim ke Mic & Voice", color = Ink, fontSize = 13.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f).padding(end = 10.dp))
                    Switch(
                        checked = soundMic.enabled,
                        onCheckedChange = { Core.conn.setSoundMic(enabled = it) },
                        colors = SwitchDefaults.colors(checkedThumbColor = Bg, checkedTrackColor = Ink),
                    )
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Dengar di Speaker PC", color = Ink, fontSize = 13.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f).padding(end = 10.dp))
                    Switch(
                        checked = soundMic.monitor,
                        onCheckedChange = { Core.conn.setSoundMic(monitor = it) },
                        colors = SwitchDefaults.colors(checkedThumbColor = Bg, checkedTrackColor = Ink),
                    )
                }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Teruskan Mic Asli", color = Ink, fontSize = 13.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f).padding(end = 10.dp))
                    Switch(
                        checked = soundMic.passthrough,
                        enabled = soundMic.enabled,
                        onCheckedChange = { Core.conn.setSoundMic(passthrough = it) },
                        colors = SwitchDefaults.colors(checkedThumbColor = Bg, checkedTrackColor = Ink),
                    )
                }
            }
        }
    }

    val backupCard: @Composable () -> Unit = {
        val soundCount = remember(macros) {
            macros.flatMap { it.steps }.filter { it.kind == "sound" && it.v.isNotBlank() }.map { it.v }.distinct().size
        }
        val summary = buildString {
            append("${apps.size} aplikasi · ${macros.size} macro · ${hotkeys.size} hotkey")
            if (soundCount > 0) append(" · $soundCount suara")
        }
        SettingsCard(title = "Backup & Restore", icon = Icons.Default.Save) {
            Text(summary, color = Ink, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            if (backupBusy) {
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(color = Ink, strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(10.dp))
                    Text("Memproses file backup…", color = Muted, fontSize = 13.sp)
                }
            } else {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    SettingsActionBtn(
                        label = "Backup",
                        icon = Icons.Default.Save,
                        modifier = Modifier.weight(1f),
                        primary = true,
                    ) {
                        backupLauncher.launch("pcremote-backup.json")
                    }
                    SettingsActionBtn(
                        label = "Restore",
                        icon = Icons.Default.Restore,
                        modifier = Modifier.weight(1f),
                    ) {
                        restoreLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                    }
                }
            }
        }
    }

    val versionCard: @Composable () -> Unit = {
        Row(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(Surf)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(Icons.Default.Info, null, tint = Muted, modifier = Modifier.size(18.dp))
            Text("Versi aplikasi", color = Muted, fontSize = 13.sp, modifier = Modifier.weight(1f))
            Text("PC Remote v16.4", color = Ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }
    }

    val landscape = isLandscape()
    Column(
        Modifier
            .fillMaxSize()
            .background(Bg)
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = if (landscape) 12.dp else 8.dp, vertical = if (landscape) 4.dp else 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(onClick = onBack) {
                Icon(Icons.Default.ArrowBack, "Kembali", tint = Ink)
            }
            Text(
                "Pengaturan",
                color = Ink,
                fontSize = if (landscape) 18.sp else 20.sp,
                fontWeight = FontWeight.SemiBold,
            )
        }

        if (landscape) {
            Row(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    deviceCard()
                    soundMicCard()
                    backupCard()
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    trackpadCard()
                    versionCard()
                }
            }
        } else {
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 6.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                deviceCard()
                soundMicCard()
                trackpadCard()
                backupCard()
                versionCard()
                Spacer(Modifier.height(16.dp))
            }
        }
    }

    if (editIp) {
        AlertDialog(
            onDismissRequest = { editIp = false },
            title = { Text("Ganti alamat IP PC") },
            text = {
                OutlinedTextField(
                    value = ipText,
                    onValueChange = { ipText = it.trim() },
                    label = { Text("Alamat IP baru (tanpa pairing ulang)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = ipText.isNotBlank(),
                    onClick = {
                        Core.conn.updateHost(ipText)
                        savedHost = ipText
                        Core.toasts.tryEmit("Menyambungkan ke $ipText…")
                        editIp = false
                    },
                ) { Text("Sambungkan") }
            },
            dismissButton = { TextButton(onClick = { editIp = false }) { Text("Batal") } },
        )
    }

    if (confirmForget) {
        AlertDialog(
            onDismissRequest = { confirmForget = false },
            title = { Text("Lupakan PC ini?") },
            text = { Text("Koneksi akan diputus dan Anda perlu memasukkan PIN lagi untuk menyambungkan ulang. Data aplikasi, macro, dan hotkey tetap tersimpan.") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmForget = false
                        onBack()
                        Core.conn.forget()
                    },
                ) { Text("Lupakan", color = Danger) }
            },
            dismissButton = { TextButton(onClick = { confirmForget = false }) { Text("Batal") } },
        )
    }
}

@Composable
private fun SettingsCard(
    title: String,
    icon: ImageVector,
    content: @Composable () -> Unit,
) {
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(Surf)
            .padding(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Icon(icon, null, tint = Ink, modifier = Modifier.size(18.dp))
            Text(title, color = Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        }
        content()
    }
}

@Composable
private fun SettingsActionBtn(
    label: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val bg: Color = when {
        primary -> Ink
        else -> Surf2
    }
    val fg: Color = when {
        primary -> Bg
        danger -> Danger
        else -> Ink
    }
    Row(
        modifier
            .height(42.dp)
            .clip(RoundedCornerShape(13.dp))
            .background(bg)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Icon(icon, null, tint = fg, modifier = Modifier.size(16.dp))
        Text(
            label,
            color = fg,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
