package com.pcremote

import android.os.SystemClock
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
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
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.runtime.mutableIntStateOf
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
    // Skala durasi pintar (1–15m per 1m, 20–60m per 5m, 75–360m per 15m) agar presisi & bebas pilih 1 menit – 6 jam
    val timerSteps = remember {
        buildList {
            for (m in 1..15) add(m)
            for (m in 20..60 step 5) add(m)
            for (m in 75..360 step 15) add(m)
        }
    }
    var timerStepIdx by rememberSaveable { mutableIntStateOf(17) } // default 30 menit (index 17)
    val selectedMin = timerSteps[timerStepIdx.coerceIn(0, timerSteps.lastIndex)]
    fun fmtMinLabel(m: Int): String = when {
        m < 60 -> "${m}m"
        m % 60 == 0 -> "${m / 60}j"
        else -> "${m / 60}j ${m % 60}m"
    }

    var confirm by remember { mutableStateOf<Triple<String, String, String>?>(null) }  // aksi, judul, pesan
    var confirmWifiOff by remember { mutableStateOf(false) }
    var showMixer by rememberSaveable { mutableStateOf(false) }

    var bdrag by remember { mutableStateOf<Float?>(null) }
    var bHoldUntil by remember { mutableLongStateOf(0L) }
    var lastBright by remember { mutableLongStateOf(0L) }
    LaunchedEffect(bHoldUntil) {
        if (bHoldUntil > 0L) {
            val wait = (bHoldUntil - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            if (wait > 0L) delay(wait)
            bdrag = null
            bHoldUntil = 0L
        }
    }
    val brightShown = if (bdrag != null && (SystemClock.elapsedRealtime() < bHoldUntil || bHoldUntil == 0L)) {
        bdrag!!
    } else {
        sys.brightness.coerceIn(0, 100).toFloat()
    }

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
    val displayBright = brightShown.toInt()
    val wifiOn = sys.wifi == "on"
    val btOn = sys.bt == "on"
    val wide = isWideLayout()
    val narrow = isNarrowPane()
    val compact = isCompactChrome()

    // Kartu 1: Layar & Suara (Kecerahan + Volume PC + tombol bundar Mixer Aplikasi)
    val displayAndSoundCard: @Composable (Boolean, Modifier) -> Unit = { tight, mod ->
        val padH = if (narrow) 12.dp else if (tight) 14.dp else 16.dp
        val padV = if (narrow) 12.dp else if (tight) 10.dp else 14.dp
        Column(
            mod
                .fillMaxWidth()
                .surfaceCard(if (narrow) 16.dp else 20.dp)
                .padding(horizontal = padH, vertical = padV),
            verticalArrangement = Arrangement.spacedBy(if (narrow) 10.dp else if (tight) 7.dp else 12.dp, Alignment.CenterVertically),
        ) {
            // Kecerahan
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.Brightness6, null, tint = if (brightOk) Ink else Muted, modifier = Modifier.size(if (narrow) 18.dp else 19.dp))
                    Spacer(Modifier.width(8.dp))
                    Text("Kecerahan", color = Ink, fontSize = if (narrow) 13.5.sp else 14.5.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                    Text(
                        when {
                            brightOk -> "$displayBright%"
                            !sys.loaded -> "…"
                            else -> "–"
                        },
                        color = Muted,
                        fontSize = if (narrow) 13.sp else 14.sp,
                        fontWeight = FontWeight.Medium,
                    )
                }
                CleanSlider(
                    value = if (brightOk) brightShown else 0f,
                    onValueChange = {
                        bdrag = it
                        bHoldUntil = 0L
                        val t = SystemClock.elapsedRealtime()
                        if (t - lastBright > 90) {
                            lastBright = t
                            c.setBrightness(it.toInt())
                        }
                    },
                    onValueChangeFinished = {
                        bdrag?.let { c.setBrightness(it.toInt()) }
                        bHoldUntil = SystemClock.elapsedRealtime() + 350L
                    },
                    valueRange = 0f..100f,
                    enabled = brightOk,
                    slim = tight && !narrow,
                    modifier = Modifier.fillMaxWidth(),
                )
            }

            InsetDivider(startInset = 0.dp)

            // Volume PC + Tombol Mixer Aplikasi
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (narrow) 10.dp else 12.dp),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            if (a.muted || a.vol == 0) Icons.Default.VolumeOff else Icons.Default.VolumeUp,
                            contentDescription = "Mute volume PC",
                            tint = if (a.muted) Danger else Ink,
                            modifier = Modifier
                                .size(if (narrow) 18.dp else 19.dp)
                                .clickable {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    c.toggleMute()
                                },
                        )
                        Spacer(Modifier.width(8.dp))
                        Text("Volume PC", color = Ink, fontSize = if (narrow) 13.5.sp else 14.5.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
                        Text(
                            if (a.muted) "Bisu" else "${volShown.toInt()}%",
                            color = if (a.muted) Danger else Muted,
                            fontSize = if (narrow) 13.sp else 14.sp,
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
                        slim = tight && !narrow,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                V2IconCircleBtn(
                    icon = Icons.Default.Tune,
                    contentDescription = "Volume aplikasi",
                    onClick = { showMixer = true },
                    size = if (narrow) 40.dp else if (tight) 38.dp else 44.dp,
                    iconSize = if (narrow) 19.dp else 20.dp,
                    active = showMixer,
                    bg = Surf2,
                )
            }
        }
    }

    // Baris Konektivitas (Wi-Fi & Bluetooth — tanpa teks status, #0A6CDB saat aktif)
    val connectivityRow: @Composable (Boolean, Modifier) -> Unit = { tight, mod ->
        val rad = if (narrow) 14.dp else 16.dp
        Row(mod.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(if (narrow) 8.dp else 10.dp)) {
            ConnectivityPillBtn(
                label = "Wi-Fi",
                icon = if (wifiOn) Icons.Default.Wifi else Icons.Default.WifiOff,
                active = wifiOn,
                compact = tight && !wide,
                modifier = Modifier.weight(1f).fillMaxHeight(),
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
                compact = tight && !wide,
                modifier = Modifier.weight(1f).fillMaxHeight(),
                radius = rad,
            ) {
                if (sys.bt == "none") Core.toasts.tryEmit("Bluetooth tidak tersedia di PC")
                else c.toggleBluetooth()
            }
        }
    }

    // Kartu Timer otomatis V2 (4 aksi: Kunci / Sleep / Restart / Matikan + slider bebas 1 mnt – 6 jam)
    val timerCard: @Composable (Boolean, Modifier) -> Unit = { tight, mod ->
        val modeKeys = listOf("lock", "sleep", "restart", "shutdown")
        val modeLabels = if (narrow) listOf("Kunci", "Sleep", "Reset", "Mati") else listOf("Kunci", "Sleep", "Restart", "Matikan")
        val modeIdx = modeKeys.indexOf(timerMode).coerceAtLeast(0)
        fun timerActionTitle(key: String): String = when (key) {
            "lock" -> "Kunci"
            "restart" -> "Restart"
            "shutdown" -> "Shutdown"
            else -> "Sleep"
        }
        Column(
            mod
                .fillMaxWidth()
                .surfaceCard(if (narrow) 16.dp else 20.dp)
                .padding(horizontal = if (narrow) 12.dp else 16.dp, vertical = if (narrow) 12.dp else if (tight) 10.dp else 14.dp),
            verticalArrangement = Arrangement.spacedBy(if (narrow) 10.dp else if (tight) 7.dp else 10.dp, Alignment.CenterVertically),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Timer otomatis",
                    color = Ink,
                    fontSize = if (narrow) 14.sp else 15.sp,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f).padding(end = 6.dp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (timerActive) {
                    val actLabel = timerActionTitle(sys.timerAction)
                    Text(
                        "$actLabel · ${fmtTime(remSec.toDouble())}",
                        color = Good,
                        fontSize = if (narrow) 12.sp else 13.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(end = 8.dp),
                    )
                    Text(
                        "Batalkan",
                        color = Danger,
                        fontSize = if (narrow) 12.sp else 13.sp,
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
                    Text(fmtMinLabel(selectedMin), color = AccentTint, fontSize = if (narrow) 12.5.sp else 13.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }

            V2SegmentedControl(
                options = modeLabels,
                selectedIndex = modeIdx,
                onSelect = { idx -> timerMode = modeKeys[idx] },
                height = if (narrow) 36.dp else if (tight) 34.dp else 38.dp,
                trackBg = Bg,
                fontSize = if (narrow) 11.5.sp else 12.5.sp,
                modifier = Modifier.fillMaxWidth(),
            )

            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (narrow) 8.dp else 10.dp),
            ) {
                CleanSlider(
                    value = timerStepIdx.toFloat(),
                    onValueChange = { timerStepIdx = kotlin.math.round(it).toInt().coerceIn(0, timerSteps.lastIndex) },
                    valueRange = 0f..timerSteps.lastIndex.toFloat(),
                    slim = tight && !narrow,
                    modifier = Modifier.weight(1f),
                )
                val (goInt, goScale) = rememberPressInteraction(0.94f)
                Box(
                    Modifier
                        .scaleLayer(goScale)
                        .height(if (narrow) 36.dp else if (tight) 34.dp else 38.dp)
                        .clip(RoundedCornerShape(11.dp))
                        .background(Accent)
                        .clickable(interactionSource = goInt, indication = LocalIndication.current) {
                            hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            c.setPowerTimer(timerMode, selectedMin)
                            Core.toasts.tryEmit("Timer ${timerActionTitle(timerMode)}: ${fmtMinLabel(selectedMin)}")
                        }
                        .padding(horizontal = if (narrow) 12.dp else 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (timerActive) "Ubah" else "Mulai",
                        color = Ink,
                        fontSize = if (narrow) 12.5.sp else 13.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }
            }
        }
    }

    // 4-tile horizontal PowerRow (dipakai di Landscape, Portrait + Layar, dan Landscape + Layar)
    val compactPowerRow: @Composable (Modifier) -> Unit = { mod ->
        Row(mod.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(if (narrow) 7.dp else 10.dp)) {
            PowerGridTile("Kunci", Icons.Default.Lock, Ink, narrow, Modifier.weight(1f).fillMaxHeight()) {
                c.power("lock")
                Core.toasts.tryEmit("PC dikunci")
            }
            PowerGridTile("Sleep", Icons.Default.Bedtime, Ink, narrow, Modifier.weight(1f).fillMaxHeight()) {
                confirm = Triple("sleep", "Tidurkan PC?", "Koneksi akan terputus sampai PC dibangunkan.")
            }
            PowerGridTile("Restart", Icons.Default.RestartAlt, Warn, narrow, Modifier.weight(1f).fillMaxHeight()) {
                confirm = Triple("restart", "Restart PC?", "PC akan dimulai ulang. Simpan pekerjaan lebih dulu.")
            }
            PowerGridTile("Shutdown", Icons.Default.PowerSettingsNew, Danger, narrow, Modifier.weight(1f).fillMaxHeight()) {
                confirm = Triple("shutdown", "Matikan PC?", "PC akan mati dalam beberapa detik.")
            }
        }
    }

    // 2 kartu grup vertikal Daya (khusus Portrait tanpa layar — tinggi Kunci layar, Sleep, Restart, Shutdown 100% sama & konsisten)
    val portraitPowerCards: @Composable (androidx.compose.ui.unit.Dp, Modifier) -> Unit = { gap, mod ->
        Column(mod.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(gap)) {
            GroupedCard(Modifier.weight(1f), radius = 16.dp) {
                PowerListRow("Kunci layar", Icons.Default.Lock, Ink, Modifier.weight(1f)) {
                    c.power("lock")
                    Core.toasts.tryEmit("PC dikunci")
                }
                InsetDivider(startInset = 50.dp)
                PowerListRow("Sleep", Icons.Default.Bedtime, Ink, Modifier.weight(1f)) {
                    confirm = Triple("sleep", "Tidurkan PC?", "Koneksi akan terputus sampai PC dibangunkan.")
                }
            }
            GroupedCard(Modifier.weight(1f), radius = 16.dp) {
                PowerListRow("Restart", Icons.Default.RestartAlt, Warn, Modifier.weight(1f)) {
                    confirm = Triple("restart", "Restart PC?", "PC akan dimulai ulang. Simpan pekerjaan lebih dulu.")
                }
                InsetDivider(startInset = 50.dp)
                PowerListRow("Shutdown", Icons.Default.PowerSettingsNew, Danger, Modifier.weight(1f)) {
                    confirm = Triple("shutdown", "Matikan PC?", "PC akan mati dalam beberapa detik.")
                }
            }
        }
    }

    if (wide) {
        // Landscape tanpa layar: NON-SCROLL, 2 kolom simetris (baris atas & tombol bawah sejajar sama tinggi)
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val shortLand = maxHeight < 290.dp
            val gap = if (shortLand) 8.dp else 12.dp
            Row(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp, vertical = if (shortLand) 6.dp else 10.dp),
                horizontalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(gap)) {
                    displayAndSoundCard(true, Modifier.weight(1.30f))
                    connectivityRow(shortLand, Modifier.weight(0.70f).heightIn(min = 60.dp, max = 92.dp))
                }
                Column(Modifier.weight(1f).fillMaxHeight(), verticalArrangement = Arrangement.spacedBy(gap)) {
                    timerCard(true, Modifier.weight(1.30f))
                    compactPowerRow(Modifier.weight(0.70f).heightIn(min = 60.dp, max = 92.dp))
                }
            }
        }
    } else if (narrow) {
        // Landscape + Tampil Layar: TETAP SCROLLABLE dengan ukuran tombol lega agar nyaman ditekan
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            displayAndSoundCard(false, Modifier)
            connectivityRow(false, Modifier.height(48.dp))
            timerCard(false, Modifier)
            compactPowerRow(Modifier.height(70.dp))
            Spacer(Modifier.height(4.dp))
        }
    } else if (compact) {
        // Portrait + Tampil Layar: NON-SCROLL, padat & seimbang pas satu layar
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val veryTight = maxHeight < 400.dp
            val gap = if (veryTight) 6.dp else 9.dp
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 16.dp, vertical = if (veryTight) 4.dp else 6.dp),
                verticalArrangement = Arrangement.spacedBy(gap),
            ) {
                displayAndSoundCard(true, Modifier)
                connectivityRow(true, Modifier.height(if (veryTight) 42.dp else 48.dp))
                timerCard(true, Modifier)
                compactPowerRow(Modifier.weight(1f).heightIn(min = 56.dp, max = 88.dp))
            }
        }
    } else {
        // Portrait tanpa layar: NON-SCROLL, pas penuh & 4 tombol Daya (Kunci layar, Sleep, Restart, Shutdown) 100% sama tinggi
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val snug = maxHeight < 620.dp
            val gap = if (snug) 9.dp else 12.dp
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = if (snug) 8.dp else 12.dp),
                verticalArrangement = Arrangement.spacedBy(gap),
            ) {
                displayAndSoundCard(snug, Modifier)
                connectivityRow(snug, Modifier.height(if (snug) 48.dp else 54.dp))
                timerCard(snug, Modifier)
                portraitPowerCards(gap, Modifier.weight(1f).heightIn(min = 176.dp, max = 236.dp))
            }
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
    val (interaction, scale) = rememberPressInteraction(0.95f)
    val bg by animateColorAsState(if (active) Accent else Surf, tween(170), label = "connPillBg")
    Row(
        modifier
            .scaleLayer(scale)
            .clip(RoundedCornerShape(radius))
            .background(bg)
            .clickable(interactionSource = interaction, indication = LocalIndication.current) {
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
            fontSize = if (compact) 13.5.sp else 15.sp,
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
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val hf = LocalHapticFeedback.current
    val (interaction, scale) = rememberPressInteraction(0.98f)
    Row(
        modifier
            .fillMaxWidth()
            .scaleLayer(scale)
            .clickable(interactionSource = interaction, indication = LocalIndication.current) {
                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            }
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(icon, null, tint = tint, modifier = Modifier.size(20.dp))
        Text(label, color = tint, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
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
    val (interaction, scale) = rememberPressInteraction(0.94f)
    Column(
        modifier
            .scaleLayer(scale)
            .clip(RoundedCornerShape(if (compact) 14.dp else 18.dp))
            .background(Surf)
            .clickable(interactionSource = interaction, indication = LocalIndication.current) {
                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            }
            .padding(horizontal = 6.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(if (compact) 4.dp else 6.dp, Alignment.CenterVertically),
    ) {
        Icon(icon, label, tint = tint, modifier = Modifier.size(if (compact) 20.dp else 23.dp))
        Text(
            label,
            color = tint,
            fontSize = if (compact) 11.5.sp else 13.sp,
            lineHeight = if (compact) 14.sp else 16.sp,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
