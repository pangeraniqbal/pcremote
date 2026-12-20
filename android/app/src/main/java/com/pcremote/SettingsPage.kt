package com.pcremote

import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedTextField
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
 * Halaman Pengaturan penuh (dirender langsung di MainActivity, bebas potongan cutout portrait & landscape).
 */
@Composable
fun SettingsPage(onBack: () -> Unit) {
    BackHandler(onBack = onBack)

    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val st by Core.conn.state.collectAsStateWithLifecycle()
    val pcName by Core.conn.serverName.collectAsStateWithLifecycle()
    val pcVer by Core.conn.serverVer.collectAsStateWithLifecycle()
    val udpMouse by Core.conn.udpMouseReady.collectAsStateWithLifecycle()
    val spkOn by Core.conn.audioStream.collectAsStateWithLifecycle()
    val spkMode by Core.conn.audioStreamMode.collectAsStateWithLifecycle()
    val scrOn by Core.conn.screenStream.collectAsStateWithLifecycle()
    val scrH264 by Core.conn.screenIsH264.collectAsStateWithLifecycle()
    val scrMode by Core.conn.screenServerMode.collectAsStateWithLifecycle()
    val scrFps by Core.conn.screenFps.collectAsStateWithLifecycle()
    val userMode by Core.conn.userStreamMode.collectAsStateWithLifecycle()
    val effMode by Core.conn.effectiveStreamMode.collectAsStateWithLifecycle()
    val jitterMs by Core.conn.measuredJitterMs.collectAsStateWithLifecycle()
    val link by Core.conn.linkType.collectAsStateWithLifecycle()
    val apps by Core.store.apps.collectAsStateWithLifecycle(initialValue = emptyList())
    val macros by Core.store.macros.collectAsStateWithLifecycle(initialValue = emptyList())
    val hotkeys by Core.store.hotkeys.collectAsStateWithLifecycle(initialValue = emptyList())
    val sens by Core.store.padSens.collectAsStateWithLifecycle(initialValue = 1.4f)
    val natural by Core.store.padNatural.collectAsStateWithLifecycle(initialValue = true)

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
        else -> "Terputus" to Danger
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
                    val meta = buildString {
                        append(statusLabel)
                        if (st is Conn.Online && pcVer.isNotBlank()) append(" · v$pcVer")
                        if (savedHost.isNotBlank()) append(" · $savedHost")
                    }
                    Text(
                        meta,
                        color = if (st is Conn.Lost) Danger else Muted,
                        fontSize = 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (st is Conn.Online) {
                        val diag = buildString {
                            append(link)
                            append(" · ${effMode.label}")
                            append(" · Mouse: ")
                            append(if (udpMouse) "UDP" else "TCP")
                            if (scrOn) {
                                val label = scrMode.ifBlank { if (scrH264) "H.264" else "JPEG" }
                                append(" · Layar: $label")
                                if (scrFps > 0) append(" ${scrFps}fps")
                            }
                            if (spkOn) {
                                val am = when (spkMode) {
                                    "udp" -> "Opus UDP"
                                    "ws" -> "Opus WS"
                                    else -> "Menghubungkan…"
                                }
                                append(" · Audio: $am")
                            }
                        }
                        Text(
                            diag,
                            color = if (!udpMouse && link == "Wi-Fi") Danger else Muted,
                            fontSize = 11.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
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
                label = "Lupakan PC",
                icon = Icons.Default.Delete,
                modifier = Modifier.fillMaxWidth(),
                danger = true,
            ) {
                confirmForget = true
            }
        }
    }

    val streamModeCard: @Composable () -> Unit = {
        SettingsCard(title = "Mode Streaming", icon = Icons.Default.Tune) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StreamModePill(StreamMode.AUTO, userMode == StreamMode.AUTO, Modifier.weight(1f)) {
                        scope.launch { Core.store.setStreamMode(StreamMode.AUTO) }
                    }
                    StreamModePill(StreamMode.SMOOTH, userMode == StreamMode.SMOOTH, Modifier.weight(1f)) {
                        scope.launch { Core.store.setStreamMode(StreamMode.SMOOTH) }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    StreamModePill(StreamMode.BALANCED, userMode == StreamMode.BALANCED, Modifier.weight(1f)) {
                        scope.launch { Core.store.setStreamMode(StreamMode.BALANCED) }
                    }
                    StreamModePill(StreamMode.REALTIME, userMode == StreamMode.REALTIME, Modifier.weight(1f)) {
                        scope.launch { Core.store.setStreamMode(StreamMode.REALTIME) }
                    }
                }
            }
            val desc = when (userMode) {
                StreamMode.AUTO -> if (st is Conn.Online) {
                    "Aktif: ${effMode.label}" + if (jitterMs > 0) " · Jitter $jitterMs ms" else ""
                } else {
                    "Menyesuaikan buffer otomatis sesuai jaringan"
                }
                StreamMode.SMOOTH -> "Buffer besar — paling halus untuk Wi-Fi padat"
                StreamMode.BALANCED -> "Seimbang antara kehalusan & respons"
                StreamMode.REALTIME -> "Latensi terendah — ideal untuk 5 GHz / USB"
            }
            Text(desc, color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }

    val trackpadCard: @Composable () -> Unit = {
        var sensDrag by remember { mutableStateOf<Float?>(null) }
        val shownSens = sensDrag ?: sens
        SettingsCard(title = "Trackpad", icon = Icons.Default.TouchApp) {
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Text("Kecepatan kursor", color = Ink, fontSize = 13.sp, modifier = Modifier.weight(1f))
                    Text("${"%.1f".format(shownSens)}×", color = Muted, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                }
                CleanSlider(
                    value = shownSens,
                    valueRange = 0.5f..3.5f,
                    onValueChange = { v -> sensDrag = v },
                    onValueChangeFinished = {
                        sensDrag?.let { v -> scope.launch { Core.store.setPad(v, natural) } }
                        sensDrag = null
                    },
                    modifier = Modifier.fillMaxWidth(),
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

    val backupCard: @Composable () -> Unit = {
        val soundCount = remember(macros) {
            macros.flatMap { it.steps }.filter { it.kind == "sound" && it.v.isNotBlank() }.map { it.v }.distinct().size
        }
        val summary = buildString {
            append("${apps.size} aplikasi · ${macros.size} macro · ${hotkeys.size} hotkey")
            if (soundCount > 0) append(" · $soundCount suara")
        }
        SettingsCard(title = "Backup & Restore", icon = Icons.Default.Save) {
            Text(summary, color = Muted, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
            if (backupBusy) {
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 8.dp),
                    horizontalArrangement = Arrangement.Center,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    CircularProgressIndicator(color = Ink, strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
                    Spacer(Modifier.width(10.dp))
                    Text("Memproses…", color = Muted, fontSize = 13.sp)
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
                .surfaceCard(18.dp)
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(Icons.Default.Info, null, tint = Muted, modifier = Modifier.size(18.dp))
            Text("Versi", color = Muted, fontSize = 13.sp, modifier = Modifier.weight(1f))
            Text("PC Remote v19.0", color = Ink, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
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
                    backupCard()
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    streamModeCard()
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
                streamModeCard()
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
            title = { Text("Ganti IP PC") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = ipText,
                        onValueChange = { ipText = it.trim() },
                        label = { Text("Alamat IP baru") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(36.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Surf2)
                            .border(1.dp, CardBorder, RoundedCornerShape(10.dp))
                            .clickable { ipText = "127.0.0.1" }
                            .padding(horizontal = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Pakai USB / ADB (127.0.0.1)", color = Ink, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                    }
                    Text(
                        "USB Tethering: masukkan IP USB PC. Kabel ADB: jalankan adb reverse tcp:45820 tcp:45820 lalu pilih 127.0.0.1.",
                        color = Muted,
                        fontSize = 11.5.sp,
                    )
                }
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
            text = { Text("Perlu PIN ulang untuk menyambungkan kembali. Data aplikasi, macro, dan hotkey tetap tersimpan.") },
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
            .surfaceCard(18.dp)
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
    val shape = RoundedCornerShape(13.dp)
    val bg: Color = if (primary) Ink else Surf2
    val fg: Color = when {
        primary -> Bg
        danger -> Danger
        else -> Ink
    }
    Row(
        modifier
            .height(42.dp)
            .clip(shape)
            .background(bg)
            .let { if (!primary) it.border(1.dp, CardBorder, shape) else it }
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

@Composable
private fun StreamModePill(
    mode: StreamMode,
    selected: Boolean,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(12.dp)
    Box(
        modifier
            .height(38.dp)
            .clip(shape)
            .background(if (selected) Ink else Surf2)
            .let { if (!selected) it.border(1.dp, CardBorder, shape) else it }
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            mode.label,
            color = if (selected) Bg else Ink,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
