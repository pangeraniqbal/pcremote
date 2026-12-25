package com.pcremote

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ActivityInfo
import android.graphics.SurfaceTexture
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Base64
import android.view.Surface
import android.view.TextureView
import android.view.ViewGroup
import android.view.WindowManager
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Crop
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.SpeakerPhone
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

private val ScreenBackdrop = Color(0xFF0A0A0C)

internal fun Context.findActivity(): Activity? {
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
    val overlayHost = remember { OverlayHostState() }
    LaunchedEffect(st) {
        if (st is Conn.Unpaired) {
            Core.showSettings.value = false
            Core.macroEditorOpen.value = false
            Core.editingMacro.value = null
            Core.padKb.value = false
            Core.padGyro.value = false
            Core.screenFullscreen.value = false
            Core.screenCropEditing.value = false
            Core.screenCropReturnToSplit.value = false
            Core.screenCropPrevTarget.value = null
            Core.gamepadMode.value = false
            Core.extDisplayMode.value = false
            Core.snapScannerMode.value = false
            Core.phoneMicMode.value = false
            Core.webcamMode.value = false
        }
    }
    CompositionLocalProvider(LocalOverlayHost provides overlayHost) {
        Box(Modifier.fillMaxSize().background(Bg)) {
            when (val s = st) {
                is Conn.Boot -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = Accent)
                }
                is Conn.Unpaired -> PairScreen(s.reason)
                else -> MainScreen()
            }
            AppOverlayHost(overlayHost)
        }
    }
}

private data class NavItem(val label: String, val icon: ImageVector)

private val NAV = listOf(
    NavItem("Music", Icons.Default.MusicNote),
    NavItem("Launcher", Icons.Default.Apps),
    NavItem("Shortcut", Icons.Default.Bolt),
    NavItem("Pad", Icons.Default.TouchApp),
    NavItem("PC", Icons.Default.Computer),
)

@Composable
private fun PageContent() {
    Crossfade(
        targetState = Core.tab.intValue,
        animationSpec = tween(170, easing = FastOutSlowInEasing),
        label = "mainTabCrossfade",
    ) { tab ->
        when (tab) {
            0 -> MusicPage()
            1 -> AppsPage()
            2 -> ToolsPage()
            3 -> PadPage()
            else -> PcPage()
        }
    }
}

private fun enterCropEditor(fromFullscreen: Boolean) {
    val prev = Core.conn.screenTarget.value
    Core.screenCropPrevTarget.value = prev
    Core.screenCropReturnToSplit.value = !fromFullscreen
    if (prev.isActive) {
        // Kembalikan ke layar penuh sejenak agar user bebas memilih area mana pun di monitor
        Core.conn.setScreenTargetFull()
    }
    Core.padKb.value = false
    Core.padGyro.value = false
    Core.screenCropEditing.value = true
    Core.screenFullscreen.value = true
}

private fun cancelCropEditor() {
    val prev = Core.screenCropPrevTarget.value
    val returnSplit = Core.screenCropReturnToSplit.value
    Core.screenCropEditing.value = false
    Core.screenCropReturnToSplit.value = false
    Core.screenCropPrevTarget.value = null
    if (prev != null) {
        when {
            prev.isWindow -> Core.conn.setScreenTargetWindow(prev.hwnd)
            prev.isCrop -> Core.conn.setScreenTargetCrop(prev.x, prev.y, prev.w, prev.h)
        }
    }
    if (returnSplit) Core.screenFullscreen.value = false
}

private fun applyCropEditor(x: Float, y: Float, w: Float, h: Float) {
    val returnSplit = Core.screenCropReturnToSplit.value
    Core.screenCropEditing.value = false
    Core.screenCropReturnToSplit.value = false
    Core.screenCropPrevTarget.value = null
    Core.conn.setScreenTargetCrop(x, y, w, h)
    Core.toasts.tryEmit("Live Area Crop applied")
    if (returnSplit) Core.screenFullscreen.value = false
}

private fun resetFullFromCropEditor() {
    val returnSplit = Core.screenCropReturnToSplit.value
    Core.screenCropEditing.value = false
    Core.screenCropReturnToSplit.value = false
    Core.screenCropPrevTarget.value = null
    Core.conn.setScreenTargetFull()
    Core.toasts.tryEmit("Switched to Full Screen")
    if (returnSplit) Core.screenFullscreen.value = false
}

