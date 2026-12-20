package com.pcremote

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.QrCodeScanner
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Layar pairing: hanya muncul sekali (atau bila PC melupakan HP ini). */
@Composable
fun PairScreen(reason: String?) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var found by remember { mutableStateOf<List<Found>>(emptyList()) }
    var scanning by remember { mutableStateOf(false) }
    var host by remember { mutableStateOf("") }
    var port by remember { mutableStateOf(Discovery.PORT) }
    var pin by remember { mutableStateOf("") }
    var err by remember { mutableStateOf(reason) }
    var busy by remember { mutableStateOf(false) }
    var scanningQr by remember { mutableStateOf(false) }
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
            if (host.isBlank() && found.size == 1) {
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
        )
        return
    }

    val landscape = isLandscape()
    val discoveryBlock: @Composable () -> Unit = {
        Text("Hubungkan ke PC", style = MaterialTheme.typography.headlineMedium, color = Ink, fontWeight = FontWeight.SemiBold)
        Text(
            "Pindai kode QR di PC Remote Windows atau masukkan IP & PIN 6 digit.",
            color = Muted, fontSize = 13.5.sp,
        )
        Row(
            Modifier
                .fillMaxWidth()
                .height(50.dp)
                .surfaceCard(16.dp, bg = Ink, showBorder = false)
                .clickable(enabled = !busy) {
                    err = null
                    scanningQr = true
                }
                .padding(horizontal = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (busy) {
                CircularProgressIndicator(Modifier.size(20.dp), color = Bg, strokeWidth = 2.dp)
                Text("Menghubungkan…", color = Bg, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            } else {
                Icon(Icons.Default.QrCodeScanner, null, tint = Bg, modifier = Modifier.size(20.dp))
                Text("Scan QR dari PC", color = Bg, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
        }

        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("PC ditemukan", color = Ink, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
            if (scanning) CircularProgressIndicator(Modifier.size(20.dp), color = Ink, strokeWidth = 2.dp)
            else IconButton(onClick = { scan() }) { Icon(Icons.Default.Refresh, "Cari ulang", tint = Ink) }
        }
        if (found.isEmpty() && !scanning) {
            Text("Belum ditemukan otomatis — masukkan IP PC di bawah.", color = Muted, fontSize = 12.5.sp)
        }
        found.forEach { f ->
            val sel = f.host == host
            Row(
                Modifier.fillMaxWidth().surfaceCard(16.dp, bg = if (sel) Ink else Surf, showBorder = !sel)
                    .clickable { host = f.host; port = f.port }.padding(14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(Icons.Default.Computer, null, tint = if (sel) Bg else Ink)
                Column {
                    Text(f.name, color = if (sel) Bg else Ink, fontWeight = FontWeight.Medium)
                    Text(f.host, color = if (sel) Bg else Muted, fontSize = 12.sp)
                }
            }
        }
    }

    val formBlock: @Composable () -> Unit = {
        OutlinedTextField(
            value = host, onValueChange = { host = it.trim() }, singleLine = true,
            label = { Text("Alamat IP PC") }, modifier = Modifier.fillMaxWidth(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
        )
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Pill("USB / ADB (127.0.0.1)", host == "127.0.0.1", compact = true) {
                host = "127.0.0.1"
                port = Discovery.PORT
            }
        }
        OutlinedTextField(
            value = pin, onValueChange = { pin = it.filter { c -> c.isDigit() }.take(6) }, singleLine = true,
            label = { Text("PIN dari PC") }, modifier = Modifier.fillMaxWidth(),
            textStyle = TextStyle(fontSize = 26.sp, letterSpacing = 6.sp, textAlign = TextAlign.Center),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
        )
        err?.let { Text(it, color = Danger, fontSize = 13.sp) }
        restoreOk?.let { Text(it, color = Good, fontSize = 13.sp) }

        Button(
            onClick = {
                scope.launch {
                    busy = true
                    err = null
                    val r = Core.conn.pair(host.trim(), port, pin)
                    busy = false
                    if (r is PairResult.Err) err = r.msg
                }
            },
            enabled = host.isNotBlank() && pin.length == 6 && !busy,
            colors = ButtonDefaults.buttonColors(containerColor = Ink, contentColor = Bg, disabledContainerColor = Surf2, disabledContentColor = Muted),
            modifier = Modifier.fillMaxWidth().height(54.dp),
            shape = RoundedCornerShape(16.dp),
        ) {
            if (busy) CircularProgressIndicator(Modifier.size(22.dp), color = Bg, strokeWidth = 2.dp)
            else Text("Hubungkan", fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
        }
        Row(
            Modifier
                .fillMaxWidth()
                .height(44.dp)
                .surfaceCard(14.dp)
                .clickable { restoreLauncher.launch(arrayOf("application/json", "text/plain", "*/*")) }
                .padding(horizontal = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(Icons.Default.Restore, null, tint = Muted, modifier = Modifier.size(18.dp))
            Text("Pulihkan dari Backup", color = Ink, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        }
    }

    if (landscape) {
        Row(
            Modifier.fillMaxSize().background(Bg).windowInsetsPadding(WindowInsets.safeDrawing)
                .verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(24.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                discoveryBlock()
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                formBlock()
            }
        }
    } else {
        Column(
            Modifier.fillMaxSize().background(Bg).windowInsetsPadding(WindowInsets.safeDrawing)
                .verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            discoveryBlock()
            formBlock()
            Spacer(Modifier.height(24.dp))
        }
    }
}
