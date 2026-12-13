package com.pcremote

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.graphics.SurfaceTexture
import android.os.SystemClock
import android.view.Surface
import android.view.TextureView
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.calculateCentroid
import androidx.compose.foundation.gestures.calculatePan
import androidx.compose.foundation.gestures.calculateZoom
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.displayCutout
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
import androidx.compose.foundation.layout.requiredSize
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
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.FullscreenExit
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SpeakerPhone
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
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
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

private val ScreenBackdrop = Color(0xFF0A0B0D)

private fun Context.findActivity(): Activity? {
    var c: Context? = this
    while (c is ContextWrapper) {
        if (c is Activity) return c
        c = c.baseContext
    }
    return null
}

@Composable
fun App() {
    val st by Core.conn.state.collectAsStateWithLifecycle()
    LaunchedEffect(st) {
        if (st is Conn.Unpaired) {
            Core.showSettings.value = false
            Core.macroEditorOpen.value = false
            Core.editingMacro.value = null
            Core.screenFullscreen.value = false
        }
    }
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
    NavItem("Launcher", Icons.Default.Apps),
    NavItem("Shortcut", Icons.Default.Bolt),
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
    fullscreen: Boolean = false,
    maxHeight: Dp = 280.dp,
    modifier: Modifier = Modifier,
) {
    val frame by Core.conn.screenFrame.collectAsStateWithLifecycle()
    val isH264 by Core.conn.screenIsH264.collectAsStateWithLifecycle()
    val hasVideoFrame by Core.conn.screenHasVideoFrame.collectAsStateWithLifecycle()
    val videoSize by Core.conn.screenVideoSize.collectAsStateWithLifecycle()
    val connected by Core.conn.screenConnected.collectAsStateWithLifecycle()
    val connState by Core.conn.state.collectAsStateWithLifecycle()
    val hf = LocalHapticFeedback.current
    val landscape = isLandscape()
    val hasContent = if (isH264) hasVideoFrame else frame != null

    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var cropFill by remember { mutableStateOf(false) }
    var showHud by remember { mutableStateOf(true) }
    var hudTick by remember { mutableIntStateOf(0) }

    LaunchedEffect(fillPane, fullscreen, landscape) {
        scale = 1f
        offset = Offset.Zero
        if (fullscreen) {
            showHud = true
            hudTick++
        }
    }
    LaunchedEffect(fullscreen, showHud, hudTick) {
        if (fullscreen && showHud) {
            delay(2800L)
            showHud = false
        }
    }

    val aspect = remember(isH264, videoSize, frame?.width, frame?.height) {
        val w = if (isH264) videoSize.first else (frame?.width ?: 0)
        val h = if (isH264) videoSize.second else (frame?.height ?: 0)
        if (w > 0 && h > 0) (w.toFloat() / h.toFloat()).coerceIn(1.33f, 2.6f)
        else 16f / 9f
    }

    val boxMod = when {
        fullscreen -> modifier
            .fillMaxSize()
            .background(Color.Black)
            .clipToBounds()
        fillPane -> modifier
            .fillMaxWidth()
            .background(ScreenBackdrop)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Start))
            .clipToBounds()
        else -> modifier
            .fillMaxWidth()
            .heightIn(max = maxHeight)
            .background(ScreenBackdrop)
            .clipToBounds()
    }

    Box(boxMod, contentAlignment = Alignment.Center) {
        val innerMod = (if (fullscreen || fillPane) {
            Modifier.fillMaxSize()
        } else {
            Modifier.fillMaxWidth().aspectRatio(aspect)
        })
            .clipToBounds()
            .pointerInput(fullscreen) {
                val slop = viewConfiguration.touchSlop
                awaitEachGesture {
                    awaitFirstDown(requireUnconsumed = true)
                    val t0 = SystemClock.uptimeMillis()
                    var maxPtr = 1
                    var moved = false
                    var total = Offset.Zero
                    do {
                        val event = awaitPointerEvent()
                        val pressed = event.changes.filter { it.pressed }
                        val cnt = pressed.size
                        if (cnt > maxPtr) maxPtr = cnt
                        if (cnt >= 2) {
                            moved = true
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
                        } else if (cnt == 1) {
                            val d = pressed[0].positionChange()
                            total += d
                            if (!moved && total.getDistance() > slop) moved = true
                            if (scale > 1.01f) {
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
                        }
                    } while (event.changes.any { it.pressed })
                    if (scale < 1.03f) {
                        scale = 1f
                        offset = Offset.Zero
                    }
                    val dur = SystemClock.uptimeMillis() - t0
                    if (fullscreen && maxPtr == 1 && !moved && dur < 260L) {
                        val next = !showHud
                        showHud = next
                        if (next) hudTick++
                    }
                }
            }

        BoxWithConstraints(innerMod, contentAlignment = Alignment.Center) {
            if (isH264) {
                val boxW = maxWidth
                val boxH = maxHeight
                val containerRatio = if (boxH.value > 0f) boxW.value / boxH.value else aspect
                val (dispW, dispH) = if (fullscreen && cropFill) {
                    if (containerRatio > aspect) boxW to (boxW / aspect)
                    else (boxH * aspect) to boxH
                } else {
                    if (containerRatio > aspect) (boxH * aspect) to boxH
                    else boxW to (boxW / aspect)
                }

                val surfHolder = remember { arrayOfNulls<Surface>(1) }
                DisposableEffect(Unit) {
                    onDispose {
                        surfHolder[0]?.let {
                            Core.conn.detachScreenSurface(it)
                            runCatching { it.release() }
                        }
                        surfHolder[0] = null
                    }
                }

                AndroidView(
                    factory = { ctx ->
                        TextureView(ctx).apply {
                            isOpaque = true
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(st: SurfaceTexture, width: Int, height: Int) {
                                    surfHolder[0]?.let {
                                        Core.conn.detachScreenSurface(it)
                                        runCatching { it.release() }
                                    }
                                    val s = Surface(st)
                                    surfHolder[0] = s
                                    Core.conn.attachScreenSurface(s)
                                }

                                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {}

                                override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                    surfHolder[0]?.let {
                                        Core.conn.detachScreenSurface(it)
                                        runCatching { it.release() }
                                    }
                                    surfHolder[0] = null
                                    return true
                                }

                                override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                            }
                        }
                    },
                    modifier = Modifier
                        .requiredSize(dispW, dispH)
                        .graphicsLayer {
                            scaleX = scale
                            scaleY = scale
                            translationX = offset.x
                            translationY = offset.y
                        },
                )

                if (!hasVideoFrame) {
                    Box(
                        Modifier
                            .fillMaxSize()
                            .background(if (fullscreen) Color.Black else ScreenBackdrop),
                        contentAlignment = Alignment.Center,
                    ) {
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
                                if (connState is Conn.Online) "Memuat layar…" else "Menunggu PC…",
                                color = Muted,
                                fontSize = 12.sp,
                                maxLines = 1,
                            )
                        }
                    }
                }
            } else {
                val f = frame
                if (f != null) {
                    Image(
                        bitmap = f.image,
                        contentDescription = "Layar PC",
                        contentScale = if (fullscreen && cropFill) ContentScale.Crop else ContentScale.Fit,
                        filterQuality = if (scale > 1.02f || (fullscreen && cropFill)) FilterQuality.Medium else FilterQuality.Low,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                                translationX = offset.x
                                translationY = offset.y
                            },
                    )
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
                            if (connState is Conn.Online) "Memuat layar…" else "Menunggu PC…",
                            color = Muted,
                            fontSize = 12.sp,
                            maxLines = 1,
                        )
                    }
                }
            }

            if (fullscreen) {
                // Mode layar penuh: semua elemen kontrol otomatis hilang agar layar PC memenuhi HP sepenuhnya; ketuk layar untuk memunculkan sementara
                AnimatedVisibility(
                    visible = showHud,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .windowInsetsPadding(WindowInsets.displayCutout)
                        .padding(12.dp),
                ) {
                    Row(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (scale > 1.02f) {
                            Row(
                                Modifier
                                    .height(36.dp)
                                    .clip(RoundedCornerShape(11.dp))
                                    .background(Color(0xCC131417))
                                    .border(1.dp, CardBorder, RoundedCornerShape(11.dp))
                                    .clickable {
                                        scale = 1f
                                        offset = Offset.Zero
                                        hudTick++
                                    }
                                    .padding(horizontal = 10.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(Icons.Default.Refresh, "Reset zoom", tint = Ink, modifier = Modifier.size(15.dp))
                                Text("${"%.1f".format(scale)}×", color = Ink, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                            }
                        }
                        Box(
                            Modifier
                                .size(36.dp)
                                .clip(RoundedCornerShape(11.dp))
                                .background(if (cropFill) Ink else Color(0xCC131417))
                                .border(1.dp, if (cropFill) Ink else CardBorder, RoundedCornerShape(11.dp))
                                .clickable {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    cropFill = !cropFill
                                    scale = 1f
                                    offset = Offset.Zero
                                    hudTick++
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Default.AspectRatio,
                                contentDescription = if (cropFill) "Pas layar" else "Penuhi layar",
                                tint = if (cropFill) Bg else Ink,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                        Box(
                            Modifier
                                .size(36.dp)
                                .clip(RoundedCornerShape(11.dp))
                                .background(Color(0xCC131417))
                                .border(1.dp, CardBorder, RoundedCornerShape(11.dp))
                                .clickable {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    Core.screenFullscreen.value = false
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Default.FullscreenExit,
                                contentDescription = "Keluar layar penuh",
                                tint = Ink,
                                modifier = Modifier.size(20.dp),
                            )
                        }
                    }
                }
                if (hasContent && !connected) {
                    Box(
                        Modifier
                            .align(Alignment.TopStart)
                            .windowInsetsPadding(WindowInsets.displayCutout)
                            .padding(12.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xCC131417))
                            .border(1.dp, CardBorder, RoundedCornerShape(10.dp))
                            .padding(horizontal = 9.dp, vertical = 5.dp),
                    ) {
                        Text(
                            if (connState is Conn.Online) "Menyambung…" else "Terputus",
                            color = Muted,
                            fontSize = 11.sp,
                            maxLines = 1,
                        )
                    }
                }
            } else {
                // Mode normal (portrait / landscape 60%): tombol layar penuh ringkas + reset zoom saat diperbesar
                Row(
                    Modifier
                        .align(Alignment.BottomEnd)
                        .padding(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (hasContent && scale > 1.02f) {
                        Row(
                            Modifier
                                .height(30.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xD8131417))
                                .border(1.dp, CardBorder, RoundedCornerShape(10.dp))
                                .clickable {
                                    scale = 1f
                                    offset = Offset.Zero
                                }
                                .padding(horizontal = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(Icons.Default.Refresh, "Reset zoom", tint = Ink, modifier = Modifier.size(13.dp))
                            Text("${"%.1f".format(scale)}×", color = Ink, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        }
                    }
                    Box(
                        Modifier
                            .size(30.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xC0131417))
                            .border(1.dp, CardBorder, RoundedCornerShape(10.dp))
                            .clickable {
                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                Core.padKb.value = false
                                Core.screenFullscreen.value = true
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Default.Fullscreen,
                            contentDescription = "Layar penuh",
                            tint = Ink,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
                if (hasContent && !connected) {
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(8.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xCC131417))
                            .border(1.dp, CardBorder, RoundedCornerShape(10.dp))
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    ) {
                        Text(
                            if (connState is Conn.Online) "Menyambung…" else "Terputus",
                            color = Muted,
                            fontSize = 11.sp,
                            maxLines = 1,
                        )
                    }
                }
            }
        }
    }
}

/** Bottom navigation bar modern & seimbang (mode portrait normal). */
@Composable
private fun BottomNavBar() {
    val hf = LocalHapticFeedback.current
    Column(Modifier.fillMaxWidth().background(Surf)) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(CardBorder))
        Row(
            Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                .padding(horizontal = 10.dp, vertical = 7.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            NAV.forEachIndexed { i, n ->
                val selected = Core.tab.intValue == i
                Column(
                    Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(14.dp))
                        .clickable {
                            if (Core.tab.intValue != i) {
                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                Core.tab.intValue = i
                            }
                        }
                        .padding(vertical = 3.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Box(
                        Modifier
                            .width(48.dp)
                            .height(28.dp)
                            .clip(CircleShape)
                            .background(if (selected) Ink else Color.Transparent),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            n.icon,
                            contentDescription = n.label,
                            tint = if (selected) Bg else Muted,
                            modifier = Modifier.size(20.dp),
                        )
                    }
                    Text(
                        n.label,
                        color = if (selected) Ink else Muted,
                        fontSize = 10.5.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
    }
}

/** Rail samping ramping & konsisten (mode landscape normal tanpa tampil layar). */
@Composable
private fun SideNavRail() {
    val hf = LocalHapticFeedback.current
    Row(Modifier.fillMaxHeight().background(Surf)) {
        Column(
            Modifier
                .fillMaxHeight()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical + WindowInsetsSides.Start))
                .width(68.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 6.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.SpaceEvenly,
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            NAV.forEachIndexed { i, n ->
                val selected = Core.tab.intValue == i
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .clickable {
                            if (Core.tab.intValue != i) {
                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                Core.tab.intValue = i
                            }
                        }
                        .padding(vertical = 4.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Box(
                        Modifier
                            .width(44.dp)
                            .height(28.dp)
                            .clip(CircleShape)
                            .background(if (selected) Ink else Color.Transparent),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            n.icon,
                            contentDescription = n.label,
                            tint = if (selected) Bg else Muted,
                            modifier = Modifier.size(19.dp),
                        )
                    }
                    Text(
                        n.label,
                        color = if (selected) Ink else Muted,
                        fontSize = 10.sp,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                        maxLines = 1,
                        softWrap = false,
                    )
                }
            }
        }
        Box(Modifier.width(1.dp).fillMaxHeight().background(CardBorder))
    }
}

/** Navbar ikon-saja ultra-ramping khusus mode tampil layar (portrait & panel kiri landscape). */
@Composable
private fun CompactBottomNavBar(portrait: Boolean = false) {
    val hf = LocalHapticFeedback.current
    val insetSides = if (portrait) {
        WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom
    } else {
        WindowInsetsSides.Start + WindowInsetsSides.Bottom
    }
    Column(Modifier.fillMaxWidth().background(Surf)) {
        Box(Modifier.fillMaxWidth().height(1.dp).background(CardBorder))
        Row(
            Modifier
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeDrawing.only(insetSides))
                .padding(horizontal = if (portrait) 10.dp else 6.dp, vertical = if (portrait) 6.dp else 3.dp),
            horizontalArrangement = Arrangement.spacedBy(if (portrait) 6.dp else 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            NAV.forEachIndexed { i, n ->
                val selected = Core.tab.intValue == i
                Box(
                    Modifier
                        .weight(1f)
                        .height(if (portrait) 34.dp else 30.dp)
                        .clip(CircleShape)
                        .background(if (selected) Ink else Color.Transparent)
                        .clickable {
                            if (Core.tab.intValue != i) {
                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                Core.tab.intValue = i
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        n.icon,
                        contentDescription = n.label,
                        tint = if (selected) Bg else Muted,
                        modifier = Modifier.size(if (portrait) 20.dp else 18.dp),
                    )
                }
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
    val fullscreen = screenOn && Core.screenFullscreen.value
    val hideNav = Core.tab.intValue == 3 && Core.padKb.value
    val overlayOpen = Core.showSettings.value || Core.macroEditorOpen.value
    val view = LocalView.current
    val context = LocalContext.current
    val keepScreenOn = screenOn || Core.tab.intValue == 3

    LaunchedEffect(screenOn) {
        if (!screenOn && Core.screenFullscreen.value) {
            Core.screenFullscreen.value = false
        }
    }
    BackHandler(enabled = fullscreen) {
        Core.screenFullscreen.value = false
    }
    DisposableEffect(view, keepScreenOn) {
        view.keepScreenOn = keepScreenOn
        onDispose { view.keepScreenOn = false }
    }
    DisposableEffect(view, fullscreen) {
        val window = context.findActivity()?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        if (fullscreen && controller != null) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller?.show(WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            if (fullscreen) {
                controller?.show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    Box(Modifier.fillMaxSize().background(if (fullscreen) Color.Black else Bg)) {
        if (fullscreen) {
            ScreenMonitorView(
                fillPane = true,
                fullscreen = true,
                modifier = Modifier.fillMaxSize(),
            )
            SnackbarHost(
                snack,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.displayCutout)
                    .padding(bottom = 12.dp),
            )
        } else if (landscape && screenOn) {
            val rightInsets = if (hideNav) {
                WindowInsets.ime.union(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.End + WindowInsetsSides.Bottom),
                )
            } else {
                WindowInsets.ime.union(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.End + WindowInsetsSides.Bottom),
                )
            }
            Row(Modifier.fillMaxSize().background(Bg)) {
                // Panel kiri 60%: posisi & ukuran terkunci penuh (bebas IME inset), tidak pernah mengecil saat keyboard muncul
                Column(Modifier.weight(0.60f).fillMaxHeight()) {
                    ScreenMonitorView(
                        fillPane = true,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                    )
                    CompactBottomNavBar(portrait = false)
                }
                Box(Modifier.width(1.dp).fillMaxHeight().background(CardBorder))
                // Panel kanan 40%: topbar ringkas (disembunyikan saat mengetik agar ruang preview lega) + elemen halaman
                Scaffold(
                    modifier = Modifier.weight(0.40f).fillMaxHeight(),
                    containerColor = Bg,
                    contentWindowInsets = WindowInsets(0, 0, 0, 0),
                    topBar = { if (!hideNav) TopBar(compact = true, startSafeInset = false, narrow = true) },
                    snackbarHost = { if (!overlayOpen) SnackbarHost(snack) },
                ) { pad ->
                    Box(Modifier.padding(pad).windowInsetsPadding(rightInsets).fillMaxSize()) {
                        PageContent()
                    }
                }
            }
        } else if (landscape) {
            Row(Modifier.fillMaxSize().background(Bg)) {
                if (!hideNav) {
                    SideNavRail()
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
                    snackbarHost = { if (!overlayOpen) SnackbarHost(snack) },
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
                snackbarHost = { if (!overlayOpen) SnackbarHost(snack) },
                bottomBar = {
                    if (!hideNav) {
                        if (screenOn) CompactBottomNavBar(portrait = true)
                        else BottomNavBar()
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
                    if (screenH >= 800) 208.dp else 156.dp
                } else {
                    if (screenH >= 800) 232.dp else 196.dp
                }
                Column(mod) {
                    if (screenOn) {
                        ScreenMonitorView(
                            fillPane = false,
                            maxHeight = portraitScreenMax,
                        )
                        Box(Modifier.fillMaxWidth().height(1.dp).background(CardBorder))
                    }
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        PageContent()
                    }
                }
            }
        }

        if (!fullscreen && Core.showSettings.value) {
            SettingsPage(onBack = { Core.showSettings.value = false })
        }
        if (!fullscreen && Core.macroEditorOpen.value) {
            MacroEditorHost()
        }
        if (!fullscreen && overlayOpen) {
            SnackbarHost(
                snack,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                    .padding(bottom = 8.dp),
            )
        }
    }
}

@Composable
private fun TopBar(compact: Boolean, startSafeInset: Boolean, narrow: Boolean = false) {
    val st by Core.conn.state.collectAsStateWithLifecycle()
    val screenOn by Core.conn.screenStream.collectAsStateWithLifecycle()
    val phoneSpk by Core.conn.audioStream.collectAsStateWithLifecycle()
    val spkMode by Core.conn.audioStreamMode.collectAsStateWithLifecycle()
    val hf = LocalHapticFeedback.current
    val online = st is Conn.Online
    val pageTitle = NAV[Core.tab.intValue.coerceIn(0, NAV.lastIndex)].label

    val topMod = if (compact) {
        val sides = if (startSafeInset) {
            WindowInsetsSides.Top + WindowInsetsSides.Horizontal
        } else {
            WindowInsetsSides.Top + WindowInsetsSides.End
        }
        Modifier
            .fillMaxWidth()
            .windowInsetsPadding(WindowInsets.safeDrawing.only(sides))
            .height(if (narrow) 40.dp else 44.dp)
            .padding(horizontal = if (narrow) 10.dp else 16.dp)
    } else {
        Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 6.dp)
    }
    val btnSize = if (narrow) 30.dp else if (compact) 32.dp else 36.dp
    val btnRadius = if (narrow) 9.dp else if (compact) 10.dp else 12.dp
    val btnShape = RoundedCornerShape(btnRadius)
    val btnIcon = if (narrow) 16.dp else if (compact) 17.dp else 19.dp
    val btnGap = if (narrow) 5.dp else 7.dp

    val statusColor = when (st) {
        is Conn.Online -> Good
        is Conn.Connecting -> Muted
        else -> Danger
    }

    Row(topMod, verticalAlignment = Alignment.CenterVertically) {
        // Lampu indikator status koneksi PC (ringkas tanpa nama device / teks status)
        Box(
            Modifier
                .padding(end = if (narrow) 7.dp else 9.dp)
                .size(if (narrow) 12.dp else 14.dp)
                .clip(CircleShape)
                .background(statusColor.copy(alpha = 0.18f)),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                Modifier
                    .size(if (narrow) 7.dp else 8.dp)
                    .clip(CircleShape)
                    .background(statusColor),
            )
        }
        Text(
            pageTitle,
            color = Ink,
            fontWeight = FontWeight.SemiBold,
            fontSize = if (narrow) 15.sp else if (compact) 16.5.sp else 21.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(end = 8.dp),
        )
        if (st is Conn.Lost) {
            Box(
                Modifier
                    .padding(end = btnGap)
                    .size(btnSize)
                    .clip(btnShape)
                    .background(Surf)
                    .border(1.dp, CardBorder, btnShape)
                    .clickable {
                        hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        Core.conn.reconnectNow()
                        Core.toasts.tryEmit("Menghubungkan ulang…")
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Default.Refresh, "Hubungkan ulang", tint = Danger, modifier = Modifier.size(btnIcon))
            }
        }
        // Speaker HP (ikon saja)
        Box(
            Modifier
                .padding(end = btnGap)
                .size(btnSize)
                .clip(btnShape)
                .background(if (phoneSpk) Ink else Surf)
                .let { if (!phoneSpk) it.border(1.dp, CardBorder, btnShape) else it }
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
        // Layar Windows real-time (ikon saja)
        Box(
            Modifier
                .padding(end = btnGap)
                .size(btnSize)
                .clip(btnShape)
                .background(if (screenOn) Ink else Surf)
                .let { if (!screenOn) it.border(1.dp, CardBorder, btnShape) else it }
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
        // Pengaturan (ikon saja)
        Box(
            Modifier
                .size(btnSize)
                .clip(btnShape)
                .background(Surf)
                .border(1.dp, CardBorder, btnShape)
                .clickable {
                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    Core.showSettings.value = true
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Default.Settings,
                contentDescription = "Pengaturan",
                tint = Ink,
                modifier = Modifier.size(btnIcon),
            )
        }
    }
}