@Composable
private fun ScreenMonitorView(
    fillPane: Boolean,
    fullscreen: Boolean = false,
    showFullscreenBtn: Boolean = true,
    rounded: Dp = 14.dp,
    previewMaxHeight: Dp = 232.dp,
    fsPortrait: Boolean = false,
    onToggleOrientation: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    val frame by Core.conn.screenFrame.collectAsStateWithLifecycle()
    val isH264 by Core.conn.screenIsH264.collectAsStateWithLifecycle()
    val hasVideoFrame by Core.conn.screenHasVideoFrame.collectAsStateWithLifecycle()
    val videoSize by Core.conn.screenVideoSize.collectAsStateWithLifecycle()
    val connected by Core.conn.screenConnected.collectAsStateWithLifecycle()
    val screenTarget by Core.conn.screenTarget.collectAsStateWithLifecycle()
    val connState by Core.conn.state.collectAsStateWithLifecycle()
    val sens by Core.store.padSens.collectAsStateWithLifecycle(initialValue = 1.4f)
    val natural by Core.store.padNatural.collectAsStateWithLifecycle(initialValue = true)
    val localDensity = LocalDensity.current
    val pad = remember { PadSender(Core.conn) }
    pad.sens = sens
    pad.natural = natural
    pad.density = localDensity.density
    val hf = LocalHapticFeedback.current
    val landscape = isLandscape()
    val hasContent = if (isH264) hasVideoFrame else frame != null
    val cropEditing = fullscreen && Core.screenCropEditing.value

    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var directTouch by remember { mutableStateOf(false) }
    var showKb by remember { mutableStateOf(false) }
    var showHud by remember { mutableStateOf(true) }
    var hudTick by remember { mutableIntStateOf(0) }
    var showPeekSheet by remember { mutableStateOf(false) }

    BackHandler(enabled = cropEditing) {
        cancelCropEditor()
    }
    BackHandler(enabled = fullscreen && showKb && !cropEditing) {
        showKb = false
    }

    LaunchedEffect(fillPane, fullscreen, landscape) {
        scale = 1f
        offset = Offset.Zero
        if (!fullscreen) {
            showKb = false
        } else {
            showHud = true
            hudTick++
        }
    }
    LaunchedEffect(cropEditing) {
        if (cropEditing) {
            scale = 1f
            offset = Offset.Zero
            showKb = false
            showPeekSheet = false
        }
    }
    LaunchedEffect(screenTarget.kind, screenTarget.hwnd, screenTarget.x, screenTarget.y, screenTarget.w, screenTarget.h) {
        scale = 1f
        offset = Offset.Zero
    }
    LaunchedEffect(fullscreen, showHud, showKb, showPeekSheet, cropEditing, hudTick) {
        if (fullscreen && showHud && !showKb && !showPeekSheet && !cropEditing) {
            delay(4200L)
            showHud = false
        }
    }

    val vidW = if (isH264) videoSize.first else (frame?.width ?: 0)
    val vidH = if (isH264) videoSize.second else (frame?.height ?: 0)
    val aspect = remember(vidW, vidH) {
        if (vidW > 0 && vidH > 0) (vidW.toFloat() / vidH.toFloat()).coerceIn(0.35f, 4.5f)
        else 16f / 9f
    }

    val shape = RoundedCornerShape(if (fullscreen) 0.dp else rounded)
    val boxMod = when {
        fullscreen -> modifier
            .fillMaxSize()
            .background(Color.Black)
            .clipToBounds()
        fillPane -> modifier
            .fillMaxWidth()
            .clip(shape)
            .background(ScreenBackdrop)
            .clipToBounds()
        else -> modifier
            .fillMaxWidth()
            .heightIn(min = 96.dp, max = previewMaxHeight)
            .clip(shape)
            .background(ScreenBackdrop)
            .clipToBounds()
    }

    Box(boxMod, contentAlignment = Alignment.Center) {
        val innerMod = (when {
            fullscreen || fillPane -> Modifier.fillMaxSize()
            aspect < 1.35f -> Modifier.fillMaxWidth().height(previewMaxHeight)
            else -> Modifier.fillMaxWidth().aspectRatio(aspect)
        }).clipToBounds()

        BoxWithConstraints(innerMod, contentAlignment = Alignment.Center) {
            val boxWpx = constraints.maxWidth.toFloat().coerceAtLeast(1f)
            val boxHpx = constraints.maxHeight.toFloat().coerceAtLeast(1f)
            val containerRatio = boxWpx / boxHpx
            // Penuh proporsional: mentok atas-bawah penuh (Landscape) & lebar mengikuti rasio asli tanpa gepeng/terpotong
            val (dispWpx, dispHpx) = if (containerRatio > aspect) {
                (boxHpx * aspect) to boxHpx
            } else {
                boxWpx to (boxWpx / aspect)
            }
            val baseScaleX = dispWpx / boxWpx
            val baseScaleY = dispHpx / boxHpx

            if (isH264) {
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
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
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

                                override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, width: Int, height: Int) {
                                    invalidate()
                                }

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
                        .fillMaxSize()
                        .graphicsLayer {
                            scaleX = baseScaleX * scale
                            scaleY = baseScaleY * scale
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
                                color = Accent,
                                strokeWidth = 2.dp,
                                modifier = Modifier.size(22.dp),
                            )
                            Text(
                                if (connState is Conn.Online) "Loading screen…" else "Waiting for PC…",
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
                        contentDescription = "PC Screen",
                        contentScale = ContentScale.FillBounds,
                        filterQuality = if (scale > 1.02f) FilterQuality.Medium else FilterQuality.Low,
                        modifier = Modifier
                            .fillMaxSize()
                            .graphicsLayer {
                                scaleX = baseScaleX * scale
                                scaleY = baseScaleY * scale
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
                            color = Accent,
                            strokeWidth = 2.dp,
                            modifier = Modifier.size(22.dp),
                        )
                        Text(
                            if (connState is Conn.Online) "Loading screen…" else "Waiting for PC…",
                            color = Muted,
                            fontSize = 12.sp,
                            maxLines = 1,
                        )
                    }
                }
            }

            // Lapisan gestur sentuh di atas video (dinonaktifkan saat mode pilih Live Area Crop):
            // - Mode split: cubit 2 jari untuk zoom + geser untuk pan.
            // - Mode layar penuh: Trackpad penuh atau Sentuh Langsung, scroll 2 jari mulus di kedua mode,
            //   cubit 2 jari untuk zoom (1x-4x), 2 jari ketuk = klik kanan, 3 jari ketuk = toggle HUD.
            if (!cropEditing) Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(fullscreen, directTouch, boxWpx, boxHpx, dispWpx, dispHpx) {
                        val slop = viewConfiguration.touchSlop
                        val moveSlop = slop * 0.55f
                        var lastTapUp = 0L

                        fun clampOffset(raw: Offset, s: Float): Offset {
                            val maxX = ((dispWpx * s - boxWpx) / 2f).coerceAtLeast(0f)
                            val maxY = ((dispHpx * s - boxHpx) / 2f).coerceAtLeast(0f)
                            if (maxX <= 0.5f && maxY <= 0.5f) return Offset.Zero
                            return Offset(raw.x.coerceIn(-maxX, maxX), raw.y.coerceIn(-maxY, maxY))
                        }

                        fun toVideoNorm(pos: Offset): Pair<Float, Float>? {
                            val vx = (pos.x - boxWpx / 2f - offset.x) / scale + dispWpx / 2f
                            val vy = (pos.y - boxHpx / 2f - offset.y) / scale + dispHpx / 2f
                            if (vx < 0f || vx > dispWpx || vy < 0f || vy > dispHpx) return null
                            return (vx / dispWpx).coerceIn(0f, 1f) to (vy / dispHpx).coerceIn(0f, 1f)
                        }

                        fun emitAxisCleanScroll(dx: Float, dy: Float, forceFlush: Boolean = false) {
                            val adx = abs(dx)
                            val ady = abs(dy)
                            val sx = if (ady > adx * 2.5f) 0f else dx
                            val sy = if (adx > ady * 2.5f) 0f else dy
                            if (sx != 0f || sy != 0f) {
                                pad.scroll(sx, sy)
                                pad.flush(force = forceFlush)
                            }
                        }

                        awaitEachGesture {
                            val first = awaitFirstDown(requireUnconsumed = true)
                            val t0 = SystemClock.uptimeMillis()
                            val downPos = first.position
                            val downNorm = if (fullscreen && directTouch) toVideoNorm(downPos) else null
                            val dragCandidate = fullscreen && !directTouch && (t0 - lastTapUp) in 1L..299L

                            var maxPtr = 1
                            var moved = false
                            var scrolled = false
                            var zooming = false
                            var padDragging = false
                            var absDragging = false
                            var longFired = false
                            var total = Offset.Zero
                            var twoFingerInit = false
                            var ptr0Id: PointerId? = null
                            var ptr1Id: PointerId? = null
                            var initSpan = 0f
                            var prevSpan = 0f
                            var prevCentroid = Offset.Zero
                            var sTotal = Offset.Zero
                            var lastAbsSendAt = 0L
                            var lastAbsNorm = downNorm
                            if (fullscreen && !directTouch) pad.resetStroke()

                            try {
                                while (true) {
                                    val waitLong = fullscreen && directTouch && !moved && !longFired && maxPtr == 1 && downNorm != null
                                    val event = if (waitLong) {
                                        val rem = (450L - (SystemClock.uptimeMillis() - t0)).coerceAtLeast(1L)
                                        val ev = withTimeoutOrNull(rem) { awaitPointerEvent() }
                                        if (ev == null) {
                                            longFired = true
                                            hf.performHapticFeedback(HapticFeedbackType.LongPress)
                                            Core.conn.mouseAbs(downNorm!!.first, downNorm.second, "rclick")
                                            continue
                                        }
                                        ev
                                    } else {
                                        awaitPointerEvent()
                                    }

                                    val pressed = event.changes.filter { it.pressed }
                                    val cnt = pressed.size
                                    if (cnt == 0) break
                                    if (cnt > maxPtr) maxPtr = cnt

                                    if (cnt >= 2) {
                                        val c0 = if (twoFingerInit && ptr0Id != null) pressed.firstOrNull { it.id == ptr0Id } else null
                                        val c1 = if (twoFingerInit && ptr1Id != null) pressed.firstOrNull { it.id == ptr1Id } else null
                                        if (c0 == null || c1 == null) {
                                            val f0 = pressed[0]
                                            val f1 = pressed[1]
                                            ptr0Id = f0.id
                                            ptr1Id = f1.id
                                            val sp = (f1.position - f0.position).getDistance()
                                            val ct = Offset((f0.position.x + f1.position.x) * 0.5f, (f0.position.y + f1.position.y) * 0.5f)
                                            twoFingerInit = true
                                            initSpan = sp
                                            prevSpan = sp
                                            prevCentroid = ct
                                            sTotal = Offset.Zero
                                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                                            continue
                                        }
                                        val p0 = c0.position
                                        val p1 = c1.position
                                        val curSpan = (p1 - p0).getDistance()
                                        val curCentroid = Offset((p0.x + p1.x) * 0.5f, (p0.y + p1.y) * 0.5f)

                                        val panChange = curCentroid - prevCentroid
                                        val zoomFactor = if (prevSpan > 12f && curSpan > 12f) curSpan / prevSpan else 1f
                                        prevSpan = curSpan
                                        prevCentroid = curCentroid
                                        sTotal += panChange

                                        val spanDelta = abs(curSpan - initSpan)
                                        val panDist = sTotal.getDistance()

                                        if (!fullscreen) {
                                            // Preview split: 2 jari selalu untuk pinch-zoom & pan
                                            if (spanDelta > slop * 0.5f || panDist > slop * 0.5f) {
                                                zooming = true
                                                moved = true
                                            }
                                        } else if (!scrolled && !zooming) {
                                            if (!directTouch && scale > 1.05f) {
                                                // Mode Trackpad saat sedang di-zoom: 2 jari menggeser / mengatur zoom viewport
                                                if (panDist > slop * 0.6f || spanDelta > slop * 0.6f) {
                                                    zooming = true
                                                    moved = true
                                                }
                                            } else {
                                                // Bedakan secara akurat antara cubit zoom (jari melebar/menyempit) vs scroll 2 jari sejajar!
                                                val isPinch = spanDelta > slop * 1.15f && spanDelta > panDist * 0.75f
                                                if (isPinch) {
                                                    zooming = true
                                                    moved = true
                                                } else if (panDist > slop) {
                                                    scrolled = true
                                                    moved = true
                                                    if (directTouch) {
                                                        toVideoNorm(curCentroid)?.let { (nx, ny) ->
                                                            Core.conn.mouseAbs(nx, ny, "move")
                                                        }
                                                    }
                                                    emitAxisCleanScroll(sTotal.x * 0.5f, sTotal.y * 0.5f, forceFlush = true)
                                                }
                                            }
                                        }

                                        if (zooming) {
                                            val oldScale = scale
                                            val newScale = (oldScale * zoomFactor).coerceIn(1f, 4f)
                                            val factor = if (oldScale > 0f) newScale / oldScale else 1f
                                            val center = Offset(boxWpx / 2f, boxHpx / 2f)
                                            val raw = (offset - (curCentroid - center)) * factor + (curCentroid - center) + panChange
                                            scale = newScale
                                            offset = clampOffset(raw, newScale)
                                        } else if (scrolled && panChange != Offset.Zero) {
                                            emitAxisCleanScroll(panChange.x, panChange.y, forceFlush = false)
                                        }
                                        event.changes.forEach { if (it.positionChanged()) it.consume() }
                                    } else {
                                        twoFingerInit = false
                                        ptr0Id = null
                                        ptr1Id = null
                                        if (cnt == 1 && maxPtr == 1) {
                                            val p = pressed[0]
                                            val d = p.positionChange()
                                            total += d
                                            if (!fullscreen) {
                                                if (!moved && total.getDistance() > slop) moved = true
                                                if (scale > 1.01f && d != Offset.Zero) {
                                                    offset = clampOffset(offset + d, scale)
                                                    p.consume()
                                                }
                                            } else if (!directTouch) {
                                                if (!moved && total.getDistance() > moveSlop) {
                                                    moved = true
                                                    if (dragCandidate) {
                                                        padDragging = true
                                                        pad.down("left")
                                                    }
                                                    pad.move(total.x * 0.5f, total.y * 0.5f)
                                                    pad.flush(force = true)
                                                } else if (moved && (d.x != 0f || d.y != 0f)) {
                                                    pad.move(d.x, d.y)
                                                    pad.flush(force = false)
                                                }
                                                if (p.positionChanged()) p.consume()
                                            } else if (!longFired) {
                                                val canPanViewport = (dispWpx * scale > boxWpx + 2f) || (dispHpx * scale > boxHpx + 2f)
                                                if (!moved && total.getDistance() > slop) {
                                                    moved = true
                                                    if (!canPanViewport && downNorm != null) {
                                                        absDragging = true
                                                        Core.conn.mouseAbs(downNorm.first, downNorm.second, "down")
                                                    }
                                                }
                                                if (moved) {
                                                    if (canPanViewport && !absDragging && d != Offset.Zero) {
                                                        offset = clampOffset(offset + d, scale)
                                                    } else if (absDragging) {
                                                        val norm = toVideoNorm(p.position)
                                                        if (norm != null) {
                                                            lastAbsNorm = norm
                                                            val now = SystemClock.uptimeMillis()
                                                            if (now - lastAbsSendAt >= 16L) {
                                                                lastAbsSendAt = now
                                                                Core.conn.mouseAbs(norm.first, norm.second, "move")
                                                            }
                                                        }
                                                    }
                                                }
                                                if (p.positionChanged()) p.consume()
                                            }
                                        }
                                    }
                                }
                            } finally {
                                if (scrolled || (fullscreen && !directTouch)) {
                                    pad.flush(force = true)
                                    pad.resetStroke()
                                }
                                if (padDragging) pad.up("left")
                                if (absDragging) {
                                    val end = lastAbsNorm ?: downNorm
                                    if (end != null) Core.conn.mouseAbs(end.first, end.second, "up")
                                    else pad.up("left")
                                }
                            }

                            if (scale < 1.03f) {
                                scale = 1f
                                offset = clampOffset(offset, 1f)
                            }

                            if (fullscreen) {
                                val dur = SystemClock.uptimeMillis() - t0
                                when {
                                    maxPtr >= 3 && !moved && dur < 340L -> {
                                        val next = !showHud
                                        showHud = next
                                        if (next) hudTick++
                                    }
                                    maxPtr == 2 && !moved && !scrolled && !zooming && dur < 300L -> {
                                        pad.click("right")
                                        hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    }
                                    maxPtr == 1 && !moved && !padDragging && !absDragging && !longFired && dur < 280L -> {
                                        if (!directTouch) {
                                            pad.click("left")
                                            lastTapUp = SystemClock.uptimeMillis()
                                        } else if (downNorm != null) {
                                            Core.conn.mouseAbs(downNorm.first, downNorm.second, "click")
                                            hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        } else {
                                            val next = !showHud
                                            showHud = next
                                            if (next) hudTick++
                                        }
                                    }
                                }
                            }
                        }
                    },
            )

            if (cropEditing) {
                LiveAreaCropOverlay(
                    boxWpx = boxWpx,
                    boxHpx = boxHpx,
                    dispWpx = dispWpx,
                    dispHpx = dispHpx,
                    srcW = vidW,
                    srcH = vidH,
                    initialTarget = Core.screenCropPrevTarget.value,
                    onApply = { x, y, w, h -> applyCropEditor(x, y, w, h) },
                    onResetFull = { resetFullFromCropEditor() },
                    onCancel = { cancelCropEditor() },
                )
            } else if (fullscreen) {
                // Tombol sudut mungil saat HUD tersembunyi agar kontrol selalu mudah dipanggil 1 ketuk
                if (!showHud) {
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .windowInsetsPadding(WindowInsets.displayCutout)
                            .padding(12.dp)
                            .size(38.dp)
                            .clip(CircleShape)
                            .background(Surf.copy(alpha = 0.85f))
                            .clickable {
                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                showHud = true
                                hudTick++
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Default.Tune,
                            contentDescription = "Show controls",
                            tint = Ink,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                // HUD kontrol pil mengambang V2 di pojok kanan atas (adaptif Portrait & Landscape agar tidak terpotong)
                AnimatedVisibility(
                    visible = showHud,
                    enter = fadeIn(),
                    exit = fadeOut(),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .windowInsetsPadding(WindowInsets.displayCutout)
                        .padding(12.dp),
                ) {
                    val pillH = if (landscape) 42.dp else 36.dp
                    val pillFs = if (landscape) 14.sp else 12.5.sp
                    val pillPad = if (landscape) 12.dp else 9.dp
                    val pillRad = if (landscape) 14.dp else 12.dp
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(24.dp))
                            .background(Surf.copy(alpha = 0.94f))
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = if (landscape) 6.dp else 5.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(if (landscape) 6.dp else 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // Mode: Pad vs Sentuh
                        Row(
                            Modifier
                                .height(pillH)
                                .clip(RoundedCornerShape(pillRad))
                                .background(if (directTouch) Accent else Surf2)
                                .clickable {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    directTouch = !directTouch
                                    hudTick++
                                    Core.toasts.tryEmit(if (directTouch) "Direct Touch Mode" else "Trackpad Mode")
                                }
                                .padding(horizontal = pillPad),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Icon(
                                Icons.Default.TouchApp,
                                contentDescription = if (directTouch) "Direct Touch Mode" else "Trackpad Mode",
                                tint = Ink,
                                modifier = Modifier.size(if (landscape) 18.dp else 16.dp),
                            )
                            Text(
                                if (landscape) {
                                    if (directTouch) "Mode: Touch" else "Mode: Pad"
                                } else {
                                    if (directTouch) "Touch" else "Pad"
                                },
                                color = Ink,
                                fontSize = pillFs,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                            )
                        }
                        // Keyboard
                        Row(
                            Modifier
                                .height(pillH)
                                .clip(RoundedCornerShape(pillRad))
                                .background(if (showKb) Accent else Surf2)
                                .clickable {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    showKb = !showKb
                                    hudTick++
                                }
                                .padding(horizontal = pillPad),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Icon(
                                Icons.Default.Keyboard,
                                contentDescription = "Keyboard",
                                tint = Ink,
                                modifier = Modifier.size(if (landscape) 18.dp else 16.dp),
                            )
                            if (landscape) {
                                Text(
                                    "Keyboard",
                                    color = Ink,
                                    fontSize = pillFs,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                )
                            }
                        }
                        // Window Peek
                        Box(
                            Modifier
                                .size(pillH)
                                .clip(RoundedCornerShape(pillRad))
                                .background(if (screenTarget.isWindow) Accent else Surf2)
                                .clickable {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    showKb = false
                                    showPeekSheet = true
                                    hudTick++
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Default.PictureInPictureAlt,
                                contentDescription = "Window Peek",
                                tint = Ink,
                                modifier = Modifier.size(if (landscape) 18.dp else 16.dp),
                            )
                        }
                        // Live Area Crop
                        Box(
                            Modifier
                                .size(pillH)
                                .clip(RoundedCornerShape(pillRad))
                                .background(if (screenTarget.isCrop) Accent else Surf2)
                                .clickable {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    enterCropEditor(fromFullscreen = true)
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Default.Crop,
                                contentDescription = "Live Area Crop",
                                tint = Ink,
                                modifier = Modifier.size(if (landscape) 18.dp else 16.dp),
                            )
                        }
                        if (scale > 1.02f) {
                            Row(
                                Modifier
                                    .height(pillH)
                                    .clip(RoundedCornerShape(pillRad))
                                    .background(Surf2)
                                    .clickable {
                                        scale = 1f
                                        offset = Offset.Zero
                                        hudTick++
                                    }
                                    .padding(horizontal = if (landscape) 10.dp else 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Icon(Icons.Default.Refresh, "Reset zoom", tint = Ink, modifier = Modifier.size(15.dp))
                                Text("${"%.1f".format(scale)}×", color = Ink, fontSize = if (landscape) 13.sp else 12.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                            }
                        }
                        if (onToggleOrientation != null) {
                            Box(
                                Modifier
                                    .size(pillH)
                                    .clip(RoundedCornerShape(pillRad))
                                    .background(if (fsPortrait) Accent else Surf2)
                                    .clickable {
                                        hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        onToggleOrientation()
                                        hudTick++
                                    },
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    Icons.Default.ScreenRotation,
                                    contentDescription = if (fsPortrait) "Rotate to Landscape" else "Rotate to Portrait",
                                    tint = Ink,
                                    modifier = Modifier.size(if (landscape) 18.dp else 16.dp),
                                )
                            }
                        }
                        Box(
                            Modifier
                                .height(pillH)
                                .clip(RoundedCornerShape(pillRad))
                                .background(Surf2)
                                .clickable {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    showKb = false
                                    Core.screenFullscreen.value = false
                                }
                                .padding(horizontal = if (landscape) 14.dp else 10.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(
                                "Exit",
                                color = Danger,
                                fontSize = pillFs,
                                fontWeight = FontWeight.SemiBold,
                                maxLines = 1,
                            )
                        }
                    }
                }

                // Dock Keyboard mengambang V2 di bagian bawah layar penuh (#121214 tepat di atas IME / nav bar)
                AnimatedVisibility(
                    visible = showKb,
                    enter = fadeIn(tween(170)) + slideInVertically(tween(200, easing = FastOutSlowInEasing)) { it / 2 },
                    exit = fadeOut(tween(130)) + slideOutVertically(tween(150)) { it / 2 },
                    modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
                ) {
                    Column(
                        Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp))
                            .background(NavBg.copy(alpha = 0.96f))
                            .windowInsetsPadding(
                                WindowInsets.ime
                                    .union(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                                    .union(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)),
                            )
                            .pointerInput(Unit) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = true)
                                    down.consume()
                                }
                            }
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                    ) {
                        KeyboardPanel(Core.conn, compact = true, showVoice = true, onClose = { showKb = false })
                    }
                }

                if (hasContent && !connected) {
                    Box(
                        Modifier
                            .align(Alignment.TopStart)
                            .windowInsetsPadding(WindowInsets.displayCutout)
                            .padding(12.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Surf.copy(alpha = 0.88f))
                            .padding(horizontal = 10.dp, vertical = 6.dp),
                    ) {
                        Text(
                            if (connState is Conn.Online) "Connecting…" else "Disconnected",
                            color = Muted,
                            fontSize = 12.sp,
                            maxLines = 1,
                        )
                    }
                } else if (showHud && screenTarget.isActive) {
                    Row(
                        Modifier
                            .align(Alignment.TopStart)
                            .windowInsetsPadding(WindowInsets.displayCutout)
                            .padding(12.dp)
                            .widthIn(max = 220.dp)
                            .height(34.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Surf.copy(alpha = 0.92f))
                            .border(1.dp, AccentTint.copy(alpha = 0.4f), RoundedCornerShape(12.dp))
                            .clickable {
                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                if (screenTarget.isWindow) showPeekSheet = true
                                else enterCropEditor(fromFullscreen = true)
                            }
                            .padding(start = 10.dp, end = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(Modifier.size(7.dp).clip(CircleShape).background(AccentTint))
                        Text(
                            if (screenTarget.isWindow) screenTarget.title.ifBlank { screenTarget.proc } else "Crop",
                            color = Ink,
                            fontSize = 12.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Box(
                            Modifier
                                .size(24.dp)
                                .clip(CircleShape)
                                .background(Surf2)
                                .clickable {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    Core.conn.setScreenTargetFull()
                                    Core.toasts.tryEmit("Switched to Full Screen")
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.Default.Close, "Full Screen", tint = Ink, modifier = Modifier.size(14.dp))
                        }
                    }
                }
            } else {
                // Mode preview split: tombol Peek, Crop & Fullscreen mengambang di pojok kanan atas (V2)
                Row(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(8.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (hasContent && scale > 1.02f) {
                        Row(
                            Modifier
                                .height(32.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xD9121214))
                                .border(1.dp, Color(0x29FFFFFF), RoundedCornerShape(10.dp))
                                .clickable {
                                    scale = 1f
                                    offset = Offset.Zero
                                }
                                .padding(horizontal = 9.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(Icons.Default.Refresh, "Reset zoom", tint = Ink, modifier = Modifier.size(14.dp))
                            Text("${"%.1f".format(scale)}×", color = Ink, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                        }
                    }
                    Box(
                        Modifier
                            .size(32.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (screenTarget.isWindow) Accent else Color(0xD9121214))
                            .border(1.dp, if (screenTarget.isWindow) AccentTint.copy(alpha = 0.6f) else Color(0x29FFFFFF), RoundedCornerShape(10.dp))
                            .clickable {
                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                showPeekSheet = true
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Default.PictureInPictureAlt,
                            contentDescription = "Window Peek",
                            tint = Ink,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    Box(
                        Modifier
                            .size(32.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(if (screenTarget.isCrop) Accent else Color(0xD9121214))
                            .border(1.dp, if (screenTarget.isCrop) AccentTint.copy(alpha = 0.6f) else Color(0x29FFFFFF), RoundedCornerShape(10.dp))
                            .clickable {
                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                enterCropEditor(fromFullscreen = false)
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            Icons.Default.Crop,
                            contentDescription = "Live Area Crop",
                            tint = Ink,
                            modifier = Modifier.size(16.dp),
                        )
                    }
                    if (showFullscreenBtn) {
                        Box(
                            Modifier
                                .size(32.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xD9121214))
                                .border(1.dp, Color(0x29FFFFFF), RoundedCornerShape(10.dp))
                                .clickable {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    Core.padKb.value = false
                                    Core.padGyro.value = false
                                    Core.screenFullscreen.value = true
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                Icons.Default.Fullscreen,
                                contentDescription = "Fullscreen",
                                tint = Ink,
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
                if (hasContent && !connected) {
                    Box(
                        Modifier
                            .align(Alignment.TopStart)
                            .padding(8.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xD9121214))
                            .border(1.dp, Color(0x29FFFFFF), RoundedCornerShape(10.dp))
                            .padding(horizontal = 9.dp, vertical = 5.dp),
                    ) {
                        Text(
                            if (connState is Conn.Online) "Connecting…" else "Disconnected",
                            color = Muted,
                            fontSize = 11.sp,
                            maxLines = 1,
                        )
                    }
                } else if (screenTarget.isActive) {
                    Row(
                        Modifier
                            .align(Alignment.TopStart)
                            .padding(8.dp)
                            .widthIn(max = 165.dp)
                            .height(30.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Color(0xD9121214))
                            .border(1.dp, AccentTint.copy(alpha = 0.45f), RoundedCornerShape(10.dp))
                            .clickable {
                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                if (screenTarget.isWindow) showPeekSheet = true
                                else enterCropEditor(fromFullscreen = false)
                            }
                            .padding(start = 8.dp, end = 4.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Box(Modifier.size(6.dp).clip(CircleShape).background(AccentTint))
                        Text(
                            if (screenTarget.isWindow) screenTarget.title.ifBlank { screenTarget.proc } else "Crop",
                            color = Ink,
                            fontSize = 11.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Box(
                            Modifier
                                .size(22.dp)
                                .clip(CircleShape)
                                .background(Surf2)
                                .clickable {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    Core.conn.setScreenTargetFull()
                                    Core.toasts.tryEmit("Switched to Full Screen")
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.Default.Close, "Full Screen", tint = Ink, modifier = Modifier.size(13.dp))
                        }
                    }
                }
            }

            // Banner status bila jendela yang sedang di-Peek diminimize di PC -> 1 ketuk Restore
            if (!cropEditing && screenTarget.isWindow && screenTarget.minimized) {
                Row(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = if (fullscreen) 20.dp else 10.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Surf.copy(alpha = 0.94f))
                        .border(1.dp, Color(0x29FFFFFF), RoundedCornerShape(14.dp))
                        .padding(start = 12.dp, end = 6.dp, top = 6.dp, bottom = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text("Window minimized", color = Ink, fontSize = 12.5.sp, fontWeight = FontWeight.Medium)
                    Box(
                        Modifier
                            .height(28.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(Accent)
                            .clickable {
                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                Core.conn.restorePeekWindow(screenTarget.hwnd)
                            }
                            .padding(horizontal = 10.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Restore", color = Ink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }

    if (showPeekSheet) {
        WindowPeekSheet(
            currentTarget = screenTarget,
            onDismiss = { showPeekSheet = false },
        )
    }
}

/** Bottom Tab Bar V2 (#121214, tanpa border atas, pil biru transparan #0A6CDB3D + ikon/label #4DA3FF). */
@Composable
private fun BottomNavBar() {
    val hf = LocalHapticFeedback.current
    Row(
        Modifier
            .fillMaxWidth()
            .background(NavBg)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
            .padding(horizontal = 8.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        NAV.forEachIndexed { i, n ->
            val selected = Core.tab.intValue == i
            val (interaction, pressScale) = rememberPressInteraction(0.92f)
            val fg by animateColorAsState(if (selected) AccentTint else Muted, tween(170), label = "navFg")
            val pillBg by animateColorAsState(if (selected) AccentBg else Color.Transparent, tween(170), label = "navPill")
            val iconScale by animateFloatAsState(
                targetValue = if (selected) 1.06f else 1f,
                animationSpec = spring(dampingRatio = 0.72f, stiffness = 560f),
                label = "navIconScale",
            )
            Column(
                Modifier
                    .weight(1f)
                    .scaleLayer(pressScale)
                    .clip(RoundedCornerShape(14.dp))
                    .clickable(interactionSource = interaction, indication = LocalIndication.current) {
                        if (Core.tab.intValue != i) {
                            hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            Core.tab.intValue = i
                        }
                    }
                    .padding(vertical = 2.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(
                    Modifier
                        .width(56.dp)
                        .height(32.dp)
                        .clip(CircleShape)
                        .background(pillBg),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        n.icon,
                        contentDescription = n.label,
                        tint = fg,
                        modifier = Modifier.size(23.dp).scaleLayer(iconScale),
                    )
                }
                Text(
                    n.label,
                    color = fg,
                    fontSize = 11.5.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

/** Side Navigation Rail V2 (72dp, #121214, dipakai di Landscape normal DAN Landscape + Layar!). */
@Composable
private fun SideNavRail() {
    val hf = LocalHapticFeedback.current
    Column(
        Modifier
            .fillMaxHeight()
            .background(NavBg)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical + WindowInsetsSides.Start))
            .width(72.dp)
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 6.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterVertically),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        NAV.forEachIndexed { i, n ->
            val selected = Core.tab.intValue == i
            val (interaction, pressScale) = rememberPressInteraction(0.92f)
            val fg by animateColorAsState(if (selected) AccentTint else Muted, tween(170), label = "railFg")
            val pillBg by animateColorAsState(if (selected) AccentBg else Color.Transparent, tween(170), label = "railPill")
            val iconScale by animateFloatAsState(
                targetValue = if (selected) 1.06f else 1f,
                animationSpec = spring(dampingRatio = 0.72f, stiffness = 560f),
                label = "railIconScale",
            )
            Column(
                Modifier
                    .fillMaxWidth()
                    .scaleLayer(pressScale)
                    .clip(RoundedCornerShape(14.dp))
                    .clickable(interactionSource = interaction, indication = LocalIndication.current) {
                        if (Core.tab.intValue != i) {
                            hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            Core.tab.intValue = i
                        }
                    }
                    .padding(vertical = 4.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Box(
                    Modifier
                        .width(54.dp)
                        .height(32.dp)
                        .clip(CircleShape)
                        .background(pillBg),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        n.icon,
                        contentDescription = n.label,
                        tint = fg,
                        modifier = Modifier.size(22.dp).scaleLayer(iconScale),
                    )
                }
                Text(
                    n.label,
                    color = fg,
                    fontSize = 11.sp,
                    fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
                    maxLines = 1,
                    softWrap = false,
                )
            }
        }
    }
}

@Composable
private fun MainScreen() {
    val snack = remember { SnackbarHostState() }
    val context = LocalContext.current
    var incomingHandoff by remember { mutableStateOf<HandoffIncoming?>(null) }

    LaunchedEffect(Unit) {
        merge(Core.conn.errors, Core.toasts).collect { msg ->
            launch {
                snack.currentSnackbarData?.dismiss()
                snack.showSnackbar(msg)
            }
        }
    }

    LaunchedEffect(Unit) {
        Core.conn.handoffIncoming.collect { h ->
            when (h.kind) {
                "url" -> {
                    val u = h.url.trim()
                    if (u.isNotEmpty()) {
                        val opened = runCatching {
                            val i = Intent(Intent.ACTION_VIEW, Uri.parse(u)).apply {
                                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            }
                            context.startActivity(i)
                        }.isSuccess
                        if (opened) {
                            val msg = if (h.tsSec > 0) "Continued at ${fmtTime(h.tsSec.toDouble())}"
                            else "Opened from ${h.source.ifBlank { "PC" }}"
                            Core.toasts.tryEmit(msg)
                        } else {
                            incomingHandoff = h
                        }
                    }
                }
                "text" -> {
                    if (h.text.isNotBlank()) {
                        runCatching {
                            val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                            cm.setPrimaryClip(ClipData.newPlainText("AllDeck PC", h.text))
                        }
                        incomingHandoff = h
                    }
                }
                "image" -> {
                    if (h.imageB64.isNotBlank()) incomingHandoff = h
                }
                else -> Core.toasts.tryEmit("No active browser URL or clipboard item on PC")
            }
        }
    }

    val landscape = isLandscape()
    val screenOn = isScreenActive()
    val gamepadOn = Core.gamepadMode.value
    val extOn = Core.extDisplayMode.value
    val snapOn = Core.snapScannerMode.value
    val micScreenOn = Core.phoneMicMode.value
    val webcamOn = Core.webcamMode.value
    val specialMode = gamepadOn || extOn || snapOn || micScreenOn || webcamOn
    val fullscreen = !specialMode && screenOn && Core.screenFullscreen.value
    val hideNav = !specialMode && Core.tab.intValue == 3 && Core.padKb.value
    val landscapeKb = !specialMode && !fullscreen && landscape && hideNav
    val immersive = gamepadOn || extOn || fullscreen || landscapeKb
    val overlayOpen = !specialMode && (Core.showSettings.value || Core.macroEditorOpen.value)
    val view = LocalView.current
    val keepScreenOn = screenOn || Core.tab.intValue == 3 || specialMode
    var fsPortrait by remember { mutableStateOf(false) }

    LaunchedEffect(fullscreen) {
        if (!fullscreen) {
            fsPortrait = false
            Core.screenCropEditing.value = false
            Core.screenCropReturnToSplit.value = false
            Core.screenCropPrevTarget.value = null
        }
    }
    DisposableEffect(context, fullscreen) {
        val act = context.findActivity()
        onDispose {
            if (fullscreen && act != null) {
                act.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
            }
        }
    }
    LaunchedEffect(context, fullscreen, fsPortrait) {
        if (fullscreen) {
            context.findActivity()?.requestedOrientation = if (fsPortrait) {
                ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
            } else {
                ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
        }
    }

    LaunchedEffect(Core.tab.intValue) {
        if (Core.tab.intValue != 3 && Core.padKb.value) {
            Core.padKb.value = false
        }
    }
    LaunchedEffect(screenOn) {
        if (!screenOn && Core.screenFullscreen.value) {
            Core.screenFullscreen.value = false
        }
    }
    BackHandler(enabled = Core.padKb.value) {
        Core.padKb.value = false
    }
    BackHandler(enabled = fullscreen && !Core.screenCropEditing.value) {
        Core.screenFullscreen.value = false
    }
    DisposableEffect(view, keepScreenOn) {
        view.keepScreenOn = keepScreenOn
        onDispose { view.keepScreenOn = false }
    }
    DisposableEffect(view, immersive, landscape) {
        val window = context.findActivity()?.window
        val controller = window?.let { WindowCompat.getInsetsController(it, view) }
        if (window != null) {
            WindowCompat.setDecorFitsSystemWindows(window, false)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                val wantCutout = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
                } else {
                    WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                }
                if (window.attributes.layoutInDisplayCutoutMode != wantCutout) {
                    window.attributes = window.attributes.apply { layoutInDisplayCutoutMode = wantCutout }
                }
            }
        }
        if (immersive && controller != null) {
            controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            controller.hide(WindowInsetsCompat.Type.systemBars())
        } else {
            controller?.show(WindowInsetsCompat.Type.systemBars())
        }
        onDispose {
            if (immersive) {
                controller?.show(WindowInsetsCompat.Type.systemBars())
            }
        }
    }

    Box(Modifier.fillMaxSize().background(Bg)) {
        if (gamepadOn) {
            GamepadPage(onExit = { Core.gamepadMode.value = false })
            SnackbarHost(
                snack,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.displayCutout)
                    .padding(bottom = 12.dp),
            )
        } else if (extOn) {
            ExternalDisplayPage(onExit = { Core.extDisplayMode.value = false })
            SnackbarHost(
                snack,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.displayCutout)
                    .padding(bottom = 12.dp),
            )
        } else if (snapOn) {
            SnapScannerScreen(onExit = { Core.snapScannerMode.value = false })
            SnackbarHost(
                snack,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                    .padding(bottom = 12.dp),
            )
        } else if (micScreenOn) {
            PhoneMicScreen(onExit = { Core.phoneMicMode.value = false })
            SnackbarHost(
                snack,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                    .padding(bottom = 12.dp),
            )
        } else if (webcamOn) {
            ProWebcamScreen(onExit = { Core.webcamMode.value = false })
            SnackbarHost(
                snack,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                    .padding(bottom = 12.dp),
            )
        } else if (fullscreen) {
            ScreenMonitorView(
                fillPane = true,
                fullscreen = true,
                fsPortrait = fsPortrait,
                onToggleOrientation = { fsPortrait = !fsPortrait },
                modifier = Modifier.fillMaxSize(),
            )
            SnackbarHost(
                snack,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.displayCutout)
                    .padding(bottom = 12.dp),
            )
        } else if (landscapeKb) {
            // Mode Fullscreen Keyboard seragam untuk semua Landscape (baik dengan Tampil Layar maupun tanpa Layar)
            Box(Modifier.fillMaxSize().background(if (screenOn) Color.Black else Bg)) {
                if (screenOn) {
                    ScreenMonitorView(
                        fillPane = true,
                        fullscreen = false,
                        showFullscreenBtn = false,
                        rounded = 0.dp,
                        modifier = Modifier.fillMaxSize(),
                    )
                    Column(
                        Modifier
                            .align(Alignment.BottomCenter)
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp))
                            .background(NavBg.copy(alpha = 0.96f))
                            .windowInsetsPadding(
                                WindowInsets.ime
                                    .union(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                                    .union(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)),
                            )
                            .pointerInput(Unit) {
                                awaitEachGesture {
                                    val down = awaitFirstDown(requireUnconsumed = true)
                                    down.consume()
                                }
                            }
                            .padding(horizontal = 14.dp, vertical = 10.dp),
                    ) {
                        KeyboardPanel(Core.conn, compact = true, showVoice = true, onClose = { Core.padKb.value = false })
                    }
                } else {
                    Column(Modifier.fillMaxSize()) {
                        LandscapeTrackpadAboveKeyboard(
                            c = Core.conn,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxWidth()
                                .windowInsetsPadding(
                                    WindowInsets.displayCutout.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal),
                                ),
                        )
                        Column(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp))
                                .background(NavBg.copy(alpha = 0.96f))
                                .windowInsetsPadding(
                                    WindowInsets.ime
                                        .union(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                                        .union(WindowInsets.displayCutout.only(WindowInsetsSides.Horizontal)),
                                )
                                .padding(horizontal = 14.dp, vertical = 10.dp),
                        ) {
                            KeyboardPanel(Core.conn, compact = true, showVoice = true, onClose = { Core.padKb.value = false })
                        }
                    }
                }
                SnackbarHost(
                    snack,
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .windowInsetsPadding(WindowInsets.displayCutout)
                        .padding(top = 8.dp),
                )
            }
        } else if (landscape && screenOn) {
            // Landscape + Layar V2: Left SideNavRail (72dp) + Middle (Header + Mirror 56%) + Right (PageContent 44% full height)
            Row(Modifier.fillMaxSize().background(Bg)) {
                SideNavRail()
                Column(
                    Modifier
                        .weight(0.56f)
                        .fillMaxHeight()
                        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom)),
                ) {
                    TopBar(compact = true, startSafeInset = false, narrow = true, applyEndInset = false)
                    Box(
                        Modifier
                            .weight(1f)
                            .fillMaxWidth()
                            .padding(start = 14.dp, end = 8.dp, top = 2.dp, bottom = 14.dp),
                    ) {
                        ScreenMonitorView(
                            fillPane = true,
                            rounded = 14.dp,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }
                Scaffold(
                    modifier = Modifier.weight(0.44f).fillMaxHeight(),
                    containerColor = Bg,
                    contentWindowInsets = WindowInsets(0, 0, 0, 0),
                    snackbarHost = { if (!overlayOpen) SnackbarHost(snack) },
                ) { pad ->
                    Box(
                        Modifier
                            .padding(pad)
                            .windowInsetsPadding(
                                WindowInsets.ime.union(
                                    WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.End + WindowInsetsSides.Bottom),
                                ),
                            )
                            .fillMaxSize(),
                    ) {
                        PageContent()
                    }
                }
            }
        } else if (landscape) {
            Row(Modifier.fillMaxSize().background(Bg)) {
                SideNavRail()
                val rightInsets = WindowInsets.ime.union(
                    WindowInsets.safeDrawing.only(WindowInsetsSides.End + WindowInsetsSides.Bottom),
                )
                Scaffold(
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    containerColor = Bg,
                    contentWindowInsets = WindowInsets(0, 0, 0, 0),
                    topBar = { TopBar(compact = true, startSafeInset = false) },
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
                bottomBar = { if (!hideNav) BottomNavBar() },
            ) { pad ->
                val mod = if (hideNav) {
                    Modifier.padding(pad).windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)).fillMaxSize()
                } else {
                    Modifier.padding(pad).consumeWindowInsets(pad).imePadding().fillMaxSize()
                }
                val screenH = LocalConfiguration.current.screenHeightDp
                val portraitScreenMax = if (hideNav) {
                    if (screenH >= 800) 180.dp else 140.dp
                } else {
                    if (screenH >= 800) 204.dp else 168.dp
                }
                Column(mod) {
                    AnimatedVisibility(
                        visible = screenOn,
                        enter = fadeIn(tween(190)) + expandVertically(tween(220, easing = FastOutSlowInEasing)),
                        exit = fadeOut(tween(140)) + shrinkVertically(tween(180)),
                    ) {
                        Box(Modifier.fillMaxWidth().padding(start = 16.dp, end = 16.dp, top = 2.dp, bottom = 8.dp)) {
                            ScreenMonitorView(
                                fillPane = false,
                                rounded = 14.dp,
                                previewMaxHeight = portraitScreenMax,
                            )
                        }
                    }
                    Box(Modifier.weight(1f).fillMaxWidth()) {
                        PageContent()
                    }
                }
            }
        }

        AnimatedVisibility(
            visible = !specialMode && !fullscreen && !landscapeKb && Core.showSettings.value,
            enter = fadeIn(tween(180)) + slideInVertically(tween(210, easing = FastOutSlowInEasing)) { it / 14 },
            exit = fadeOut(tween(140)) + slideOutVertically(tween(160)) { it / 14 },
        ) {
            SettingsPage(onBack = { Core.showSettings.value = false })
        }
        AnimatedVisibility(
            visible = !specialMode && !fullscreen && !landscapeKb && Core.macroEditorOpen.value,
            enter = fadeIn(tween(180)) + slideInVertically(tween(210, easing = FastOutSlowInEasing)) { it / 14 },
            exit = fadeOut(tween(140)) + slideOutVertically(tween(160)) { it / 14 },
        ) {
            MacroEditorHost()
        }
        if (!specialMode && !fullscreen && !landscapeKb && overlayOpen) {
            SnackbarHost(
                snack,
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                    .padding(bottom = 8.dp),
            )
        }

        incomingHandoff?.let { h ->
            IncomingHandoffSheet(item = h, onDismiss = { incomingHandoff = null })
        }
    }
}

@Composable
private fun IncomingHandoffSheet(item: HandoffIncoming, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    var imgBmp by remember(item.imageB64) { mutableStateOf<ImageBitmap?>(null) }
    var imgBytes by remember(item.imageB64) { mutableStateOf<ByteArray?>(null) }
    LaunchedEffect(item.imageB64) {
        if (item.kind == "image" && item.imageB64.isNotBlank()) {
            val bytes = withContext(Dispatchers.Default) {
                runCatching { Base64.decode(item.imageB64, Base64.DEFAULT) }.getOrNull()
            }
            imgBytes = bytes
            imgBmp = if (bytes != null) withContext(Dispatchers.Default) { decodePreviewImageBitmap(bytes) } else null
        }
    }

    V2BottomSheet(onDismiss = onDismiss) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    item.title.ifBlank { "Received from PC" },
                    color = Ink,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    when (item.kind) {
                        "text" -> "Copied to phone clipboard"
                        "image" -> "Image from PC clipboard"
                        else -> item.source.ifBlank { "From PC" }
                    },
                    color = Good,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                )
            }

            if (item.kind == "image") {
                val bmp = imgBmp
                if (bmp != null) {
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .heightIn(min = 140.dp, max = 300.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(Surf),
                        contentAlignment = Alignment.Center,
                    ) {
                        Image(bitmap = bmp, contentDescription = null, contentScale = ContentScale.Fit, modifier = Modifier.fillMaxSize())
                    }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        Modifier
                            .weight(1f)
                            .height(48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Accent)
                            .clickable(enabled = imgBytes != null) {
                                val bytes = imgBytes ?: return@clickable
                                Core.scope.launch {
                                    val name = "AllDeck_${System.currentTimeMillis()}.jpg"
                                    val uri = withContext(Dispatchers.IO) { saveJpegToPictures(ctx, bytes, name) }
                                    Core.toasts.tryEmit(if (uri != null) "Saved to Pictures/AllDeck" else "Failed to save image")
                                }
                                onDismiss()
                            },
                        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Default.Save, null, tint = Ink, modifier = Modifier.size(18.dp))
                        Text("Save to Gallery", color = Ink, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Box(
                        Modifier
                            .weight(0.75f)
                            .height(48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Surf2)
                            .clickable(onClick = onDismiss),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Close", color = Ink, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            } else {
                val body = if (item.kind == "url") item.url else item.text
                Box(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 240.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Surf)
                        .verticalScroll(rememberScrollState())
                        .padding(14.dp),
                ) {
                    Text(body, color = Ink, fontSize = 14.sp, lineHeight = 20.sp)
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        Modifier
                            .weight(1f)
                            .height(48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Accent)
                            .clickable {
                                val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                                cm.setPrimaryClip(ClipData.newPlainText("AllDeck PC", body))
                                Core.toasts.tryEmit("Copied")
                                onDismiss()
                            },
                        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Default.ContentCopy, null, tint = Ink, modifier = Modifier.size(18.dp))
                        Text("Copy", color = Ink, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Row(
                        Modifier
                            .weight(1f)
                            .height(48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Surf2)
                            .clickable {
                                runCatching {
                                    val si = Intent(Intent.ACTION_SEND).apply {
                                        type = "text/plain"
                                        putExtra(Intent.EXTRA_TEXT, body)
                                    }
                                    ctx.startActivity(Intent.createChooser(si, "Share"))
                                }
                                onDismiss()
                            },
                        horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Default.Share, null, tint = Ink, modifier = Modifier.size(18.dp))
                        Text("Share", color = Ink, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun TopBar(
    compact: Boolean,
    startSafeInset: Boolean,
    narrow: Boolean = false,
    padTyping: Boolean = false,
    applyTopInset: Boolean = true,
    applyEndInset: Boolean = true,
) {
    val st by Core.conn.state.collectAsStateWithLifecycle()
    val screenOn by Core.conn.screenStream.collectAsStateWithLifecycle()
    val phoneSpk by Core.conn.audioStream.collectAsStateWithLifecycle()
    val spkMode by Core.conn.audioStreamMode.collectAsStateWithLifecycle()
    val phoneMic by Core.conn.phoneMicActive.collectAsStateWithLifecycle()
    val phoneMicMuted by Core.conn.phoneMicMuted.collectAsStateWithLifecycle()
    val macroProg by Core.conn.macroProg.collectAsStateWithLifecycle()
    val soundProg by Core.conn.soundProg.collectAsStateWithLifecycle()
    val hf = LocalHapticFeedback.current
    val online = st is Conn.Online
    val pageTitle = NAV[Core.tab.intValue.coerceIn(0, NAV.lastIndex)].label

    val topMod = if (compact) {
        var sides: WindowInsetsSides? = null
        if (applyTopInset) sides = WindowInsetsSides.Top
        if (startSafeInset) sides = if (sides != null) sides + WindowInsetsSides.Start else WindowInsetsSides.Start
        if (applyEndInset) sides = if (sides != null) sides + WindowInsetsSides.End else WindowInsetsSides.End
        Modifier
            .fillMaxWidth()
            .let { if (sides != null) it.windowInsetsPadding(WindowInsets.safeDrawing.only(sides)) else it }
            .height(if (padTyping) 38.dp else if (narrow) 50.dp else 54.dp)
            .padding(horizontal = if (padTyping) 4.dp else if (narrow) 14.dp else 16.dp)
    } else {
        Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 8.dp)
    }

    val btnSize = when {
        padTyping -> 32.dp
        narrow -> 38.dp
        else -> 44.dp
    }
    val btnIcon = when {
        padTyping -> 16.dp
        narrow -> 19.dp
        else -> 22.dp
    }
    val btnGap = if (padTyping) 6.dp else if (narrow) 8.dp else 10.dp
    val titleSize = when {
        padTyping -> 19.sp
        narrow -> 23.sp
        compact -> 25.sp
        else -> 29.sp
    }

    val statusColor by animateColorAsState(
        when (st) {
            is Conn.Online -> Good
            is Conn.Connecting -> Muted
            else -> Danger
        },
        tween(220),
        label = "topStatusColor",
    )

    Row(topMod, verticalAlignment = Alignment.CenterVertically) {
        // Lampu indikator status koneksi solid 12dp (V2 tanpa halo luar)
        Box(
            Modifier
                .padding(end = 10.dp)
                .size(if (padTyping) 10.dp else 12.dp)
                .clip(CircleShape)
                .background(statusColor),
        )
        Text(
            pageTitle,
            color = Ink,
            fontWeight = FontWeight.Bold,
            fontSize = titleSize,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(end = 8.dp),
        )
        if (st is Conn.Lost) {
            val (reconnInt, reconnScale) = rememberPressInteraction(0.92f)
            Box(
                Modifier
                    .padding(end = btnGap)
                    .scaleLayer(reconnScale)
                    .size(btnSize)
                    .clip(CircleShape)
                    .background(Surf)
                    .clickable(interactionSource = reconnInt, indication = LocalIndication.current) {
                        hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        Core.conn.reconnectNow()
                        Core.toasts.tryEmit("Reconnecting…")
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Default.Refresh, "Reconnect", tint = Danger, modifier = Modifier.size(btnIcon))
            }
        }
        if (Core.tab.intValue != 1 && (macroProg.running || soundProg.playing)) {
            val (stpInt, stpScale) = rememberPressInteraction(0.92f)
            Box(
                Modifier
                    .padding(end = btnGap)
                    .scaleLayer(stpScale)
                    .size(btnSize)
                    .clip(CircleShape)
                    .background(Surf)
                    .border(1.dp, Danger.copy(alpha = 0.5f), CircleShape)
                    .clickable(interactionSource = stpInt, indication = LocalIndication.current) {
                        hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        if (macroProg.running) {
                            Core.conn.macroCancel()
                            Core.toasts.tryEmit("Macro stopped")
                        } else {
                            Core.conn.stopSounds()
                            Core.toasts.tryEmit("Sound stopped")
                        }
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Default.Stop, "Stop macro/sound", tint = Danger, modifier = Modifier.size(btnIcon))
            }
        }
        if (phoneMic) {
            val (micInt, micScale) = rememberPressInteraction(0.92f)
            val micBg by animateColorAsState(if (phoneMicMuted) Surf else Accent, tween(170), label = "topMicBg")
            Box(
                Modifier
                    .padding(end = btnGap)
                    .scaleLayer(micScale)
                    .size(btnSize)
                    .clip(CircleShape)
                    .background(micBg)
                    .let { if (phoneMicMuted) it.border(1.dp, Warn.copy(alpha = 0.6f), CircleShape) else it }
                    .clickable(interactionSource = micInt, indication = LocalIndication.current) {
                        hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        Core.padKb.value = false
                        Core.padGyro.value = false
                        Core.showSettings.value = false
                        Core.phoneMicMode.value = true
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    if (phoneMicMuted) Icons.Default.MicOff else Icons.Default.Mic,
                    contentDescription = "Wireless Mic",
                    tint = if (phoneMicMuted) Warn else Ink,
                    modifier = Modifier.size(btnIcon),
                )
                if (!phoneMicMuted) {
                    Box(
                        Modifier
                            .align(Alignment.TopEnd)
                            .padding(5.dp)
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(Good),
                    )
                }
            }
        }
        // Speaker HP (lingkaran borderless, #0A6CDB saat aktif)
        val (spkInt, spkScale) = rememberPressInteraction(0.92f)
        val spkBg by animateColorAsState(if (phoneSpk) Accent else Surf, tween(170), label = "spkBg")
        Box(
            Modifier
                .padding(end = btnGap)
                .scaleLayer(spkScale)
                .size(btnSize)
                .clip(CircleShape)
                .background(spkBg)
                .clickable(interactionSource = spkInt, indication = LocalIndication.current) {
                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    if (!phoneSpk && !online) {
                        Core.toasts.tryEmit("Not connected to PC")
                    } else {
                        val turningOn = !phoneSpk
                        Core.conn.togglePhoneSpeaker()
                        Core.toasts.tryEmit(if (turningOn) "Phone speaker enabled" else "Phone speaker disabled")
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Default.SpeakerPhone,
                contentDescription = if (phoneSpk) "Disable Phone Speaker" else "Enable Phone Speaker",
                tint = if (phoneSpk || online) Ink else Muted,
                modifier = Modifier.size(btnIcon),
            )
            if (phoneSpk) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(5.dp)
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(if (spkMode.isNotEmpty()) Good else Muted),
                )
            }
        }
        // Layar Windows real-time (lingkaran borderless, #0A6CDB saat aktif)
        val (scrInt, scrScale) = rememberPressInteraction(0.92f)
        val scrBg by animateColorAsState(if (screenOn) Accent else Surf, tween(170), label = "scrBg")
        Box(
            Modifier
                .padding(end = btnGap)
                .scaleLayer(scrScale)
                .size(btnSize)
                .clip(CircleShape)
                .background(scrBg)
                .clickable(interactionSource = scrInt, indication = LocalIndication.current) {
                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    if (!screenOn && !online) {
                        Core.toasts.tryEmit("Not connected to PC")
                    } else {
                        Core.conn.toggleScreenStream()
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Default.DesktopWindows,
                contentDescription = if (screenOn) "Hide PC screen" else "Show PC screen",
                tint = if (screenOn || online) Ink else Muted,
                modifier = Modifier.size(btnIcon),
            )
        }
        // Pengaturan (lingkaran borderless)
        val (setInt, setScale) = rememberPressInteraction(0.92f)
        Box(
            Modifier
                .scaleLayer(setScale)
                .size(btnSize)
                .clip(CircleShape)
                .background(Surf)
                .clickable(interactionSource = setInt, indication = LocalIndication.current) {
                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    Core.showSettings.value = true
                },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                Icons.Default.Settings,
                contentDescription = "Settings",
                tint = Ink,
                modifier = Modifier.size(btnIcon),
            )
        }
    }
}
