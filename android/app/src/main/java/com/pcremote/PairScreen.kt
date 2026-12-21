package com.pcremote

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.LocalIndication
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Usb
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Layar pairing V2: hanya muncul sekali (atau bila PC melupakan HP ini). */
@Composable
fun PairScreen(reason: String?) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var found by remember { mutableStateOf<List<Found>>(emptyList()) }
    var scanning by remember { mutableStateOf(false) }
    var host by remember { mutableStateOf("") }
    var port by remember { mutableIntStateOf(Discovery.PORT) }
    var pin by remember { mutableStateOf("") }
    var err by remember { mutableStateOf(reason) }
    var busy by remember { mutableStateOf(false) }
    var scanningQr by remember { mutableStateOf(false) }
    var showManualSheet by remember { mutableStateOf(false) }
    var manualTitle by remember { mutableStateOf("Masukkan IP & PIN") }
    var restoreOk by remember { mutableStateOf<String?>(null) }

    val restoreLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            err = null
            restoreOk = null
            val res = runCatching {
                val raw = withContext(Dispatchers.IO) {
                    ctx.contentResolver.openInputStream(uri)?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }
                        ?: error("Tidak bisa membaca file backup")
                }
                Core.store.importBackupJson(raw).getOrThrow()
            }
            res.onSuccess { s ->
                val soundPart = if (s.sounds > 0) ", ${s.sounds} suara" else ""
                restoreOk = "Backup dipulihkan: ${s.apps} aplikasi, ${s.macros} macro, ${s.hotkeys} hotkey$soundPart"
            }.onFailure {
                err = "Gagal restore: ${it.message ?: "format tidak valid"}"
            }
        }
    }

    fun scan() {
        if (scanning) return
        scope.launch {
            scanning = true
            found = Discovery.scan(ctx, 2000)
            scanning = false
            if (host.isBlank() && found.isNotEmpty()) {
                host = found[0].host
                port = found[0].port
            }
        }
    }

    LaunchedEffect(Unit) {
        host = Core.store.lastHost() ?: ""
        scan()
    }

    if (scanningQr) {
        QrScannerScreen(
            onScanned = { qr ->
                scanningQr = false
                host = qr.host
                port = qr.port
                pin = qr.pin
                err = null
                scope.launch {
                    busy = true
                    val r = Core.conn.pair(qr.host, qr.port, qr.pin, expectedFp = qr.fp, fallbackHosts = qr.ips)
                    busy = false
                    if (r is PairResult.Err) err = r.msg
                }
            },
            onClose = { scanningQr = false },
            onManualPin = {
                scanningQr = false
                manualTitle = "Masukkan IP & PIN"
                showManualSheet = true
            },
        )
        return
    }

    val landscape = isLandscape()
    val selectedPc = found.firstOrNull { it.host == host } ?: found.firstOrNull()

    val discoverySection: @Composable () -> Unit = {
        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            Text(
                "Hubungkan ke PC",
                color = Ink,
                fontSize = if (landscape) 26.sp else 30.sp,
                fontWeight = FontWeight.Bold,
            )
            Text(
                "Pastikan HP dan PC di Wi-Fi yang sama.",
                color = Muted,
                fontSize = 14.sp,
            )
        }

        err?.let {
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(DangerFill.copy(alpha = 0.22f))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text(it, color = Danger, fontSize = 13.sp, lineHeight = 18.sp)
            }
        }
        restoreOk?.let {
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(14.dp))
                    .background(Good.copy(alpha = 0.16f))
                    .padding(horizontal = 14.dp, vertical = 10.dp),
            ) {
                Text(it, color = Good, fontSize = 13.sp, lineHeight = 18.sp)
            }
        }

        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            V2SectionLabel("PC ditemukan", Modifier.weight(1f))
            if (scanning) {
                CircularProgressIndicator(Modifier.size(16.dp), color = AccentTint, strokeWidth = 2.dp)
            } else {
                Row(
                    Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .clickable { scan() }
                        .padding(horizontal = 6.dp, vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(Icons.Default.Refresh, "Cari ulang", tint = AccentTint, modifier = Modifier.size(15.dp))
                    Text("Cari ulang", color = AccentTint, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }

        Column(
            Modifier
                .fillMaxWidth()
                .surfaceCard(20.dp, bg = Surf)
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (found.isEmpty()) {
                Row(
                    Modifier.fillMaxWidth().padding(vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        Modifier
                            .size(44.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Surf2),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (scanning) {
                            CircularProgressIndicator(Modifier.size(20.dp), color = AccentTint, strokeWidth = 2.dp)
                        } else {
                            Icon(Icons.Default.Computer, null, tint = Muted, modifier = Modifier.size(22.dp))
                        }
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        Text(
                            if (scanning) "Mencari PC di jaringan…" else "Belum ada PC ditemukan",
                            color = Ink,
                            fontSize = 15.sp,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            if (scanning) "Buka PC Remote di Windows" else "Pindai QR atau masukkan IP & PIN manual",
                            color = Muted,
                            fontSize = 12.5.sp,
                        )
                    }
                }
            } else {
                found.forEachIndexed { idx, f ->
                    val sel = selectedPc?.host == f.host
                    if (idx > 0) InsetDivider(startInset = 56.dp)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .clickable {
                                host = f.host
                                port = f.port
                            }
                            .padding(vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            Modifier
                                .size(44.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (sel) Accent.copy(alpha = 0.22f) else Surf2),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Default.Computer,
                                null,
                                tint = if (sel) AccentTint else Ink,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                            Text(
                                f.name,
                                color = Ink,
                                fontSize = 15.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Text(
                                f.host,
                                color = Muted,
                                fontSize = 13.sp,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (sel) {
                            Icon(Icons.Default.Check, null, tint = AccentTint, modifier = Modifier.size(20.dp))
                        }
                    }
                }

                val (connInt, connScale) = rememberPressInteraction(0.96f)
                Box(
                    Modifier
                        .fillMaxWidth()
                        .scaleLayer(connScale)
                        .height(52.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (busy) Surf2 else Accent)
                        .clickable(interactionSource = connInt, indication = LocalIndication.current, enabled = !busy) {
                            selectedPc?.let {
                                host = it.host
                                port = it.port
                                manualTitle = "Hubungkan · ${it.name}"
                            } ?: run {
                                manualTitle = "Masukkan IP & PIN"
                            }
                            err = null
                            showManualSheet = true
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    if (busy) {
                        CircularProgressIndicator(Modifier.size(20.dp), color = Ink, strokeWidth = 2.dp)
                    } else {
                        Text("Hubungkan", color = Ink, fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }

    val methodsSection: @Composable () -> Unit = {
        val (qrInt, qrScale) = rememberPressInteraction(0.96f)
        Row(
            Modifier
                .fillMaxWidth()
                .scaleLayer(qrScale)
                .height(54.dp)
                .clip(RoundedCornerShape(16.dp))
                .background(if (landscape) Surf2 else Surf)
                .clickable(interactionSource = qrInt, indication = LocalIndication.current, enabled = !busy) {
                    err = null
                    scanningQr = true
                }
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (busy) {
                CircularProgressIndicator(Modifier.size(20.dp), color = Ink, strokeWidth = 2.dp)
                Text("Menghubungkan…", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            } else {
                Icon(Icons.Default.QrCodeScanner, null, tint = AccentTint, modifier = Modifier.size(21.dp))
                Text("Pindai QR dari PC", color = Ink, fontSize = 15.5.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        V2SectionLabel("Cara lain")

        GroupedCard(radius = 16.dp) {
            PairMethodRow(
                icon = Icons.Default.Keyboard,
                label = "Masukkan IP & PIN",
                compact = landscape,
            ) {
                err = null
                manualTitle = "Masukkan IP & PIN"
                showManualSheet = true
            }
            InsetDivider(startInset = 52.dp)
            PairMethodRow(
                icon = Icons.Default.Usb,
                label = "Kabel USB (ADB)",
                compact = landscape,
            ) {
                err = null
                host = "127.0.0.1"
                port = Discovery.PORT
                manualTitle = "Kabel USB (ADB)"
                showManualSheet = true
            }
            InsetDivider(startInset = 52.dp)
            PairMethodRow(
                icon = Icons.Default.Restore,
                label = "Pulihkan dari backup",
                compact = landscape,
            ) {
                restoreLauncher.launch(arrayOf("application/json", "text/plain", "*/*"))
            }
        }
    }

    if (landscape) {
        Row(
            Modifier
                .fillMaxSize()
                .background(Bg)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(20.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                discoverySection()
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                methodsSection()
            }
        }
    } else {
        Column(
            Modifier
                .fillMaxSize()
                .background(Bg)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp, vertical = 20.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            discoverySection()
            methodsSection()
            Spacer(Modifier.height(16.dp))
        }
    }

    if (showManualSheet) {
        V2BottomSheet(onDismiss = { if (!busy) showManualSheet = false }) {
            Column(
                Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(manualTitle, color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)

                V2SectionLabel("Alamat IP PC")
                V2TextField(
                    value = host,
                    onValueChange = { host = it.trim() },
                    placeholder = "Contoh: 192.168.18.8",
                    bg = Surf,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Pill("USB / ADB (127.0.0.1)", host == "127.0.0.1", compact = true, unselectedBg = Surf2) {
                        host = "127.0.0.1"
                        port = Discovery.PORT
                    }
                }

                V2SectionLabel("PIN 6 digit dari PC")
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(56.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Surf)
                        .padding(horizontal = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    if (pin.isEmpty()) {
                        Text("000 000", color = Muted.copy(alpha = 0.45f), fontSize = 24.sp, letterSpacing = 6.sp)
                    }
                    BasicTextField(
                        value = pin,
                        onValueChange = { pin = it.filter { c -> c.isDigit() }.take(6) },
                        singleLine = true,
                        textStyle = TextStyle(
                            color = Ink,
                            fontSize = 24.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 6.sp,
                            textAlign = TextAlign.Center,
                        ),
                        cursorBrush = SolidColor(AccentTint),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (host == "127.0.0.1") {
                    Text(
                        "Pastikan sudah menjalankan: adb reverse tcp:45820 tcp:45820",
                        color = Muted,
                        fontSize = 12.sp,
                    )
                }

                err?.let { Text(it, color = Danger, fontSize = 13.sp) }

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
                            .clickable(enabled = !busy) { showManualSheet = false },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Batal", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    }
                    val canSubmit = host.isNotBlank() && pin.length == 6 && !busy
                    Box(
                        Modifier
                            .weight(1f)
                            .height(48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (canSubmit) Accent else Surf2)
                            .clickable(enabled = canSubmit) {
                                scope.launch {
                                    busy = true
                                    err = null
                                    val r = Core.conn.pair(host.trim(), port, pin)
                                    busy = false
                                    if (r is PairResult.Err) {
                                        err = r.msg
                                    } else {
                                        showManualSheet = false
                                    }
                                }
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        if (busy) {
                            CircularProgressIndicator(Modifier.size(20.dp), color = Ink, strokeWidth = 2.dp)
                        } else {
                            Text(
                                "Hubungkan",
                                color = if (canSubmit) Ink else Muted,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PairMethodRow(
    icon: ImageVector,
    label: String,
    compact: Boolean = false,
    onClick: () -> Unit,
) {
    Row(
        Modifier
            .fillMaxWidth()
            .height(if (compact) 48.dp else 54.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Icon(icon, null, tint = Ink, modifier = Modifier.size(20.dp))
        Text(
            label,
            color = Ink,
            fontSize = 15.sp,
            fontWeight = FontWeight.Medium,
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Icon(Icons.Default.KeyboardArrowRight, null, tint = Muted, modifier = Modifier.size(20.dp))
    }
}
