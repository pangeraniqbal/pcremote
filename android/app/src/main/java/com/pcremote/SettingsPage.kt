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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.SportsEsports
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Halaman Pengaturan V2 — iOS Grouped List di atas kanvas hitam OLED #000000 (adaptif Portrait & Landscape).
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
    val screenCodec by Core.conn.screenCodecPref.collectAsStateWithLifecycle()
    val jitterMs by Core.conn.measuredJitterMs.collectAsStateWithLifecycle()
    val link by Core.conn.linkType.collectAsStateWithLifecycle()
    val apps by Core.store.apps.collectAsStateWithLifecycle(initialValue = emptyList())
    val macros by Core.store.macros.collectAsStateWithLifecycle(initialValue = emptyList())
    val hotkeys by Core.store.hotkeys.collectAsStateWithLifecycle(initialValue = emptyList())
    val sens by Core.store.padSens.collectAsStateWithLifecycle(initialValue = 1.4f)
    val natural by Core.store.padNatural.collectAsStateWithLifecycle(initialValue = true)
    val gyroSens by Core.store.gyroSens.collectAsStateWithLifecycle(initialValue = 1.2f)
    val gyroHold by Core.store.gyroHoldMode.collectAsStateWithLifecycle(initialValue = true)
    val voiceLang by Core.store.voiceLang.collectAsStateWithLifecycle(initialValue = "id-ID")
    val drivers by Core.conn.drivers.collectAsStateWithLifecycle()
    val gpStatus by Core.conn.gamepadStatus.collectAsStateWithLifecycle()
    val gpKeepAlive by Core.conn.gamepadKeepAlive.collectAsStateWithLifecycle()
    val micOn by Core.conn.phoneMicActive.collectAsStateWithLifecycle()
    val micMuted by Core.conn.phoneMicMuted.collectAsStateWithLifecycle()
    val micMode by Core.conn.phoneMicMode.collectAsStateWithLifecycle()
    val hasGyro = remember(ctx) { hasGyroscopeSensor(ctx) }

    var savedHost by remember { mutableStateOf("") }
    var editIp by remember { mutableStateOf(false) }
    var ipText by remember { mutableStateOf("") }
    var confirmForget by remember { mutableStateOf(false) }
    var backupBusy by remember { mutableStateOf(false) }

    LaunchedEffect(st) {
        savedHost = Core.store.lastHost().orEmpty()
        if (st is Conn.Online) Core.conn.requestDriversStatus()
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
                    } ?: error("Cannot write backup file")
                }
            }
            backupBusy = false
            res.onSuccess {
                Core.toasts.tryEmit("Backup saved")
            }.onFailure {
                Core.toasts.tryEmit("Backup failed: ${it.message ?: "error"}")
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
                        ?: error("Cannot read backup file")
                }
                Core.store.importBackupJson(raw).getOrThrow()
            }
            backupBusy = false
            res.onSuccess { s ->
                val soundPart = if (s.sounds > 0) ", ${s.sounds} sounds" else ""
                Core.toasts.tryEmit("Restored: ${s.apps} apps, ${s.macros} macros, ${s.hotkeys} hotkeys$soundPart")
            }.onFailure {
                Core.toasts.tryEmit("Restore failed: ${it.message ?: "invalid format"}")
            }
        }
    }

    val (statusLabel, statusColor) = when (st) {
        is Conn.Online -> "Connected" to Good
        is Conn.Connecting -> "Connecting…" to Muted
        else -> "Disconnected" to Danger
    }

    val deviceSection: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            V2SectionLabel("PC Device", Modifier.padding(horizontal = 4.dp))
            GroupedCard(radius = 16.dp) {
                // Device header
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Text(
                        pcName.ifBlank { "PC" },
                        color = Ink,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(statusColor))
                        val meta = buildString {
                            append(statusLabel)
                            if (savedHost.isNotBlank()) append(" · $savedHost")
                            if (st is Conn.Online && pcVer.isNotBlank()) append(" · v$pcVer")
                        }
                        Text(
                            meta,
                            color = if (st is Conn.Online) Good else if (st is Conn.Lost) Danger else Muted,
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (st is Conn.Online) {
                        val diag = buildString {
                            append(link)
                            append(" · ${effMode.label}")
                            append(" · Mouse: ${if (udpMouse) "UDP" else "TCP"}")
                            if (scrOn) {
                                val label = scrMode.ifBlank { if (scrH264) "H.264" else "JPEG" }
                                append(" · Screen: $label")
                                if (scrFps > 0) append(" ${scrFps}fps")
                            }
                            if (spkOn) {
                                val am = when (spkMode) {
                                    "udp" -> "Opus UDP"
                                    "ws" -> "Opus WS"
                                    else -> "Connecting…"
                                }
                                append(" · Audio: $am")
                            }
                            if (micOn) {
                                val mm = when {
                                    micMuted -> "Muted"
                                    micMode == "udp" -> "Opus UDP"
                                    micMode == "ws" -> "Opus WS"
                                    else -> "Connecting…"
                                }
                                append(" · Mic: $mm")
                            }
                        }
                        Text(
                            diag,
                            color = if (!udpMouse && link == "Wi-Fi") Danger else Muted,
                            fontSize = 11.5.sp,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                InsetDivider(startInset = 16.dp)
                SettingsListRow(
                    label = "Reconnect",
                    icon = Icons.Default.Refresh,
                ) {
                    Core.conn.reconnectNow()
                    Core.toasts.tryEmit("Reconnecting…")
                }
                InsetDivider(startInset = 16.dp)
                SettingsListRow(
                    label = "Change IP",
                    icon = Icons.Default.Edit,
                ) {
                    editIp = true
                }
                InsetDivider(startInset = 16.dp)
                SettingsListRow(
                    label = "Forget PC",
                    icon = Icons.Default.Delete,
                    danger = true,
                    showChevron = false,
                ) {
                    confirmForget = true
                }
            }
        }
    }

    val extraModesSection: @Composable () -> Unit = {
        val online = st is Conn.Online
        val gpHeld = online && (drivers.gamepadActive || gpKeepAlive || gpStatus.active)
        val gpDotColor = when {
            !online -> Line
            drivers.vigem || gpHeld -> Good
            drivers.loaded -> Warn
            else -> Muted
        }
        val extDotColor = when {
            !online -> Line
            drivers.vdd || drivers.monitors >= 2 -> Good
            drivers.loaded -> Warn
            else -> Muted
        }
        val micDotColor = when {
            !online -> Line
            drivers.vbcable || micOn -> Good
            drivers.loaded -> Warn
            else -> Muted
        }
        val vcamDotColor = when {
            !online -> Line
            drivers.vcam || drivers.webcamActive -> Good
            drivers.loaded -> Warn
            else -> Muted
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            V2SectionLabel("Extra Modes", Modifier.padding(horizontal = 4.dp))
            GroupedCard(radius = 16.dp) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.weight(1f)) {
                        SettingsListRow(
                            label = "Gamepad Mode",
                            icon = Icons.Default.SportsEsports,
                            statusDotColor = gpDotColor,
                        ) {
                            if (!online) {
                                Core.toasts.tryEmit("Not connected to PC")
                            } else {
                                Core.padKb.value = false
                                Core.padGyro.value = false
                                Core.screenFullscreen.value = false
                                Core.showSettings.value = false
                                Core.gamepadMode.value = true
                            }
                        }
                    }
                    if (gpHeld) {
                        Box(
                            Modifier
                                .padding(end = 12.dp)
                                .height(30.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Surf2)
                                .clickable {
                                    Core.conn.closeGamepad()
                                    Core.toasts.tryEmit("Virtual controller unplugged")
                                }
                                .padding(horizontal = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("Unplug", color = Danger, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                InsetDivider(startInset = 16.dp)
                SettingsListRow(
                    label = "External Display",
                    icon = Icons.Default.DesktopWindows,
                    statusDotColor = extDotColor,
                ) {
                    if (!online) {
                        Core.toasts.tryEmit("Not connected to PC")
                    } else {
                        Core.padKb.value = false
                        Core.padGyro.value = false
                        Core.screenFullscreen.value = false
                        Core.showSettings.value = false
                        Core.extDisplayMode.value = true
                    }
                }
                InsetDivider(startInset = 16.dp)
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Box(Modifier.weight(1f)) {
                        SettingsListRow(
                            label = "Wireless Mic",
                            icon = Icons.Default.Mic,
                            statusDotColor = micDotColor,
                        ) {
                            if (!online) {
                                Core.toasts.tryEmit("Not connected to PC")
                            } else {
                                Core.padKb.value = false
                                Core.padGyro.value = false
                                Core.screenFullscreen.value = false
                                Core.showSettings.value = false
                                Core.phoneMicMode.value = true
                            }
                        }
                    }
                    if (micOn) {
                        Box(
                            Modifier
                                .padding(end = 12.dp)
                                .height(30.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Surf2)
                                .clickable {
                                    Core.conn.setPhoneMic(false)
                                    Core.toasts.tryEmit("Wireless Mic stopped")
                                }
                                .padding(horizontal = 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("Stop", color = Danger, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                InsetDivider(startInset = 16.dp)
                SettingsListRow(
                    label = "Pro Webcam",
                    icon = Icons.Default.Videocam,
                    statusDotColor = vcamDotColor,
                ) {
                    if (!online) {
                        Core.toasts.tryEmit("Not connected to PC")
                    } else {
                        Core.padKb.value = false
                        Core.padGyro.value = false
                        Core.screenFullscreen.value = false
                        Core.showSettings.value = false
                        Core.webcamMode.value = true
                    }
                }
            }
        }
    }

    val streamSection: @Composable () -> Unit = {
        val modes = listOf(StreamMode.AUTO, StreamMode.SMOOTH, StreamMode.BALANCED, StreamMode.REALTIME)
        val selIdx = modes.indexOf(userMode).coerceAtLeast(0)
        val autoStatus = if (userMode == StreamMode.AUTO) {
            if (st is Conn.Online) {
                effMode.label + if (jitterMs > 0) " · ${jitterMs} ms" else ""
            } else {
                "Adaptive"
            }
        } else {
            null
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                V2SectionLabel("Streaming Mode", Modifier.weight(1f))
                if (autoStatus != null) {
                    Text(
                        autoStatus,
                        color = Muted,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            V2SegmentedControl(
                options = modes.map { it.label },
                selectedIndex = selIdx,
                onSelect = { idx -> scope.launch { Core.store.setStreamMode(modes[idx]) } },
                height = 44.dp,
                fontSize = 12.5.sp,
                modifier = Modifier.fillMaxWidth(),
            )
            Spacer(Modifier.height(4.dp))
            V2SectionLabel("Screen Codec", Modifier.padding(horizontal = 4.dp))
            V2SegmentedControl(
                options = listOf("Auto (H.264)", "Compatible (JPEG)"),
                selectedIndex = if (screenCodec == "jpeg") 1 else 0,
                onSelect = { idx ->
                    val next = if (idx == 1) "jpeg" else "auto"
                    scope.launch { Core.store.setScreenCodec(next) }
                },
                height = 40.dp,
                fontSize = 12.5.sp,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }

    val trackpadSection: @Composable () -> Unit = {
        var sensDrag by remember { mutableStateOf<Float?>(null) }
        var gyroSensDrag by remember { mutableStateOf<Float?>(null) }
        val shownSens = sensDrag ?: sens
        val shownGyroSens = gyroSensDrag ?: gyroSens
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            V2SectionLabel(if (hasGyro) "Trackpad & Gyro" else "Trackpad", Modifier.padding(horizontal = 4.dp))
            GroupedCard(radius = 16.dp) {
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 13.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("Trackpad Speed", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                        Text("${"%.1f".format(shownSens)}×", color = Muted, fontSize = 14.sp, fontWeight = FontWeight.Medium)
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
                InsetDivider(startInset = 16.dp)
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        "Natural Scroll",
                        color = Ink,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.Medium,
                        modifier = Modifier.weight(1f).padding(end = 10.dp),
                    )
                    IosSwitch(
                        checked = natural,
                        onCheckedChange = { v -> scope.launch { Core.store.setPad(sens, v) } },
                    )
                }
                if (hasGyro) {
                    InsetDivider(startInset = 16.dp)
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 13.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("Gyro Sensitivity", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                            Text("${"%.1f".format(shownGyroSens)}×", color = Muted, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                        }
                        CleanSlider(
                            value = shownGyroSens,
                            valueRange = 0.4f..3.0f,
                            onValueChange = { v -> gyroSensDrag = v },
                            onValueChangeFinished = {
                                gyroSensDrag?.let { v -> scope.launch { Core.store.setGyro(v, gyroHold) } }
                                gyroSensDrag = null
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                    InsetDivider(startInset = 16.dp)
                    Column(
                        Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("Gyro Pointer Mode", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                        V2SegmentedControl(
                            options = listOf("Hold to Aim", "Toggle Active"),
                            selectedIndex = if (gyroHold) 0 else 1,
                            onSelect = { idx -> scope.launch { Core.store.setGyro(gyroSens, idx == 0) } },
                            height = 38.dp,
                            trackBg = Bg,
                            fontSize = 13.sp,
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
                InsetDivider(startInset = 16.dp)
                Column(
                    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val langOpts = listOf("auto" to "Auto", "id-ID" to "Indonesian", "en-US" to "English")
                    val langIdx = langOpts.indexOfFirst { it.first == voiceLang }.coerceAtLeast(0)
                    Text("Voice Dictation Language", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.Medium)
                    V2SegmentedControl(
                        options = langOpts.map { it.second },
                        selectedIndex = langIdx,
                        onSelect = { idx -> scope.launch { Core.store.setVoiceLang(langOpts[idx].first) } },
                        height = 38.dp,
                        trackBg = Bg,
                        fontSize = 13.sp,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }

    val backupSection: @Composable () -> Unit = {
        val soundCount = remember(macros) {
            macros.flatMap { it.steps }.filter { it.kind == "sound" && it.v.isNotBlank() }.map { it.v }.distinct().size
        }
        val summary = buildString {
            append("${apps.size} apps · ${macros.size} macros · ${hotkeys.size} hotkeys")
            if (soundCount > 0) append(" · $soundCount sounds")
        }
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                V2SectionLabel("Backup & Restore")
                Text(
                    summary,
                    color = Muted,
                    fontSize = 11.5.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                    textAlign = androidx.compose.ui.text.style.TextAlign.End,
                )
            }
            GroupedCard(radius = 16.dp) {
                if (backupBusy) {
                    Row(
                        Modifier.fillMaxWidth().padding(vertical = 18.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        CircularProgressIndicator(color = Accent, strokeWidth = 2.dp, modifier = Modifier.size(20.dp))
                        Spacer(Modifier.width(10.dp))
                        Text("Processing…", color = Muted, fontSize = 14.sp)
                    }
                } else {
                    SettingsListRow(
                        label = "Backup",
                        icon = Icons.Default.Save,
                    ) {
                        backupLauncher.launch("alldeck-backup.json")
                    }
                    InsetDivider(startInset = 16.dp)
                    SettingsListRow(
                        label = "Restore",
                        icon = Icons.Default.Restore,
                    ) {
                        restoreLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
                    }
                    InsetDivider(startInset = 16.dp)
                    Row(
                        Modifier.fillMaxWidth().height(48.dp).padding(horizontal = 16.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Version", color = Muted, fontSize = 14.5.sp, modifier = Modifier.weight(1f))
                        Text("AllDeck v27.5", color = Ink, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }

    val landscape = isLandscape()
    Column(
        Modifier
            .fillMaxSize()
            .background(Bg)
            .windowInsetsPadding(WindowInsets.safeDrawing),
    ) {
        // Settings Header V2
        Row(
            Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            V2IconCircleBtn(
                icon = Icons.Default.ArrowBack,
                contentDescription = "Back",
                onClick = onBack,
                size = 44.dp,
            )
            Text(
                "Settings",
                color = Ink,
                fontSize = 22.sp,
                fontWeight = FontWeight.Bold,
            )
        }

        if (landscape) {
            Row(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.Top,
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    deviceSection()
                    extraModesSection()
                    streamSection()
                    Spacer(Modifier.height(12.dp))
                }
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    trackpadSection()
                    backupSection()
                    Spacer(Modifier.height(12.dp))
                }
            }
        } else {
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(18.dp),
            ) {
                deviceSection()
                extraModesSection()
                streamSection()
                trackpadSection()
                backupSection()
                Spacer(Modifier.height(20.dp))
            }
        }
    }

    if (editIp) {
        V2BottomSheet(onDismiss = { editIp = false }) {
            Column(
                Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text("Change PC IP", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                V2TextField(
                    value = ipText,
                    onValueChange = { ipText = it.trim() },
                    placeholder = "192.168.18.8",
                    bg = Surf,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Surf2)
                        .clickable { ipText = "127.0.0.1" },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("Use USB / ADB (127.0.0.1)", color = Ink, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                }
                Text(
                    "USB cable (ADB with USB Debugging) & USB Tethering connect automatically — manual IP is only needed if auto-detect is blocked.",
                    color = Muted,
                    fontSize = 12.sp,
                    lineHeight = 17.sp,
                )
                Row(
                    Modifier.fillMaxWidth().padding(top = 4.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        Modifier
                            .weight(1f)
                            .height(48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Surf2)
                            .clickable { editIp = false },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Cancel", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    }
                    val ok = ipText.isNotBlank()
                    Box(
                        Modifier
                            .weight(1f)
                            .height(48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (ok) Accent else Surf2)
                            .clickable(enabled = ok) {
                                Core.conn.updateHost(ipText)
                                savedHost = ipText
                                Core.toasts.tryEmit("Connecting to $ipText…")
                                editIp = false
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Connect", color = if (ok) Ink else Muted, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }

    if (confirmForget) {
        V2AlertDialog(
            title = "Forget this PC?",
            message = "You will need a new PIN to reconnect. Saved apps, macros, and hotkeys will be kept.",
            confirmLabel = "Forget",
            confirmColor = DangerFill,
            onConfirm = {
                confirmForget = false
                onBack()
                Core.conn.forget()
            },
            onDismiss = { confirmForget = false },
        )
    }
}

@Composable
private fun SettingsListRow(
    label: String,
    icon: ImageVector,
    statusDotColor: androidx.compose.ui.graphics.Color? = null,
    danger: Boolean = false,
    showChevron: Boolean = true,
    onClick: () -> Unit,
) {
    val fg = if (danger) Danger else Ink
    Row(
        Modifier
            .fillMaxWidth()
            .height(48.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, null, tint = fg, modifier = Modifier.size(19.dp))
        Row(
            Modifier.weight(1f),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                label,
                color = fg,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (statusDotColor != null) {
                Box(Modifier.size(8.dp).clip(CircleShape).background(statusDotColor))
            }
        }
        if (showChevron) {
            Icon(Icons.Default.KeyboardArrowRight, null, tint = Muted, modifier = Modifier.size(20.dp))
        }
    }
}
