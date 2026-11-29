package com.pcremote

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.SpeakerPhone
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

private val ScreenBackdrop = Color(0xFF0E0F11)

@Composable
fun App() {
    val st by Core.conn.state.collectAsStateWithLifecycle()
    Box(Modifier.fillMaxSize().background(Bg)) {
        when (val s = st) {
            is Conn.Boot -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Ink) }
            is Conn.Unpaired -> PairScreen(s.reason)
            else -> MainScreen()
        }
    }
}

private data class NavItem(val label: String, val icon: ImageVector)

private val NAV = listOf(
    NavItem("Musik", Icons.Default.MusicNote),
    NavItem("Aplikasi", Icons.Default.Apps),
    NavItem("Tools", Icons.Default.Build),
    NavItem("Pad", Icons.Default.TouchApp),
    NavItem("PC", Icons.Default.Computer),
)

@Composable
private fun PageContent() {
    when (Core.tab.intValue) {
        0 -> MusicPage()
        1 -> AppsPage()
        2 -> ToolsPage()
        3 -> PadPage()
        else -> PcPage()
    }
}

@Composable
private fun ScreenMonitorView(
    fillPane: Boolean,
    maxHeight: Dp = 280.dp,
    modifier: Modifier = Modifier,
) {
    val frame by Core.conn.screenFrame.collectAsStateWithLifecycle()
    val connected by Core.conn.screenConnected.collectAsStateWithLifecycle()
    val connState by Core.conn.state.collectAsStateWithLifecycle()

    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    LaunchedEffect(fillPane) {
        scale = 1f
        offset = Offset.Zero
    }

    val aspect = remember(frame?.width, frame?.height) {
        val f = frame
        if (f != null && f.width > 0 && f.height > 0) {
            (f.width.toFloat() / f.height.toFloat()).coerceIn(1.33f, 2.6f)
        } else {
            16f / 9f
        }
    }

    val boxMod = if (fillPane) {
        modifier
            .fillMaxWidth()
            .background(ScreenBackdrop)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Start))
            .clipToBounds()
    } else {
        modifier
            .fillMaxWidth()
            .heightIn(max = maxHeight)
            .background(ScreenBackdrop)
            .clipToBounds()
    }

    Box(boxMod, contentAlignment = Alignment.Center) {
        val innerMod = (if (fillPane) {
            Modifier.fillMaxSize()
        } else {
            Modifier.fillMaxWidth().aspectRatio(aspect)
        })
            .clipToBounds()
            .pointerInput(Unit) {
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = true)
                    do {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        val cnt = pressed.size
                        if (cnt >= 2) {
                            val zoomChange = event.calculateZoom()
                            val panChange = event.calculatePan()
                            val centroid = event.calculateCentroid(useCurrent = true)
                            val oldScale = scale
                            val newScale = (oldScale * zoomChange).coerceIn(1f, 4f)
                            val factor = if (oldScale > 0f) newScale / oldScale else 1f
                            val center = Offset(size.width / 2f, size.height / 2f)
                            val raw = if (centroid != Offset.Unspecified) {
                                (offset - (centroid - center)) * factor + (centroid - center) + panChange
                            } else {
                                offset * factor + panChange
                            }
                            val maxX = (size.width * (newScale - 1f)) / 2f
                            val maxY = (size.height * (newScale - 1f)) / 2f
                            scale = newScale
                            offset = if (newScale <= 1.01f) {
                                Offset.Zero
                            } else {
                                Offset(raw.x.coerceIn(-maxX, maxX), raw.y.coerceIn(-maxY, maxY))
                            }
                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                        } else if (cnt == 1 && scale > 1.01f) {
                            val panChange = event.calculatePan()
                            if (panChange != Offset.Zero) {
                                val maxX = (size.width * (scale - 1f)) / 2f
                                val maxY = (size.height * (scale - 1f)) / 2f
                                offset = Offset(
                                    (offset.x + panChange.x).coerceIn(-maxX, maxX),
                                    (offset.y + panChange.y).coerceIn(-maxY, maxY),
                                )
                                event.changes.forEach { if (it.positionChanged()) it.consume() }
                            }
                        }
                    } while (event.changes.any { it.pressed })
                    if (scale < 1.03f) {
                        scale = 1f
                        offset = Offset.Zero
                    }
                }
            }

        Box(innerMod, contentAlignment = Alignment.Center) {
            val f = frame
            if (f != null) {
                Image(
                    bitmap = f.image,
                    contentDescription = "Layar PC",
                    contentScale = ContentScale.Fit,
                    filterQuality = FilterQuality.Medium,
                    modifier = Modifier
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offset.x
                            translationY = offset.y
                        },
                )
                if (scale > 1.02f) {
                    Row(
                        Modifier
                            .align(Alignment.BottomEnd)
                            .padding(8.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xCC1B1C1F))
                            .clickable {
                                scale = 1f
                                offset = Offset.Zero
                            }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Icon(Icons.Default.Refresh, "Reset zoom", tint = Ink, modifier = Modifier.size(13.dp))
                        Text("${"%.1f".format(scale)}×", color = Ink, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    }
                }
                if (!connected) {
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(8.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xB31B1C1F))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(
                            if (connState is Conn.Online) "Menyambung ulang…" else "PC terputus",
                            color = Muted,
                            fontSize = 11.sp,
                            maxLines = 1,
                        )
                    }
                }
            } else {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    CircularProgressIndicator(
                        color = Ink,
                        strokeWidth = 2.dp,
                        modifier = Modifier.size(22.dp),
                    )
                    Text(
                        if (connState is Conn.Online) "Memuat layar PC…" else "Menunggu koneksi PC…",
                        color = Muted,
                        fontSize = 12.sp,
                        maxLines = 1,
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactBottomNavBar() {
    Row(
        Modifier
            .fillMaxWidth()
            .background(Surf)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Start + WindowInsetsSides.Bottom))
            .padding(horizontal = 4.dp, vertical = 3.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NAV.forEachIndexed { i, n ->
            val selected = Core.tab.intValue == i
            Row(
                Modifier
                    .weight(1f)
                    .height(30.dp)
                    .clip(RoundedCornerShape(15.dp))
                    .background(if (selected) Ink else Color.Transparent)
                    .clickable { Core.tab.intValue = i }
                    .padding(horizontal = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    n.icon,
                    contentDescription = n.label,
                    tint = if (selected) Bg else Muted,
                    modifier = Modifier.size(15.dp),
                )
                Text(
                    n.label,
                    color = if (selected) Bg else Muted,
                    fontSize = 10.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                    maxLines = 1,
                    softWrap = false,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun MainScreen() {
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(Unit) {
        merge(Core.conn.errors, Core.toasts).collect { msg ->
            launch {
                snack.currentSnackbarData?.dismiss()
                snack.showSnackbar(msg)
            }
        }
    }

    val landscape = isLandscape()
    val screenOn = isScreenActive()
    val hideNav = Core.tab.intValue == 3 && Core.padKb.value
    val view = LocalView.current
    val keepScreenOn = screenOn || Core.tab.intValue == 3
    DisposableEffect(view, keepScreenOn) {
        view.keepScreenOn = keepScreenOn
        onDispose { view.keepScreenOn = false }
    }

    if (landscape && screenOn) {
        val rightInsets = WindowInsets.ime.union(
            WindowInsets.safeDrawing.only(WindowInsetsSides.End + WindowInsetsSides.Bottom),
        )
        Row(Modifier.fillMaxSize().background(Bg)) {
            // Panel kiri 60%: layar PC mengisi dari atas sampai navbar ramping di bawah (tetap walau keyboard muncul)
            Column(Modifier.weight(0.60f).fillMaxHeight()) {
                ScreenMonitorView(
                    fillPane = true,
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                )
                Box(Modifier.fillMaxWidth().height(1.dp).background(Line.copy(alpha = 0.35f)))
                CompactBottomNavBar()
            }
            Box(Modifier.width(1.dp).fillMaxHeight().background(Line.copy(alpha = 0.35f)))
            // Panel kanan 40%: nama PC + status + tombol atas di bagian atas, lalu elemen & tombol halaman
            Scaffold(
                modifier = Modifier.weight(0.40f).fillMaxHeight(),
                containerColor = Bg,
                contentWindowInsets = WindowInsets(0, 0, 0, 0),
                topBar = { TopBar(compact = true, startSafeInset = false, narrow = true) },
                snackbarHost = { SnackbarHost(snack) },
            ) { pad ->
                Box(Modifier.padding(pad).windowInsetsPadding(rightInsets).fillMaxSize()) {
                    PageContent()
                }
            }
        }
    } else if (landscape) {
        Row(Modifier.fillMaxSize().background(Bg)) {
            if (!hideNav) {
                NavigationRail(
                    containerColor = Surf,
                    windowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical + WindowInsetsSides.Start),
                    modifier = Modifier.fillMaxHeight(),
                ) {
                    Column(
                        Modifier.fillMaxHeight().verticalScroll(rememberScrollState()).padding(vertical = 4.dp),
                        verticalArrangement = Arrangement.SpaceEvenly,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        NAV.forEachIndexed { i, n ->
                            NavigationRailItem(
                                selected = Core.tab.intValue == i,
                                onClick = { Core.tab.intValue = i },
                                icon = { Icon(n.icon, n.label, modifier = Modifier.size(21.dp)) },
                                label = { Text(n.label, fontSize = 10.sp, maxLines = 1) },
                                colors = NavigationRailItemDefaults.colors(
                                    selectedIconColor = Bg, selectedTextColor = Ink, indicatorColor = Ink,
                                    unselectedIconColor = Muted, unselectedTextColor = Muted,
                                ),
                            )
                        }
                    }
                }
            }
            val rightInsets = if (hideNav) {
                WindowInsets.ime.union(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
            } else {
                WindowInsets.ime.union(WindowInsets.safeDrawing.only(WindowInsetsSides.End + WindowInsetsSides.Bottom))
            }
            Scaffold(
                modifier = Modifier.weight(1f).fillMaxHeight(),
                containerColor = Bg,
                contentWindowInsets = WindowInsets(0, 0, 0, 0),
                topBar = { TopBar(compact = true, startSafeInset = hideNav) },
                snackbarHost = { SnackbarHost(snack) },
            ) { pad ->
                Box(Modifier.padding(pad).windowInsetsPadding(rightInsets).fillMaxSize()) {
                    PageContent()
                }
            }
        }
    } else {
        Scaffold(
            containerColor = Bg,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            topBar = { TopBar(compact = false, startSafeInset = false) },
            snackbarHost = { SnackbarHost(snack) },
            bottomBar = {
                if (!hideNav) {
                    NavigationBar(containerColor = Surf) {
                        NAV.forEachIndexed { i, n ->
                            NavigationBarItem(
                                selected = Core.tab.intValue == i,
                                onClick = { Core.tab.intValue = i },
                                icon = { Icon(n.icon, n.label) },
                                label = { Text(n.label, fontSize = 11.sp) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = Bg, selectedTextColor = Ink, indicatorColor = Ink,
                                    unselectedIconColor = Muted, unselectedTextColor = Muted,
                                ),
                            )
                        }
                    }
                }
            },
        ) { pad ->
            val mod = if (hideNav) {
                Modifier.padding(pad).windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)).fillMaxSize()
            } else {
                Modifier.padding(pad).consumeWindowInsets(pad).imePadding().fillMaxSize()
            }
            val screenH = LocalConfiguration.current.screenHeightDp
            val portraitScreenMax = if (hideNav) {
                if (screenH >= 800) 215.dp else 160.dp
            } else {
                280.dp
            }
            Column(mod) {
                if (screenOn) {
                    ScreenMonitorView(
                        fillPane = false,
                        maxHeight = portraitScreenMax,
                    )
                    Box(Modifier.fillMaxWidth().height(1.dp).background(Line.copy(alpha = 0.35f)))
                }
                Box(Modifier.weight(1f).fillMaxWidth()) {
                    PageContent()
                }
            }
        }
    }

    if (Core.padSettings.value) {
        PadSettingsDialog(onDismiss = { Core.padSettings.value = false })
    }
}

@Composable
private fun TopBar(compact: Boolean, startSafeInset: Boolean, narrow: Boolean = false) {
    val st by Core.conn.state.collectAsStateWithLifecycle()
    val name by Core.conn.serverName.collectAsStateWithLifecycle()
    val screenOn by Core.conn.screenStream.collectAsStateWithLifecycle()
    val phoneSpk by Core.conn.audioStream.collectAsStateWithLifecycle()
    val spkMode by Core.conn.audioStreamMode.collectAsStateWithLifecycle()
    val hf = LocalHapticFeedback.current
    var menu by remember { mutableStateOf(false) }
    var editIp by remember { mutableStateOf(false) }
    var ipText by remember { mutableStateOf("") }
    LaunchedEffect(editIp) {
        if (editIp) ipText = Core.store.lastHost() ?: ""
    }
    val online = st is Conn.Online
    val (label, color) = when (st) {
        is Conn.Online -> "Terhubung" to Good
        is Conn.Connecting -> "Menghubungkan…" to Muted
        else -> (if (narrow) "Terputus" else "Terputus — mencoba lagi…") to Danger
    }
    val topMod = if (compact) {
        val sides = if (startSafeInset) {
            WindowInsetsSides.Top + WindowInsetsSides.Horizontal
        } else {
            WindowInsetsSides.Top + WindowInsetsSides.End
        }
        Modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(sides))
            .height(if (narrow) 40.dp else 42.dp)
            .padding(start = if (narrow) 10.dp else 16.dp, end = if (narrow) 2.dp else 4.dp)
    } else {
        Modifier.fillMaxWidth().statusBarsPadding().padding(start = 20.dp, end = 4.dp, top = 6.dp, bottom = 4.dp)
    }
    val btnSize = if (narrow) 30.dp else if (compact) 32.dp else 36.dp
    val btnRadius = if (narrow) 9.dp else if (compact) 10.dp else 12.dp
    val btnIcon = if (narrow) 16.dp else if (compact) 18.dp else 19.dp
    Row(topMod, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(if (compact) 8.dp else 10.dp).clip(CircleShape).background(color))
        if (narrow) {
            Column(Modifier.weight(1f).padding(start = 8.dp, end = 4.dp)) {
                Text(
                    name.ifBlank { "PC" },
                    color = Ink,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 13.sp,
                    lineHeight = 15.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    label,
                    color = if (st is Conn.Lost) Danger else Muted,
                    fontSize = 10.5.sp,
                    lineHeight = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        } else if (compact) {
            Row(
                Modifier.weight(1f).padding(start = 10.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    name.ifBlank { "PC" },
                    color = Ink,
                    fontWeight = FontWeight.SemiBold,
                    fontSize = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                Text("·", color = Muted, fontSize = 13.sp)
                Text(label, color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        } else {
            Column(Modifier.weight(1f).padding(start = 12.dp, end = 8.dp)) {
                Text(name.ifBlank { "PC" }, color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(label, color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        if (st is Conn.Lost) {
            if (narrow) {
                Box(
                    Modifier
                        .padding(end = 4.dp)
                        .size(btnSize)
                        .clip(RoundedCornerShape(btnRadius))
                        .background(Surf2)
                        .clickable {
                            Core.conn.reconnectNow()
                            Core.toasts.tryEmit("Menghubungkan ulang…")
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Default.Refresh, "Hubungkan ulang", tint = Ink, modifier = Modifier.size(btnIcon))
                }
            } else {
                Row(
                    Modifier
                        .padding(end = 6.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(Surf2)
                        .clickable {
                            Core.conn.reconnectNow()
                            Core.toasts.tryEmit("Menghubungkan ulang…")
                        }
                        .padding(horizontal = 10.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Icon(Icons.Default.Refresh, null, tint = Ink, modifier = Modifier.size(14.dp))
                    Text("Sambungkan", color = Ink, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1)
                }
            }
        }
        // Tombol ikon-saja Speaker HP (audio PC -> HP berlatensi rendah)
        Box(
            Modifier
                .padding(end = if (narrow) 4.dp else 6.dp)
                .size(btnSize)
                .clip(RoundedCornerShape(btnRadius))
                .background(if (phoneSpk) Ink else if (online) Surf2 else Surf)
                .clickable {
                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    if (!phoneSpk && !online) {
                        Core.toasts.tryEmit("Belum terhubung ke PC")
                    } else {
                        val turningOn = !phoneSpk
                        Core.conn.togglePhoneSpeaker()
                        Core.toasts.tryEmit(if (turningOn) "Speaker HP aktif" else "Speaker HP dimatikan")
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Default.SpeakerPhone,
                contentDescription = if (phoneSpk) "Matikan Speaker HP" else "Aktifkan Speaker HP",
                tint = if (phoneSpk) Bg else if (online) Ink else Muted,
                modifier = Modifier.size(btnIcon),
            )
            if (phoneSpk) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(3.dp)
                        .size(if (narrow) 5.dp else 6.dp)
                        .clip(CircleShape)
                        .background(if (spkMode.isNotEmpty()) Good else Muted),
                )
            }
        }
        // Tombol ikon-saja untuk menampilkan / menyembunyikan layar Windows secara real-time
        Box(
            Modifier
                .padding(end = if (narrow) 1.dp else 2.dp)
                .size(btnSize)
                .clip(RoundedCornerShape(btnRadius))
                .background(if (screenOn) Ink else if (online) Surf2 else Surf)
                .clickable {
                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    if (!screenOn && !online) {
                        Core.toasts.tryEmit("Belum terhubung ke PC")
                    } else {
                        Core.conn.toggleScreenStream()
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Default.DesktopWindows,
                contentDescription = if (screenOn) "Tutup layar PC" else "Tampilkan layar PC",
                tint = if (screenOn) Bg else if (online) Ink else Muted,
                modifier = Modifier.size(btnIcon),
            )
        }
        Box {
            IconButton(onClick = { menu = true }, modifier = Modifier.size(if (narrow) 30.dp else if (compact) 34.dp else 40.dp)) {
                Icon(Icons.Default.MoreVert, "Menu", tint = Ink, modifier = Modifier.size(if (narrow) 18.dp else if (compact) 20.dp else 22.dp))
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(
                    text = { Text("Pengaturan trackpad") },
                    onClick = { menu = false; Core.padSettings.value = true },
                )
                DropdownMenuItem(
                    text = { Text("Hubungkan ulang") },
                    onClick = {
                        menu = false
                        Core.conn.reconnectNow()
                        Core.toasts.tryEmit("Menghubungkan ulang…")
                    },
                )
                if (st !is Conn.Online) {
                    DropdownMenuItem(
                        text = { Text("Ganti IP PC") },
                        onClick = { menu = false; editIp = true },
                    )
                }
                DropdownMenuItem(text = { Text("Lupakan PC ini", color = Danger) }, onClick = { menu = false; Core.conn.forget() })
                DropdownMenuItem(
                    text = { Text("PC Remote v13.1", color = Muted, fontSize = 12.sp) },
                    onClick = {},
                    enabled = false,
                )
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
                        Core.toasts.tryEmit("Menyambungkan ke $ipText…")
                        editIp = false
                    },
                ) { Text("Sambungkan") }
            },
            dismissButton = { TextButton(onClick = { editIp = false }) { Text("Batal") } },
        )
    }
}
