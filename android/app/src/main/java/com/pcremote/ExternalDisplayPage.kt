package com.pcremote

import android.content.pm.ActivityInfo
import android.os.SystemClock
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AspectRatio
import androidx.compose.material.icons.filled.Block
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Keyboard
import androidx.compose.material.icons.filled.OpenWith
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.ScreenRotation
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.abs

private data class ExtResPreset(val label: String, val w: Int, val h: Int)

private val EXT_RES_PRESETS = listOf(
    ExtResPreset("20:9 Sharp", 2400, 1080),
    ExtResPreset("20:9 Full", 1800, 810),
    ExtResPreset("20:9 Light", 1600, 720),
    ExtResPreset("Full HD", 1920, 1080),
    ExtResPreset("HD 720p", 1280, 720),
)

private val EXT_SIDES = listOf(
    "right" to "Right",
    "left" to "Left",
    "top" to "Top",
    "bottom" to "Bottom",
)

/**
 * Mode Layar Eksternal (Monitor ke-2 Windows 60 FPS di HP — v24.0):
 * - Otomatis memperluas desktop Windows ke Monitor ke-2 (Virtual Display Driver MttVDD atau monitor fisik ke-2).
 * - Sentuh Langsung 1:1 pada koordinat Monitor #2 (bisa diganti ke Mode Trackpad), scroll 2 jari, zoom 1x-4x, & Keyboard+Dikte.
 * - Kontrol cepat Posisi (Kanan/Kiri/Atas/Bawah), Resolusi (termasuk rasio 20:9 Xiaomi 14T), & Putar (Landscape/Portrait).
 * - Saat keluar, otomatis mengembalikan Windows ke 1 layar (0% beban GPU/RAM saat idle) & menarik jendela kembali ke laptop.
 */
