package com.pcremote

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Bluetooth
import androidx.compose.material.icons.filled.BluetoothDisabled
import androidx.compose.material.icons.filled.Brightness6
import androidx.compose.material.icons.filled.BrightnessHigh
import androidx.compose.material.icons.filled.BrightnessLow
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Timer
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay

private fun radioLabel(state: String, loaded: Boolean): String = when {
    !loaded && state.isEmpty() -> "Memuat…"
    state == "on" -> "Aktif"
    state == "off" -> "Nonaktif"
    else -> "Tidak tersedia"
}

@Composable
fun PcPage() {
    val c = Core.conn
    val st by c.state.collectAsStateWithLifecycle()
    val sys by c.sys.collectAsStateWithLifecycle()

    LaunchedEffect(st) {
        if (st is Conn.Online) c.requestSys()
    }

    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(sys.timerSec, sys.timerAt) {
        now = SystemClock.elapsedRealtime()
        if (sys.timerSec > 0) {
            while (true) {
                delay(1000)
                now = SystemClock.elapsedRealtime()
            }
        }
    }
    val elapsedSec = if (sys.timerAt > 0L) ((now - sys.timerAt).coerceAtLeast(0L) / 1000L).toInt() else 0
    val remSec = (sys.timerSec - elapsedSec).coerceAtLeast(0)
    val timerActive = remSec > 0 && sys.timerAction.isNotBlank()
    var timerMode by rememberSaveable { mutableStateOf("sleep") }

    var confirm by remember { mutableStateOf<Triple<String, String, String>?>(null) }  // aksi, judul, pesan
    var confirmWifiOff by remember { mutableStateOf(false) }
    var bdrag by remember { mutableStateOf<Float?>(null) }
    var lastBright by remember { mutableLongStateOf(0L) }

    val brightOk = sys.brightness >= 0
    val displayBright = (bdrag ?: sys.brightness.coerceIn(0, 100).toFloat()).toInt()
    val wifiOn = sys.wifi == "on"
    val btOn = sys.bt == "on"
    val wide = isWideLayout()
    val narrow = isNarrowPane()
    val compact = isCompactChrome()
    val tileH = if (narrow) 72.dp else if (compact) 78.dp else 92.dp

    val brightnessCard: @Composable (Modifier) -> Unit = { cardMod ->
        Column(
            cardMod
                .fillMaxWidth()
                .clip(RoundedCornerShape(20.dp))
                .background(Surf)
                .padding(horizontal = if (narrow) 10.dp else 14.dp, vertical = if (narrow) 10.dp else 12.dp),
            verticalArrangement = Arrangement.Center,
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Brightness6, null, tint = Ink, modifier = Modifier.size(if (narrow) 18.dp else 20.dp))
                Spacer(Modifier.width(8.dp))
                Text("Kecerahan layar", color = Ink, fontSize = if (narrow) 13.sp else 14.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                Text(
                    when {
                        brightOk -> "$displayBright%"
                        !sys.loaded -> "Memuat…"
                        else -> "Tidak didukung"
                    },
                    color = Muted, fontSize = if (narrow) 12.sp else 13.sp,
                )
            }
            Row(Modifier.fillMaxWidth().padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    enabled = brightOk,
                    modifier = if (narrow) Modifier.size(34.dp) else Modifier,
                    onClick = { c.setBrightness((displayBright - 10).coerceIn(0, 100)) },
                ) {
                    Icon(Icons.Default.BrightnessLow, "Kurangi kecerahan", tint = if (brightOk) Ink else Line)
                }
                Slider(
                    value = if (brightOk) (bdrag ?: sys.brightness.coerceIn(0, 100).toFloat()) else 0f,
                    onValueChange = {
                        bdrag = it
                        val t = SystemClock.elapsedRealtime()
                        if (t - lastBright > 90) {
                            lastBright = t
                            c.setBrightness(it.toInt())
                        }
                    },
                    onValueChangeFinished = {
                        bdrag?.let { c.setBrightness(it.toInt()) }
                        bdrag = null
                    },
                    valueRange = 0f..100f,
                    enabled = brightOk,
                    colors = sliderColors(),
                    modifier = Modifier.weight(1f),
                )
                IconButton(
                    enabled = brightOk,
                    modifier = if (narrow) Modifier.size(34.dp) else Modifier,
                    onClick = { c.setBrightness((displayBright + 10).coerceIn(0, 100)) },
                ) {
                    Icon(Icons.Default.BrightnessHigh, "Tambah kecerahan", tint = if (brightOk) Ink else Line)
                }
            }
        }
    }

    val radioRow: @Composable (Modifier) -> Unit = { rowMod ->
        Row(rowMod.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Tile(
                label = "Wi-Fi",
                icon = if (wifiOn) Icons.Default.Wifi else Icons.Default.WifiOff,
                modifier = Modifier.fillMaxHeight().weight(1f),
                active = wifiOn,
                sub = radioLabel(sys.wifi, sys.loaded),
            ) {
                when {
                    sys.wifi == "none" -> Core.toasts.tryEmit("Wi-Fi tidak tersedia di PC")
                    wifiOn -> confirmWifiOff = true
                    else -> c.toggleWifi()
                }
            }
            Tile(
                label = "Bluetooth",
                icon = if (btOn) Icons.Default.Bluetooth else Icons.Default.BluetoothDisabled,
                modifier = Modifier.fillMaxHeight().weight(1f),
                active = btOn,
                sub = radioLabel(sys.bt, sys.loaded),
            ) {
                if (sys.bt == "none") Core.toasts.tryEmit("Bluetooth tidak tersedia di PC")
                else c.toggleBluetooth()
            }
        }
    }

    val timerCard: @Composable (Modifier) -> Unit = { cardMod ->
        Column(
            cardMod.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Surf).padding(if (narrow) 10.dp else 12.dp),
            verticalArrangement = Arrangement.spacedBy(if (narrow) 8.dp else 10.dp, Alignment.CenterVertically),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Timer, null, tint = if (timerActive) Good else Ink, modifier = Modifier.size(19.dp))
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Text("Timer", color = Ink, fontSize = if (narrow) 13.sp else 14.sp, fontWeight = FontWeight.Medium)
                    if (timerActive) {
                        val actLabel = if (sys.timerAction == "shutdown") "Shutdown" else "Sleep"
                        Text(
                            "$actLabel dalam ${fmtTime(remSec.toDouble())}",
                            color = Good, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                        )
                    }
                }
                if (timerActive) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(Surf2)
                            .clickable { c.setPowerTimer("", 0); Core.toasts.tryEmit("Timer dibatalkan") }
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Text("Batalkan", color = Danger, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                } else {
                    // Tombol mode ikon-saja: Sleep (bulan) & Shutdown (power)
                    Row(
                        Modifier.clip(RoundedCornerShape(12.dp)).background(Surf2).padding(3.dp),
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        val isSleep = timerMode == "sleep"
                        Box(
                            Modifier
                                .height(30.dp)
                                .width(if (narrow) 36.dp else 42.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .background(if (isSleep) Ink else Surf2)
                                .clickable { timerMode = "sleep" },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Default.Bedtime,
                                contentDescription = "Sleep",
                                tint = if (isSleep) Bg else Muted,
                                modifier = Modifier.size(17.dp),
                            )
                        }
                        val isShut = timerMode == "shutdown"
                        Box(
                            Modifier
                                .height(30.dp)
                                .width(if (narrow) 36.dp else 42.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .background(if (isShut) Danger else Surf2)
                                .clickable { timerMode = "shutdown" },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Default.PowerSettingsNew,
                                contentDescription = "Shutdown",
                                tint = if (isShut) Bg else Danger,
                                modifier = Modifier.size(17.dp),
                            )
                        }
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(if (narrow) 4.dp else 6.dp)) {
                listOf(15, 30, 60, 90, 120).forEach { min ->
                    Box(
                        Modifier
                            .weight(1f)
                            .height(if (narrow) 32.dp else 36.dp)
                            .clip(RoundedCornerShape(if (narrow) 10.dp else 12.dp))
                            .background(Surf2)
                            .clickable {
                                c.setPowerTimer(timerMode, min)
                                val label = if (timerMode == "shutdown") "Shutdown" else "Sleep"
                                Core.toasts.tryEmit("Timer $label: $min menit")
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("${min}m", color = Ink, fontSize = if (narrow) 11.5.sp else 13.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                    }
                }
            }
        }
    }

    val powerRow1: @Composable (Modifier) -> Unit = { rowMod ->
        Row(rowMod.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Tile("Lock", Icons.Default.Lock, Modifier.fillMaxHeight().weight(1f)) {
                c.power("lock")
                Core.toasts.tryEmit("PC dikunci")
            }
            Tile("Sleep", Icons.Default.Bedtime, Modifier.fillMaxHeight().weight(1f)) {
                confirm = Triple("sleep", "Tidurkan PC?", "Koneksi akan terputus sampai PC dibangunkan.")
            }
        }
    }

    val powerRow2: @Composable (Modifier) -> Unit = { rowMod ->
        Row(rowMod.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Tile("Restart", Icons.Default.RestartAlt, Modifier.fillMaxHeight().weight(1f)) {
                confirm = Triple("restart", "Restart PC?", "PC akan dimulai ulang. Simpan pekerjaan lebih dulu.")
            }
            Tile("Shutdown", Icons.Default.PowerSettingsNew, Modifier.fillMaxHeight().weight(1f), danger = true) {
                confirm = Triple("shutdown", "Matikan PC?", "PC akan mati dalam beberapa detik.")
            }
        }
    }

    if (wide) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val fillWide = maxHeight >= 250.dp
            if (fillWide) {
                Row(
                    Modifier
                        .fillMaxSize()
                        .padding(horizontal = 16.dp, vertical = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Column(
                        Modifier.weight(1f).fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        brightnessCard(Modifier.weight(1f))
                        timerCard(Modifier.weight(1f))
                    }
                    Column(
                        Modifier.weight(1f).fillMaxHeight(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        radioRow(Modifier.weight(1f))
                        powerRow1(Modifier.weight(1f))
                        powerRow2(Modifier.weight(1f))
                    }
                }
            } else {
                Row(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        brightnessCard(Modifier)
                        timerCard(Modifier)
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        radioRow(Modifier.height(tileH))
                        powerRow1(Modifier.height(tileH))
                        powerRow2(Modifier.height(tileH))
                    }
                }
            }
        }
    } else if (compact) {
        // Mode tampil layar (Portrait maupun Landscape 40%): semua kontrol ikon-saja & ramping, pas 1 layar tanpa scroll
        val iconSize = if (narrow) 20.dp else 24.dp
        val cardRadius = if (narrow) 14.dp else 18.dp
        Column(
            Modifier
                .fillMaxSize()
                .padding(horizontal = if (narrow) 10.dp else 16.dp, vertical = if (narrow) 5.dp else 8.dp),
            verticalArrangement = Arrangement.spacedBy(if (narrow) 6.dp else 10.dp),
        ) {
            // Kecerahan 1 baris ringkas (ikon saja + SlimSlider + persentase)
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(if (narrow) 40.dp else 48.dp)
                    .clip(RoundedCornerShape(cardRadius))
                    .background(Surf)
                    .padding(horizontal = if (narrow) 8.dp else 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (narrow) 6.dp else 8.dp),
            ) {
                Icon(
                    Icons.Default.BrightnessLow,
                    contentDescription = "Kurangi kecerahan",
                    tint = if (brightOk) Ink else Line,
                    modifier = Modifier
                        .size(if (narrow) 18.dp else 20.dp)
                        .clickable(enabled = brightOk) { c.setBrightness((displayBright - 10).coerceIn(0, 100)) },
                )
                SlimSlider(
                    value = if (brightOk) (bdrag ?: sys.brightness.coerceIn(0, 100).toFloat()) else 0f,
                    onValueChange = {
                        bdrag = it
                        val t = SystemClock.elapsedRealtime()
                        if (t - lastBright > 90) {
                            lastBright = t
                            c.setBrightness(it.toInt())
                        }
                    },
                    onValueChangeFinished = {
                        bdrag?.let { c.setBrightness(it.toInt()) }
                        bdrag = null
                    },
                    valueRange = 0f..100f,
                    enabled = brightOk,
                    modifier = Modifier.weight(1f),
                )
                Icon(
                    Icons.Default.BrightnessHigh,
                    contentDescription = "Tambah kecerahan",
                    tint = if (brightOk) Ink else Line,
                    modifier = Modifier
                        .size(if (narrow) 18.dp else 20.dp)
                        .clickable(enabled = brightOk) { c.setBrightness((displayBright + 10).coerceIn(0, 100)) },
                )
                Text(
                    if (brightOk) "$displayBright%" else "–",
                    color = Muted,
                    fontSize = if (narrow) 11.sp else 12.sp,
                    maxLines = 1,
                )
            }

            // Wi-Fi & Bluetooth ikon-saja
            Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(if (narrow) 6.dp else 10.dp)) {
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(cardRadius))
                        .background(if (wifiOn) Ink else Surf)
                        .clickable {
                            when {
                                sys.wifi == "none" -> Core.toasts.tryEmit("Wi-Fi tidak tersedia di PC")
                                wifiOn -> confirmWifiOff = true
                                else -> c.toggleWifi()
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (wifiOn) Icons.Default.Wifi else Icons.Default.WifiOff,
                        contentDescription = "Wi-Fi",
                        tint = if (wifiOn) Bg else Ink,
                        modifier = Modifier.size(iconSize),
                    )
                }
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(cardRadius))
                        .background(if (btOn) Ink else Surf)
                        .clickable {
                            if (sys.bt == "none") Core.toasts.tryEmit("Bluetooth tidak tersedia di PC")
                            else c.toggleBluetooth()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (btOn) Icons.Default.Bluetooth else Icons.Default.BluetoothDisabled,
                        contentDescription = "Bluetooth",
                        tint = if (btOn) Bg else Ink,
                        modifier = Modifier.size(iconSize),
                    )
                }
            }

            // Timer ringkas (ikon timer + mode ikon Sleep/Shutdown + tombol menit)
            Column(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(cardRadius))
                    .background(Surf)
                    .padding(if (narrow) 8.dp else 10.dp),
                verticalArrangement = Arrangement.spacedBy(if (narrow) 6.dp else 8.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Timer, "Timer", tint = if (timerActive) Good else Ink, modifier = Modifier.size(if (narrow) 18.dp else 20.dp))
                    if (timerActive) {
                        Spacer(Modifier.width(6.dp))
                        Text(
                            fmtTime(remSec.toDouble()),
                            color = Good,
                            fontSize = if (narrow) 12.sp else 13.sp,
                            fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        Box(
                            Modifier
                                .size(if (narrow) 28.dp else 30.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .background(Surf2)
                                .clickable { c.setPowerTimer("", 0); Core.toasts.tryEmit("Timer dibatalkan") },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.Default.Close, "Batalkan timer", tint = Danger, modifier = Modifier.size(16.dp))
                        }
                    } else {
                        Spacer(Modifier.weight(1f))
                        Row(
                            Modifier.clip(RoundedCornerShape(10.dp)).background(Surf2).padding(2.dp),
                            horizontalArrangement = Arrangement.spacedBy(2.dp),
                        ) {
                            val isSleep = timerMode == "sleep"
                            Box(
                                Modifier
                                    .height(if (narrow) 26.dp else 28.dp)
                                    .width(if (narrow) 34.dp else 38.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (isSleep) Ink else Surf2)
                                    .clickable { timerMode = "sleep" },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(Icons.Default.Bedtime, "Sleep", tint = if (isSleep) Bg else Muted, modifier = Modifier.size(16.dp))
                            }
                            val isShut = timerMode == "shutdown"
                            Box(
                                Modifier
                                    .height(if (narrow) 26.dp else 28.dp)
                                    .width(if (narrow) 34.dp else 38.dp)
                                    .clip(RoundedCornerShape(8.dp))
                                    .background(if (isShut) Danger else Surf2)
                                    .clickable { timerMode = "shutdown" },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(Icons.Default.PowerSettingsNew, "Shutdown", tint = if (isShut) Bg else Danger, modifier = Modifier.size(16.dp))
                            }
                        }
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(if (narrow) 4.dp else 6.dp)) {
                    listOf(15, 30, 60, 90, 120).forEach { min ->
                        Box(
                            Modifier
                                .weight(1f)
                                .height(if (narrow) 28.dp else 34.dp)
                                .clip(RoundedCornerShape(if (narrow) 9.dp else 11.dp))
                                .background(Surf2)
                                .clickable {
                                    c.setPowerTimer(timerMode, min)
                                    val label = if (timerMode == "shutdown") "Shutdown" else "Sleep"
                                    Core.toasts.tryEmit("Timer $label: $min menit")
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("${min}m", color = Ink, fontSize = if (narrow) 11.sp else 12.5.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                        }
                    }
                }
            }

            // 4 tombol daya ikon-saja (Lock, Sleep, Restart, Shutdown)
            Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(if (narrow) 5.dp else 8.dp)) {
                CompactPcBtn(Icons.Default.Lock, "Lock", Modifier.weight(1f).fillMaxHeight(), narrow = narrow) {
                    c.power("lock")
                    Core.toasts.tryEmit("PC dikunci")
                }
                CompactPcBtn(Icons.Default.Bedtime, "Sleep", Modifier.weight(1f).fillMaxHeight(), narrow = narrow) {
                    confirm = Triple("sleep", "Tidurkan PC?", "Koneksi akan terputus sampai PC dibangunkan.")
                }
                CompactPcBtn(Icons.Default.RestartAlt, "Restart", Modifier.weight(1f).fillMaxHeight(), narrow = narrow) {
                    confirm = Triple("restart", "Restart PC?", "PC akan dimulai ulang. Simpan pekerjaan lebih dulu.")
                }
                CompactPcBtn(Icons.Default.PowerSettingsNew, "Shutdown", Modifier.weight(1f).fillMaxHeight(), danger = true, narrow = narrow) {
                    confirm = Triple("shutdown", "Matikan PC?", "PC akan mati dalam beberapa detik.")
                }
            }
        }
    } else {
        // Portrait penuh: kartu kontrol mengisi penuh layar tanpa ruang kosong di bagian bawah
        BoxWithConstraints(Modifier.fillMaxSize()) {
            if (maxHeight >= 500.dp) {
                Column(
                    Modifier
                        .fillMaxSize()
                        .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    brightnessCard(Modifier)
                    radioRow(Modifier.weight(1f))
                    timerCard(Modifier)
                    powerRow1(Modifier.weight(1f))
                    powerRow2(Modifier.weight(1f))
                }
            } else {
                Column(
                    Modifier
                        .fillMaxSize()
                        .verticalScroll(rememberScrollState())
                        .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    brightnessCard(Modifier)
                    radioRow(Modifier.height(tileH))
                    timerCard(Modifier)
                    powerRow1(Modifier.height(tileH))
                    powerRow2(Modifier.height(tileH))
                }
            }
        }
    }

    if (confirmWifiOff) {
        AlertDialog(
            onDismissRequest = { confirmWifiOff = false },
            title = { Text("Matikan Wi-Fi PC?") },
            text = { Text("Jika PC terhubung lewat Wi-Fi, koneksi ke HP akan terputus.") },
            confirmButton = {
                TextButton(onClick = {
                    c.toggleWifi()
                    confirmWifiOff = false
                }) { Text("Matikan", color = Danger) }
            },
            dismissButton = { TextButton(onClick = { confirmWifiOff = false }) { Text("Batal") } },
        )
    }

    confirm?.let { (action, title, msg) ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(title) },
            text = { Text(msg) },
            confirmButton = {
                TextButton(onClick = {
                    c.power(action)
                    confirm = null
                }) { Text("Ya", color = if (action == "shutdown") Danger else Ink) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Batal") } },
        )
    }
}

@Composable
private fun CompactPcBtn(
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    desc: String,
    modifier: Modifier = Modifier,
    danger: Boolean = false,
    narrow: Boolean = false,
    onClick: () -> Unit,
) {
    val fg = if (danger) Danger else Ink
    Box(
        modifier
            .clip(RoundedCornerShape(if (narrow) 14.dp else 18.dp))
            .background(Surf)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, desc, tint = fg, modifier = Modifier.size(if (narrow) 20.dp else 23.dp))
    }
}
