package com.pcremote

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.filled.Wifi
import androidx.compose.material.icons.filled.WifiOff
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay

/**
 * Halaman PC V2 — Unified Control Center:
 * Kecerahan + Volume PC (+ Mixer Aplikasi), Wi-Fi & Bluetooth, Timer otomatis, dan Daya PC.
 */
@Composable
fun PcPage() {
    val c = Core.conn
    val st by c.state.collectAsStateWithLifecycle()
    val sys by c.sys.collectAsStateWithLifecycle()
    val a by c.audio.collectAsStateWithLifecycle()
    val hf = LocalHapticFeedback.current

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
    var showMixer by rememberSaveable { mutableStateOf(false) }

    var bdrag by remember { mutableStateOf<Float?>(null) }
    var lastBright by remember { mutableLongStateOf(0L) }

    var vdrag by remember { mutableStateOf<Float?>(null) }
    var vHoldUntil by remember { mutableLongStateOf(0L) }
    var lastVol by remember { mutableLongStateOf(0L) }
    LaunchedEffect(vHoldUntil) {
        if (vHoldUntil > 0L) {
            val wait = (vHoldUntil - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            if (wait > 0L) delay(wait)
            vdrag = null
            vHoldUntil = 0L
        }
    }
    val volShown = if (vdrag != null && (SystemClock.elapsedRealtime() < vHoldUntil || vHoldUntil == 0L)) vdrag!! else a.vol.toFloat()

    val brightOk = sys.brightness >= 0
    val displayBright = (bdrag ?: sys.brightness.coerceIn(0, 100).toFloat()).toInt()
    val wifiOn = sys.wifi == "on"
    val btOn = sys.bt == "on"
    val wide = isWideLayout()
    val narrow = isNarrowPane()
    val compact = isCompactChrome()

    // Kartu 1: Layar & Suara (Kecerahan + Volume PC + tombol bundar Mixer Aplikasi)
    val displayAndSoundCard: @Composable (Boolean) -> Unit = { tight ->
        val padH = if (narrow) 12.dp else if (tight) 14.dp else 16.dp
        val padV = if (narrow) 10.dp else if (tight) 12.dp else 14.dp
        Column(
            Modifier
                .fillMaxWidth()
                .surfaceCard(if (narrow) 16.dp else 20.dp)
                .padding(horizontal = padH, vertical = padV),
            verticalArrangement = Arrangement.spacedBy(if (narrow) 8.dp else if (tight) 10.dp else 12.dp),
        ) {
            // Kecerahan
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Brightness6, null, tint = if (brightOk) Ink else Muted, modifier = Modifier.size(if (narrow) 17.dp else 19.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Kecerahan", color = Ink, fontSize = if (narrow) 13.sp else 14.5.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                    Text(
                        when {
                            brightOk -> "$displayBright%"
                            !sys.loaded -> "…"
                            else -> "–"
                        },
                        color = Muted,
                        fontSize = if (narrow) 12.5.sp else 14.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
                CleanSlider(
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
                    slim = tight,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            InsetDivider(startInset = 0.dp)

            // Volume PC + Tombol Mixer Aplikasi
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (narrow) 8.dp else 12.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            if (a.muted || a.vol == 0) Icons.Default.VolumeOff else Icons.Default.VolumeUp,
                            contentDescription = "Mute volume PC",
                            tint = if (a.muted) Danger else Ink,
                            modifier = Modifier
                                .size(if (narrow) 17.dp else 19.dp)
                                .clickable {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    c.toggleMute()
                                },
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Volume PC", color = Ink, fontSize = if (narrow) 13.sp else 14.5.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                        Text(
                            if (a.muted) "Bisu" else "${volShown.toInt()}%",
                            color = if (a.muted) Danger else Muted,
                            fontSize = if (narrow) 12.5.sp else 14.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    CleanSlider(
                        value = volShown,
                        onValueChange = {
                            vdrag = it
                            vHoldUntil = 0L
                            val t = SystemClock.elapsedRealtime()
                            if (t - lastVol > 50) {
                                lastVol = t
                                c.setVol(it.toInt())
                            }
                        },
                        onValueChangeFinished = {
                            vdrag?.let { c.setVol(it.toInt()) }
                            vHoldUntil = SystemClock.elapsedRealtime() + 300L
                        },
                        valueRange = 0f..100f,
                        slim = tight,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                V2IconCircleBtn(
                    icon = Icons.Default.Tune,
                    contentDescription = "Volume aplikasi",
                    onClick = { showMixer = true },
                    size = if (narrow) 36.dp else if (tight) 40.dp else 44.dp,
                    iconSize = if (narrow) 18.dp else 20.dp,
                    active = showMixer,
                    bg = Surf2,
                )
            }
        }
    }

    // Baris Konektivitas (Wi-Fi & Bluetooth — tanpa teks status, #0A6CDB saat aktif)
    val connectivityRow: @Composable (Boolean) -> Unit = { tight ->
        val h = when {
            wide -> 62.dp
            narrow -> 44.dp
            tight -> 48.dp
            else -> 54.dp
        }
        val rad = if (narrow) 14.dp else 16.dp
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(if (narrow) 8.dp else 10.dp)) {
            ConnectivityPillBtn(
                label = "Wi-Fi",
                icon = if (wifiOn) Icons.Default.Wifi else Icons.Default.WifiOff,
                active = wifiOn,
                compact = narrow,
                modifier = Modifier.weight(1f).height(h),
                radius = rad,
            ) {
                when {
                    sys.wifi == "none" -> Core.toasts.tryEmit("Wi-Fi tidak tersedia di PC")
                    wifiOn -> confirmWifiOff = true
                    else -> c.toggleWifi()
                }
            }
            ConnectivityPillBtn(
                label = "Bluetooth",
                icon = if (btOn) Icons.Default.Bluetooth else Icons.Default.BluetoothDisabled,
                active = btOn,
                compact = narrow,
                modifier = Modifier.weight(1f).height(h),
                radius = rad,
            ) {
                if (sys.bt == "none") Core.toasts.tryEmit("Bluetooth tidak tersedia di PC")
                else c.toggleBluetooth()
            }
        }
    }

    // Kartu Timer otomatis V2
    val timerCard: @Composable (Boolean) -> Unit = { tight ->
        Column(
            Modifier
                .fillMaxWidth()
                .surfaceCard(if (narrow) 16.dp else 20.dp)
                .padding(horizontal = if (narrow) 12.dp else 16.dp, vertical = if (narrow) 10.dp else if (tight) 12.dp else 14.dp),
            verticalArrangement = Arrangement.spacedBy(if (narrow) 8.dp else 10.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Timer otomatis",
                    color = Ink,
                    fontSize = if (narrow) 13.5.sp else 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f).padding(end = 6.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (timerActive) {
                    val actLabel = if (sys.timerAction == "shutdown") "Shutdown" else "Sleep"
                    Text(
                        "$actLabel · ${fmtTime(remSec.toDouble())}",
                        color = Good,
                        fontSize = if (narrow) 11.5.sp else 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(end = 8.dp),
                    )
                    Text(
                        "Batalkan",
                        color = Danger,
                        fontSize = if (narrow) 11.5.sp else 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier
                            .clip(RoundedCornerShape(8.dp))
                            .clickable {
                                c.setPowerTimer("", 0)
                                Core.toasts.tryEmit("Timer dibatalkan")
                            }
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                    )
                } else {
                    Text("Nonaktif", color = Muted, fontSize = if (narrow) 12.sp else 13.sp)
                }
            }

            V2SegmentedControl(
                options = listOf("Sleep", "Shutdown"),
                selectedIndex = if (timerMode == "shutdown") 1 else 0,
                onSelect = { idx -> timerMode = if (idx == 1) "shutdown" else "sleep" },
                height = if (narrow) 34.dp else if (tight) 38.dp else 40.dp,
                trackBg = Bg,
                fontSize = if (narrow) 12.5.sp else 13.5.sp,
                modifier = Modifier.fillMaxWidth(),
            )

            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(if (narrow) 5.dp else 7.dp)) {
                listOf(15, 30, 60, 90, 120).forEach { min ->
                    Box(
                        Modifier
                            .weight(1f)
                            .height(if (narrow) 34.dp else if (tight) 38.dp else 42.dp)
                            .clip(RoundedCornerShape(if (narrow) 10.dp else 12.dp))
                            .background(Surf2)
                            .clickable {
                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                c.setPowerTimer(timerMode, min)
                                val label = if (timerMode == "shutdown") "Shutdown" else "Sleep"
                                Core.toasts.tryEmit("Timer $label: $min menit")
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            "${min}m",
                            color = Ink,
                            fontSize = if (narrow) 12.sp else 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }

    // 4-tile horizontal PowerRow (dipakai di Landscape, Portrait + Layar, dan Landscape + Layar)
    val compactPowerRow: @Composable () -> Unit = {
        val h = when {
            wide -> 92.dp
            narrow -> 62.dp
            else -> 74.dp
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(if (narrow) 6.dp else 10.dp)) {
            PowerGridTile("Kunci", Icons.Default.Lock, Ink, narrow, Modifier.weight(1f).height(h)) {
                c.power("lock")
                Core.toasts.tryEmit("PC dikunci")
            }
            PowerGridTile("Sleep", Icons.Default.Bedtime, Ink, narrow, Modifier.weight(1f).height(h)) {
                confirm = Triple("sleep", "Tidurkan PC?", "Koneksi akan terputus sampai PC dibangunkan.")
            }
            PowerGridTile("Restart", Icons.Default.RestartAlt, Warn, narrow, Modifier.weight(1f).height(h)) {
                confirm = Triple("restart", "Restart PC?", "PC akan dimulai ulang. Simpan pekerjaan lebih dulu.")
            }
            PowerGridTile("Shutdown", Icons.Default.PowerSettingsNew, Danger, narrow, Modifier.weight(1f).height(h)) {
                confirm = Triple("shutdown", "Matikan PC?", "PC akan mati dalam beberapa detik.")
            }
        }
    }

    // 2 kartu grup vertikal Daya (khusus Portrait tanpa layar — Figma V2 783:3195)
    val portraitPowerCards: @Composable () -> Unit = {
        GroupedCard(radius = 16.dp) {
            PowerListRow("Kunci layar", Icons.Default.Lock, Ink) {
                c.power("lock")
                Core.toasts.tryEmit("PC dikunci")
            }
            InsetDivider(startInset = 50.dp)
            PowerListRow("Sleep", Icons.Default.Bedtime, Ink) {
                confirm = Triple("sleep", "Tidurkan PC?", "Koneksi akan terputus sampai PC dibangunkan.")
            }
        }
        GroupedCard(radius = 16.dp) {
            PowerListRow("Restart", Icons.Default.RestartAlt, Warn) {
                confirm = Triple("restart", "Restart PC?", "PC akan dimulai ulang. Simpan pekerjaan lebih dulu.")
            }
            InsetDivider(startInset = 50.dp)
            PowerListRow("Shutdown", Icons.Default.PowerSettingsNew, Danger) {
                confirm = Triple("shutdown", "Matikan PC?", "PC akan mati dalam beberapa detik.")
            }
        }
    }

    if (wide) {
        // Landscape tanpa layar V2 (785:5811): 2 kolom seimbang
        Row(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 16.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                displayAndSoundCard(false)
                connectivityRow(false)
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                timerCard(false)
                compactPowerRow()
            }
        }
    } else if (compact) {
        // Portrait + Layar (785:4701) & Landscape + Layar (785:7273)
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = if (narrow) 12.dp else 16.dp, vertical = if (narrow) 8.dp else 6.dp),
            verticalArrangement = Arrangement.spacedBy(if (narrow) 8.dp else 10.dp),
        ) {
            displayAndSoundCard(true)
            connectivityRow(true)
            timerCard(true)
            compactPowerRow()
            Spacer(Modifier.height(4.dp))
        }
    } else {
        // Portrait penuh V2 (783:3195)
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            displayAndSoundCard(false)
            connectivityRow(false)
            timerCard(false)
            portraitPowerCards()
            Spacer(Modifier.height(4.dp))
        }
    }

    if (showMixer) {
        AppMixerDialog(onDismiss = { showMixer = false })
    }

    if (confirmWifiOff) {
        V2AlertDialog(
            title = "Matikan Wi-Fi PC?",
            message = "Jika PC terhubung lewat Wi-Fi, koneksi ke HP akan terputus.",
            confirmLabel = "Matikan",
            confirmColor = DangerFill,
            onConfirm = {
                c.toggleWifi()
                confirmWifiOff = false
            },
            onDismiss = { confirmWifiOff = false },
        )
    }

    confirm?.let { (action, title, msg) ->
        V2AlertDialog(
            title = title,
            message = msg,
            confirmLabel = when (action) {
                "shutdown" -> "Matikan"
                "restart" -> "Restart"
                else -> "Tidurkan"
            },
            confirmColor = when (action) {
                "shutdown" -> DangerFill
                "restart" -> Warn
                else -> Accent
            },
            onConfirm = {
                c.power(action)
                confirm = null
            },
            onDismiss = { confirm = null },
        )
    }
}

@Composable
private fun ConnectivityPillBtn(
    label: String,
    icon: ImageVector,
    active: Boolean,
    compact: Boolean,
    modifier: Modifier,
    radius: androidx.compose.ui.unit.Dp,
    onClick: () -> Unit,
) {
    val hf = LocalHapticFeedback.current
    Row(
        modifier
            .clip(RoundedCornerShape(radius))
            .background(if (active) Accent else Surf)
            .clickable {
                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            }
            .padding(horizontal = if (compact) 10.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp, Alignment.CenterHorizontally),
    ) {
        Icon(icon, null, tint = Ink, modifier = Modifier.size(if (compact) 18.dp else 20.dp))
        Text(
            label,
            color = Ink,
            fontSize = if (compact) 13.sp else 15.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PowerListRow(
    label: String,
    icon: ImageVector,
    tint: Color,
    onClick: () -> Unit,
) {
    val hf = LocalHapticFeedback.current
    Row(
        Modifier
            .fillMaxWidth()
            .height(52.dp)
            .clickable {
                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            }
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(20.dp))
        Text(label, color = tint, fontSize = 15.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
        Icon(Icons.Default.KeyboardArrowRight, null, tint = Muted, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun PowerGridTile(
    label: String,
    icon: ImageVector,
    tint: Color,
    compact: Boolean,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val hf = LocalHapticFeedback.current
    Column(
        modifier
            .clip(RoundedCornerShape(if (compact) 14.dp else 18.dp))
            .background(Surf)
            .clickable {
                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            }
            .padding(horizontal = 6.dp, vertical = 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 6.dp, Alignment.CenterVertically),
    ) {
        Icon(icon, label, tint = tint, modifier = Modifier.size(if (compact) 20.dp else 23.dp))
        Text(
            label,
            color = tint,
            fontSize = if (compact) 11.sp else 13.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