@Composable
fun ExternalDisplayPage(onExit: () -> Unit) {
    val ctx = LocalContext.current
    val hf = LocalHapticFeedback.current
    val localDensity = LocalDensity.current

    val connState by Core.conn.state.collectAsStateWithLifecycle()
    val extInfo by Core.conn.extDisplay.collectAsStateWithLifecycle()
    val frame by Core.conn.screenFrame.collectAsStateWithLifecycle()
    val isH264 by Core.conn.screenIsH264.collectAsStateWithLifecycle()
    val hasVideoFrame by Core.conn.screenHasVideoFrame.collectAsStateWithLifecycle()
    val videoSize by Core.conn.screenVideoSize.collectAsStateWithLifecycle()
    val connected by Core.conn.screenConnected.collectAsStateWithLifecycle()
    val sens by Core.store.padSens.collectAsStateWithLifecycle(initialValue = 1.4f)
    val natural by Core.store.padNatural.collectAsStateWithLifecycle(initialValue = true)

    val pad = remember { PadSender(Core.conn) }
    val scrollScope = rememberCoroutineScope()
    pad.sens = sens
    pad.natural = natural
    pad.density = localDensity.density
    DisposableEffect(pad) { onDispose { pad.cancelScrollMomentum() } }

    var prefsReady by remember { mutableStateOf(false) }
    var resIdx by remember { mutableIntStateOf(0) } // default 20:9 Tajam (2400x1080)
    var side by remember { mutableStateOf("right") }
    var portrait by remember { mutableStateOf(false) }
    var cursorMode by remember { mutableIntStateOf(1) } // 0 = Pad, 1 = Touch (default), 2 = None (view-only)
    var showKb by remember { mutableStateOf(false) }
    var showHud by remember { mutableStateOf(true) }
    var hudPanel by remember { mutableIntStateOf(0) } // 0 = none, 1 = posisi, 2 = resolusi
    var hudTick by remember { mutableIntStateOf(0) }
    var scale by remember { mutableFloatStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    var lastCfgAt by remember { mutableStateOf(0L) }

    fun saveExtPrefs(r: Int = resIdx, s: String = side, cm: Int = cursorMode) {
        Core.scope.launch { Core.store.setExtDisplayPrefs(r, s, cm) }
    }

    fun applyConfigDebounced(w: Int, h: Int, s: String, p: Boolean) {
        val now = SystemClock.uptimeMillis()
        if (now - lastCfgAt < 350L) return
        lastCfgAt = now
        Core.conn.configExtDisplay(w, h, s, p)
    }

    LaunchedEffect(Unit) {
        val saved = Core.store.extDisplayPrefs.first()
        resIdx = saved.resIdx.coerceIn(0, EXT_RES_PRESETS.lastIndex)
        side = saved.side
        cursorMode = saved.touchMode.coerceIn(0, 2)
        prefsReady = true
    }

    val landscape = isLandscape()
    val hasContent = if (isH264) hasVideoFrame else frame != null

    fun leave() {
        showKb = false
        Core.conn.stopExtDisplay()
        onExit()
    }

    BackHandler(enabled = showKb) { showKb = false }
    BackHandler(enabled = !showKb) { leave() }

    // Kembalikan orientasi & matikan monitor virtual saat keluar (system bar imersif dikelola terpusat oleh App.kt)
    DisposableEffect(ctx) {
        val act = ctx.findActivity()
        val prevOrient = act?.requestedOrientation ?: ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        onDispose {
            Core.conn.stopExtDisplay()
            act?.requestedOrientation = prevOrient
        }
    }

    LaunchedEffect(ctx, portrait) {
        ctx.findActivity()?.requestedOrientation = if (portrait) {
            ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        } else {
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        }
        scale = 1f
        offset = Offset.Zero
    }

    // Aktifkan monitor eksternal di Windows saat masuk / saat koneksi pulih (tunggu preferensi tersimpan dimuat)
    LaunchedEffect(connState, prefsReady) {
        if (prefsReady && connState is Conn.Online) {
            val r = EXT_RES_PRESETS[resIdx]
            Core.conn.startExtDisplay(r.w, r.h, side, portrait)
        }
    }

    // Jika HP sempat masuk latar / terkunci > 14 detik lalu dibuka kembali, hidupkan lagi Monitor #2 otomatis
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, ev ->
            if (ev == Lifecycle.Event.ON_RESUME && prefsReady && Core.conn.state.value is Conn.Online && !Core.conn.extDisplay.value.active) {
                val r = EXT_RES_PRESETS[resIdx]
                Core.conn.startExtDisplay(r.w, r.h, side, portrait)
            }
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    // Auto-hide HUD setelah 4.5 dtk jika tidak ada panel/keyboard terbuka
    LaunchedEffect(showHud, showKb, hudPanel, hudTick) {
        if (showHud && !showKb && hudPanel == 0) {
            delay(4500L)
            showHud = false
        }
    }

    val aspect = remember(isH264, videoSize, frame?.width, frame?.height, portrait, extInfo.width, extInfo.height) {
        val w = if (isH264) videoSize.first else (frame?.width ?: 0)
        val h = if (isH264) videoSize.second else (frame?.height ?: 0)
        val frameMatchesOrient = w > 0 && h > 0 && ((portrait && h > w) || (!portrait && w >= h))
        when {
            frameMatchesOrient -> (w.toFloat() / h.toFloat()).coerceIn(0.35f, 3.0f)
            extInfo.width > 0 && extInfo.height > 0 && ((portrait && extInfo.height > extInfo.width) || (!portrait && extInfo.width >= extInfo.height)) ->
                (extInfo.width.toFloat() / extInfo.height.toFloat()).coerceIn(0.35f, 3.0f)
            w > 0 && h > 0 -> (w.toFloat() / h.toFloat()).coerceIn(0.35f, 3.0f)
            portrait -> 9f / 20f
            else -> 20f / 9f
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black).clipToBounds()) {
        if (extInfo.err.isNotBlank()) {
            // Tampilan panduan ramah jika Driver Layar Virtual belum terpasang
            Column(
                Modifier
                    .align(Alignment.Center)
                    .widthIn(max = 420.dp)
                    .padding(24.dp)
                    .clip(RoundedCornerShape(20.dp))
                    .background(Surf)
                    .padding(22.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Icon(Icons.Default.DesktopWindows, null, tint = AccentTint, modifier = Modifier.size(38.dp))
                Text(
                    "External Display unavailable",
                    color = Ink,
                    fontSize = 17.sp,
                    fontWeight = FontWeight.Bold,
                    textAlign = TextAlign.Center,
                )
                Text(
                    extInfo.err,
                    color = Muted,
                    fontSize = 13.5.sp,
                    lineHeight = 19.sp,
                    textAlign = TextAlign.Center,
                )
                Row(
                    Modifier.fillMaxWidth().padding(top = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        Modifier
                            .weight(1f)
                            .height(44.dp)
                            .clip(RoundedCornerShape(13.dp))
                            .background(Surf2)
                            .clickable { leave() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Exit", color = Danger, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Box(
                        Modifier
                            .weight(1f)
                            .height(44.dp)
                            .clip(RoundedCornerShape(13.dp))
                            .background(Accent)
                            .clickable {
                                val r = EXT_RES_PRESETS[resIdx]
                                Core.conn.startExtDisplay(r.w, r.h, side, portrait)
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Retry", color = Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
            return@Box
        }

        // ---- Kanvas Video Monitor #2 + Gestur Sentuh Langsung / Trackpad / Zoom ----
        BoxWithConstraints(Modifier.fillMaxSize().clipToBounds(), contentAlignment = Alignment.Center) {
            val boxWpx = constraints.maxWidth.toFloat().coerceAtLeast(1f)
            val boxHpx = constraints.maxHeight.toFloat().coerceAtLeast(1f)
            val containerRatio = boxWpx / boxHpx
            val (dispWpx, dispHpx) = if (containerRatio > aspect) {
                (boxHpx * aspect) to boxHpx
            } else {
                boxWpx to (boxWpx / aspect)
            }
            val baseScaleX = dispWpx / boxWpx
            val baseScaleY = dispHpx / boxHpx
            val dispWdp = with(localDensity) { dispWpx.toDp() }
            val dispHdp = with(localDensity) { dispHpx.toDp() }

            if (isH264) {
                // Direct Hardware Composer (HWC) SurfaceView: 0 GPU TextureView copies, 16-33 ms lower
                // latency, and Surface.setFrameRate(60f) reaches SurfaceFlinger directly on LTPO panels!
                val surfHolder = remember { arrayOfNulls<Surface>(1) }
                DisposableEffect(Unit) {
                    onDispose {
                        surfHolder[0]?.let { Core.conn.detachScreenSurface(it) }
                        surfHolder[0] = null
                    }
                }
                AndroidView(
                    factory = { c ->
                        SurfaceView(c).apply {
                            layoutParams = ViewGroup.LayoutParams(
                                ViewGroup.LayoutParams.MATCH_PARENT,
                                ViewGroup.LayoutParams.MATCH_PARENT,
                            )
                            holder.addCallback(object : SurfaceHolder.Callback {
                                override fun surfaceCreated(h: SurfaceHolder) {
                                    val s = h.surface
                                    surfHolder[0] = s
                                    Core.conn.attachScreenSurface(s)
                                }
                                override fun surfaceChanged(h: SurfaceHolder, format: Int, width: Int, height: Int) {
                                    Core.conn.refreshScreenSurfaceFrameRate(h.surface)
                                }
                                override fun surfaceDestroyed(h: SurfaceHolder) {
                                    val s = surfHolder[0] ?: h.surface
                                    Core.conn.detachScreenSurface(s)
                                    surfHolder[0] = null
                                }
                            })
                        }
                    },
                    update = { sv ->
                        if (sv.scaleX != scale) sv.scaleX = scale
                        if (sv.scaleY != scale) sv.scaleY = scale
                        if (sv.translationX != offset.x) sv.translationX = offset.x
                        if (sv.translationY != offset.y) sv.translationY = offset.y
                    },
                    modifier = Modifier.size(dispWdp, dispHdp),
                )
            } else {
                val f = frame
                if (f != null) {
                    Image(
                        bitmap = f.image,
                        contentDescription = "External Display",
                        contentScale = ContentScale.FillBounds,
                        filterQuality = if (scale > 1.02f) FilterQuality.Medium else FilterQuality.Low,
                        modifier = Modifier.fillMaxSize().graphicsLayer {
                            scaleX = baseScaleX * scale
                            scaleY = baseScaleY * scale
                            translationX = offset.x
                            translationY = offset.y
                        },
                    )
                }
            }

            if (!hasContent) {
                Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        CircularProgressIndicator(color = Accent, strokeWidth = 2.5.dp, modifier = Modifier.size(28.dp))
                        Text(
                            if (connState !is Conn.Online) "Waiting for PC…"
                            else if (!extInfo.active) "Extending Windows display…"
                            else "Loading Monitor #2…",
                            color = Muted,
                            fontSize = 13.sp,
                        )
                    }
                }
            }

            // Lapisan gestur sentuh (semua mouseAbs menargetkan monitor = 1; mode None = tampilan saja, 0 input kursor PC!)
            Box(
                Modifier
                    .fillMaxSize()
                    .pointerInput(cursorMode, boxWpx, boxHpx, dispWpx, dispHpx) {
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

                        fun emitScroll(dx: Float, dy: Float, forceFlush: Boolean = false, tMs: Long = SystemClock.uptimeMillis()) {
                            val adx = abs(dx)
                            val ady = abs(dy)
                            val sx = if (ady > adx * 2.5f) 0f else dx
                            val sy = if (adx > ady * 2.5f) 0f else dy
                            if (sx != 0f || sy != 0f) {
                                pad.trackScrollVelocity(sx, sy, tMs)
                                pad.scroll(sx, sy)
                                pad.flush(force = forceFlush)
                            }
                        }

                        awaitEachGesture {
                            val first = awaitFirstDown(requireUnconsumed = true)
                            pad.cancelScrollMomentum()
                            val t0 = SystemClock.uptimeMillis()
                            val downPos = first.position
                            val isPad = cursorMode == 0
                            val isTouch = cursorMode == 1
                            val isNone = cursorMode == 2
                            val downNorm = if (isTouch) toVideoNorm(downPos) else null
                            val dragCandidate = isPad && (t0 - lastTapUp) in 1L..299L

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
                            if (isPad) pad.resetStroke()

                            try {
                                while (true) {
                                    val waitLong = isTouch && !moved && !longFired && maxPtr == 1 && downNorm != null
                                    val event = if (waitLong) {
                                        val rem = (450L - (SystemClock.uptimeMillis() - t0)).coerceAtLeast(1L)
                                        val ev = withTimeoutOrNull(rem) { awaitPointerEvent() }
                                        if (ev == null) {
                                            longFired = true
                                            hf.performHapticFeedback(HapticFeedbackType.LongPress)
                                            Core.conn.mouseAbs(downNorm!!.first, downNorm.second, "rclick", monitor = 1)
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
                                            val f0 = pressed[0]; val f1 = pressed[1]
                                            ptr0Id = f0.id; ptr1Id = f1.id
                                            val sp = (f1.position - f0.position).getDistance()
                                            val ct = Offset((f0.position.x + f1.position.x) * 0.5f, (f0.position.y + f1.position.y) * 0.5f)
                                            twoFingerInit = true; initSpan = sp; prevSpan = sp; prevCentroid = ct; sTotal = Offset.Zero
                                            event.changes.forEach { if (it.positionChanged()) it.consume() }
                                            continue
                                        }
                                        val p0 = c0.position; val p1 = c1.position
                                        val curSpan = (p1 - p0).getDistance()
                                        val curCentroid = Offset((p0.x + p1.x) * 0.5f, (p0.y + p1.y) * 0.5f)
                                        val panChange = curCentroid - prevCentroid
                                        val zoomFactor = if (prevSpan > 12f && curSpan > 12f) curSpan / prevSpan else 1f
                                        prevSpan = curSpan; prevCentroid = curCentroid; sTotal += panChange
                                        val spanDelta = abs(curSpan - initSpan)
                                        val panDist = sTotal.getDistance()

                                        if (!scrolled && !zooming) {
                                            if (isNone) {
                                                // Mode None: 2 jari hanya untuk zoom & geser tampilan lokal (tanpa scroll PC)
                                                if (panDist > slop * 0.5f || spanDelta > slop * 0.5f) {
                                                    zooming = true; moved = true
                                                }
                                            } else if (isPad && scale > 1.05f) {
                                                if (panDist > slop * 0.6f || spanDelta > slop * 0.6f) {
                                                    zooming = true; moved = true
                                                }
                                            } else {
                                                val isPinch = spanDelta > slop * 1.15f && spanDelta > panDist * 0.75f
                                                if (isPinch) {
                                                    zooming = true; moved = true
                                                } else if (panDist > slop) {
                                                    scrolled = true; moved = true
                                                    if (isTouch) {
                                                        toVideoNorm(curCentroid)?.let { (nx, ny) ->
                                                            Core.conn.mouseAbs(nx, ny, "move", monitor = 1)
                                                        }
                                                    }
                                                    emitScroll(sTotal.x * 0.5f, sTotal.y * 0.5f, forceFlush = true)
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
                                            emitScroll(panChange.x, panChange.y, forceFlush = false)
                                        }
                                        event.changes.forEach { if (it.positionChanged()) it.consume() }
                                    } else {
                                        twoFingerInit = false; ptr0Id = null; ptr1Id = null
                                        if (cnt == 1 && maxPtr == 1) {
                                            val p = pressed[0]
                                            val d = p.positionChange()
                                            total += d
                                            if (isNone) {
                                                val canPan = (dispWpx * scale > boxWpx + 2f) || (dispHpx * scale > boxHpx + 2f)
                                                if (!moved && total.getDistance() > slop) moved = true
                                                if (moved && canPan && d != Offset.Zero) {
                                                    offset = clampOffset(offset + d, scale)
                                                }
                                                if (p.positionChanged()) p.consume()
                                            } else if (isPad) {
                                                if (!moved && total.getDistance() > moveSlop) {
                                                    moved = true
                                                    if (dragCandidate) { padDragging = true; pad.down("left") }
                                                    pad.move(total.x * 0.5f, total.y * 0.5f)
                                                    pad.flush(force = true)
                                                } else if (moved && (d.x != 0f || d.y != 0f)) {
                                                    pad.move(d.x, d.y)
                                                    pad.flush(force = false)
                                                }
                                                if (p.positionChanged()) p.consume()
                                            } else if (!longFired) {
                                                val canPan = (dispWpx * scale > boxWpx + 2f) || (dispHpx * scale > boxHpx + 2f)
                                                if (!moved && total.getDistance() > slop) {
                                                    moved = true
                                                    if (!canPan && downNorm != null) {
                                                        absDragging = true
                                                        Core.conn.mouseAbs(downNorm.first, downNorm.second, "down", monitor = 1)
                                                    }
                                                }
                                                if (moved) {
                                                    if (canPan && !absDragging && d != Offset.Zero) {
                                                        offset = clampOffset(offset + d, scale)
                                                    } else if (absDragging) {
                                                        val norm = toVideoNorm(p.position)
                                                        if (norm != null) {
                                                            lastAbsNorm = norm
                                                            val now = SystemClock.uptimeMillis()
                                                            if (now - lastAbsSendAt >= 16L) {
                                                                lastAbsSendAt = now
                                                                Core.conn.mouseAbs(norm.first, norm.second, "move", monitor = 1)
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
                                val doFling = scrolled && !zooming && !padDragging && !absDragging
                                if (scrolled || isPad) { pad.flush(force = true); pad.resetStroke() }
                                if (padDragging) pad.up("left")
                                if (absDragging) {
                                    val end = lastAbsNorm ?: downNorm
                                    if (end != null) Core.conn.mouseAbs(end.first, end.second, "up", monitor = 1)
                                    else pad.up("left")
                                }
                                if (doFling) {
                                    pad.startScrollMomentum(scrollScope)
                                }
                            }

                            if (scale < 1.03f) { scale = 1f; offset = clampOffset(offset, 1f) }
                            val dur = SystemClock.uptimeMillis() - t0
                            when {
                                maxPtr >= 3 && !moved && dur < 340L -> {
                                    val next = !showHud; showHud = next; hudPanel = 0; if (next) hudTick++
                                }
                                !isNone && maxPtr == 2 && !moved && !scrolled && !zooming && dur < 300L -> {
                                    pad.click("right")
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                }
                                maxPtr == 1 && !moved && !padDragging && !absDragging && !longFired && dur < 280L -> {
                                    if (hudPanel != 0) {
                                        hudPanel = 0
                                    } else if (isNone) {
                                        val next = !showHud; showHud = next; hudPanel = 0; if (next) hudTick++
                                    } else if (isPad) {
                                        pad.click("left")
                                        lastTapUp = SystemClock.uptimeMillis()
                                    } else if (downNorm != null) {
                                        Core.conn.mouseAbs(downNorm.first, downNorm.second, "click", monitor = 1)
                                        hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    } else {
                                        val next = !showHud; showHud = next; if (next) hudTick++
                                    }
                                }
                            }
                        }
                    },
            )

            // Tombol sudut mungil saat HUD tersembunyi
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
                    Icon(Icons.Default.Tune, "External display controls", tint = Ink, modifier = Modifier.size(18.dp))
                }
            }

            // HUD Kontrol Mengambang di Pojok Kanan Atas + Popover Posisi/Resolusi
            AnimatedVisibility(
                visible = showHud,
                enter = fadeIn(),
                exit = fadeOut(),
                modifier = Modifier
                    .align(Alignment.TopEnd)
                    .windowInsetsPadding(WindowInsets.displayCutout)
                    .padding(12.dp),
            ) {
                val pillH = if (landscape) 40.dp else 36.dp
                val pillFs = if (landscape) 13.sp else 12.sp
                val pillPad = if (landscape) 10.dp else 8.dp
                val pillRad = 12.dp

                Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Row(
                        Modifier
                            .clip(RoundedCornerShape(22.dp))
                            .background(Surf.copy(alpha = 0.94f))
                            .horizontalScroll(rememberScrollState())
                            .padding(horizontal = 5.dp, vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        // Mode Kontrol Kursor: Pad -> Touch -> None
                        val modeLabel = when (cursorMode) {
                            1 -> "Touch"
                            2 -> "None"
                            else -> "Pad"
                        }
                        Row(
                            Modifier
                                .height(pillH)
                                .clip(RoundedCornerShape(pillRad))
                                .background(if (cursorMode == 1) Accent else Surf2)
                                .clickable {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    val next = (cursorMode + 1) % 3
                                    cursorMode = next
                                    if (next == 2) pad.cancelScrollMomentum()
                                    hudPanel = 0
                                    hudTick++
                                    saveExtPrefs(cm = next)
                                    Core.toasts.tryEmit(
                                        when (next) {
                                            1 -> "Direct Touch Mode"
                                            2 -> "Cursor Control: None"
                                            else -> "Trackpad Mode"
                                        },
                                    )
                                }
                                .padding(horizontal = pillPad),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                if (cursorMode == 2) Icons.Default.Block else Icons.Default.TouchApp,
                                null,
                                tint = if (cursorMode == 2) Muted else Ink,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                modeLabel,
                                color = if (cursorMode == 2) Muted else Ink,
                                fontSize = pillFs,
                                fontWeight = FontWeight.SemiBold,
                            )
                        }

                        // Keyboard
                        Box(
                            Modifier
                                .size(pillH)
                                .clip(RoundedCornerShape(pillRad))
                                .background(if (showKb) Accent else Surf2)
                                .clickable {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    showKb = !showKb
                                    hudPanel = 0
                                    hudTick++
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.Default.Keyboard, "Keyboard", tint = Ink, modifier = Modifier.size(17.dp))
                        }

                        // Posisi monitor
                        Row(
                            Modifier
                                .height(pillH)
                                .clip(RoundedCornerShape(pillRad))
                                .background(if (hudPanel == 1) Accent else Surf2)
                                .clickable {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    hudPanel = if (hudPanel == 1) 0 else 1
                                    hudTick++
                                }
                                .padding(horizontal = pillPad),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(Icons.Default.OpenWith, "Position", tint = Ink, modifier = Modifier.size(15.dp))
                            if (landscape) {
                                Text(
                                    EXT_SIDES.firstOrNull { it.first == side }?.second ?: "Right",
                                    color = Ink,
                                    fontSize = pillFs,
                                    fontWeight = FontWeight.SemiBold,
                                )
                            }
                        }

                        // Resolusi
                        Row(
                            Modifier
                                .height(pillH)
                                .clip(RoundedCornerShape(pillRad))
                                .background(if (hudPanel == 2) Accent else Surf2)
                                .clickable {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    hudPanel = if (hudPanel == 2) 0 else 2
                                    hudTick++
                                }
                                .padding(horizontal = pillPad),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(Icons.Default.AspectRatio, "Resolution", tint = Ink, modifier = Modifier.size(15.dp))
                            if (landscape) {
                                Text(EXT_RES_PRESETS[resIdx].label, color = Ink, fontSize = pillFs, fontWeight = FontWeight.SemiBold)
                            }
                        }

                        // Putar (Landscape <-> Portrait di HP & Windows Monitor #2!)
                        Box(
                            Modifier
                                .size(pillH)
                                .clip(RoundedCornerShape(pillRad))
                                .background(if (portrait) Accent else Surf2)
                                .clickable {
                                    val now = SystemClock.uptimeMillis()
                                    if (now - lastCfgAt < 350L) return@clickable
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    val nextPort = !portrait
                                    portrait = nextPort
                                    hudPanel = 0
                                    hudTick++
                                    val r = EXT_RES_PRESETS[resIdx]
                                    applyConfigDebounced(r.w, r.h, side, nextPort)
                                },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.Default.ScreenRotation, "Rotate display", tint = Ink, modifier = Modifier.size(17.dp))
                        }

                        if (scale > 1.02f) {
                            Row(
                                Modifier
                                    .height(pillH)
                                    .clip(RoundedCornerShape(pillRad))
                                    .background(Surf2)
                                    .clickable { scale = 1f; offset = Offset.Zero; hudTick++ }
                                    .padding(horizontal = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(3.dp),
                            ) {
                                Icon(Icons.Default.Refresh, "Reset zoom", tint = Ink, modifier = Modifier.size(14.dp))
                                Text("${"%.1f".format(scale)}×", color = Ink, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                        }

                        // Keluar
                        Box(
                            Modifier
                                .height(pillH)
                                .clip(RoundedCornerShape(pillRad))
                                .background(Surf2)
                                .clickable {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    leave()
                                }
                                .padding(horizontal = 12.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("Exit", color = Danger, fontSize = pillFs, fontWeight = FontWeight.SemiBold)
                        }
                    }

                    // Sub-bar Posisi (Kanan / Kiri / Atas / Bawah laptop)
                    if (hudPanel == 1) {
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(16.dp))
                                .background(Surf.copy(alpha = 0.96f))
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text("Position:", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(end = 2.dp))
                            EXT_SIDES.forEach { (key, lbl) ->
                                val sel = side == key
                                Box(
                                    Modifier
                                        .height(34.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(if (sel) Accent else Surf2)
                                        .clickable {
                                            hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            side = key
                                            hudPanel = 0
                                            hudTick++
                                            saveExtPrefs(s = key)
                                            val r = EXT_RES_PRESETS[resIdx]
                                            applyConfigDebounced(r.w, r.h, key, portrait)
                                        }
                                        .padding(horizontal = 11.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(lbl, color = Ink, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }

                    // Sub-bar Resolusi
                    if (hudPanel == 2) {
                        Row(
                            Modifier
                                .clip(RoundedCornerShape(16.dp))
                                .background(Surf.copy(alpha = 0.96f))
                                .horizontalScroll(rememberScrollState())
                                .padding(horizontal = 8.dp, vertical = 6.dp),
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            EXT_RES_PRESETS.forEachIndexed { idx, preset ->
                                val sel = resIdx == idx
                                Box(
                                    Modifier
                                        .height(34.dp)
                                        .clip(RoundedCornerShape(10.dp))
                                        .background(if (sel) Accent else Surf2)
                                        .clickable {
                                            hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            resIdx = idx
                                            scale = 1f
                                            offset = Offset.Zero
                                            hudPanel = 0
                                            hudTick++
                                            saveExtPrefs(r = idx)
                                            applyConfigDebounced(preset.w, preset.h, side, portrait)
                                        }
                                        .padding(horizontal = 11.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(preset.label, color = Ink, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                                }
                            }
                        }
                    }
                }
            }

            // Dock Keyboard mengambang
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

            // Badge status saat menyambung ulang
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
                    )
                }
            }
        }
    }
}
