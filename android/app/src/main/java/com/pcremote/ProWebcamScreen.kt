package com.pcremote

import android.Manifest
import android.content.pm.PackageManager
import android.util.Size
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.Flip
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.Warning
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * Halaman Pro Webcam 1080p (v26.3):
 * - Mengubah kamera utama / depan HP menjadi Windows 11 Virtual Camera ("AllDeck Pro Webcam") di Zoom, Discord, OBS, Chrome, Teams.
 * - Menggunakan CameraX Preview + ImageAnalysis (1080p/720p) -> Hardware H.264 MediaCodec (fallback JPEG otomatis) lewat webcam.sub.
 * - Dilengkapi Tap-to-Focus, Pinch-to-Zoom, Flash/Torch, Mirror, Flip Kamera, Quick Wireless Mic toggle, & OLED Screen Dimmer.
 */
@Composable
fun ProWebcamScreen(onExit: () -> Unit) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val hf = LocalHapticFeedback.current
    val landscape = isLandscape()

    val st by Core.conn.state.collectAsStateWithLifecycle()
    val drivers by Core.conn.drivers.collectAsStateWithLifecycle()
    val wcActive by Core.conn.webcamActive.collectAsStateWithLifecycle()
    val wcConnected by Core.conn.webcamConnected.collectAsStateWithLifecycle()
    val wcFps by Core.conn.webcamFps.collectAsStateWithLifecycle()
    val wcCodec by Core.conn.webcamCodec.collectAsStateWithLifecycle()
    val wcStatus by Core.conn.webcamStatus.collectAsStateWithLifecycle()
    val micActive by Core.conn.phoneMicActive.collectAsStateWithLifecycle()
    val micMuted by Core.conn.phoneMicMuted.collectAsStateWithLifecycle()
    val prefs by Core.store.webcamPrefs.collectAsStateWithLifecycle(initialValue = WebcamPrefs())

    val online = st is Conn.Online
    var hasCamPerm by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED,
        )
    }
    var oledDimmed by remember { mutableStateOf(false) }
    var torchOn by remember { mutableStateOf(false) }
    var hasFlash by remember { mutableStateOf(false) }
    var zoomRatio by remember { mutableFloatStateOf(1f) }
    var minZoom by remember { mutableFloatStateOf(1f) }
    var maxZoom by remember { mutableFloatStateOf(4f) }
    var focusPoint by remember { mutableStateOf<Offset?>(null) }

    var camera by remember { mutableStateOf<Camera?>(null) }
    var previewView by remember { mutableStateOf<PreviewView?>(null) }
    val analyzerExec = remember {
        Executors.newSingleThreadExecutor { r ->
            Thread(r, "alldeck-cam-enc").apply { isDaemon = true }
        }
    }
    val latestMirror = rememberUpdatedState(prefs.mirror)

    fun exitClean() {
        Core.conn.setWebcamStream(false)
        onExit()
    }

    BackHandler {
        if (oledDimmed) oledDimmed = false else exitClean()
    }

    val camPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasCamPerm = granted
        if (!granted) Core.toasts.tryEmit("Camera permission is required")
    }

    val micPermLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted && online) {
            Core.conn.setPhoneMic(true, initialMuted = false)
            Core.toasts.tryEmit("Wireless Mic enabled")
        } else if (!granted) {
            Core.toasts.tryEmit("Microphone permission is required")
        }
    }

    LaunchedEffect(Unit) {
        if (online) Core.conn.requestDriversStatus()
        if (!hasCamPerm) camPermLauncher.launch(Manifest.permission.CAMERA)
    }

    LaunchedEffect(focusPoint) {
        if (focusPoint != null) {
            delay(850L)
            focusPoint = null
        }
    }

    // Rebind CameraX setiap kali izin, kamera depan/belakang, atau resolusi 1080p/720p berubah
    DisposableEffect(hasCamPerm, previewView, prefs.frontCamera, prefs.use1080p) {
        val pv = previewView
        if (!hasCamPerm || pv == null) {
            onDispose { }
        } else {
            var disposed = false
            var boundProvider: ProcessCameraProvider? = null
            val future = ProcessCameraProvider.getInstance(ctx)
            val mainExec = ContextCompat.getMainExecutor(ctx)
            future.addListener({
                if (disposed) return@addListener
                runCatching {
                    val provider = future.get()
                    if (disposed) return@runCatching
                    boundProvider = provider
                    val targetSize = if (prefs.use1080p) Size(1920, 1080) else Size(1280, 720)
                    val resSel = ResolutionSelector.Builder()
                        .setAspectRatioStrategy(AspectRatioStrategy.RATIO_16_9_FALLBACK_AUTO_STRATEGY)
                        .setResolutionStrategy(
                            ResolutionStrategy(targetSize, ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER),
                        )
                        .build()

                    val preview = Preview.Builder()
                        .setResolutionSelector(resSel)
                        .build()
                        .also { it.surfaceProvider = pv.surfaceProvider }

                    val analysis = ImageAnalysis.Builder()
                        .setResolutionSelector(resSel)
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_YUV_420_888)
                        .build()
                        .also { ia ->
                            ia.setAnalyzer(analyzerExec) { img ->
                                try {
                                    Core.conn.submitWebcamFrame(img, mirror = latestMirror.value)
                                } finally {
                                    img.close()
                                }
                            }
                        }

                    val selector = if (prefs.frontCamera) {
                        CameraSelector.DEFAULT_FRONT_CAMERA
                    } else {
                        CameraSelector.DEFAULT_BACK_CAMERA
                    }

                    provider.unbindAll()
                    val cam = provider.bindToLifecycle(lifecycleOwner, selector, preview, analysis)
                    camera = cam
                    hasFlash = !prefs.frontCamera && cam.cameraInfo.hasFlashUnit()
                    if (!hasFlash) torchOn = false
                    runCatching { cam.cameraControl.enableTorch(torchOn && hasFlash) }
                    val zs = cam.cameraInfo.zoomState.value
                    minZoom = zs?.minZoomRatio ?: 1f
                    maxZoom = (zs?.maxZoomRatio ?: 4f).coerceAtMost(8f)
                    zoomRatio = 1f.coerceIn(minZoom, maxZoom)
                    runCatching { cam.cameraControl.setZoomRatio(zoomRatio) }
                    if (Core.conn.webcamActive.value) Core.conn.requestWebcamKeyFrame()
                }.onFailure {
                    Core.toasts.tryEmit("Camera failed to open")
                }
            }, mainExec)

            onDispose {
                disposed = true
                runCatching { camera?.cameraControl?.enableTorch(false) }
                runCatching { boundProvider?.unbindAll() }
                camera = null
            }
        }
    }

    // Pastikan kamera virtual & encoder selalu berhenti bersih saat layar ditutup
    DisposableEffect(Unit) {
        onDispose {
            Core.conn.setWebcamStream(false)
            runCatching { analyzerExec.shutdownNow() }
        }
    }

    fun toggleWebcam() {
        hf.performHapticFeedback(HapticFeedbackType.LongPress)
        if (wcActive) {
            Core.conn.setWebcamStream(false)
            oledDimmed = false
            return
        }
        if (!online) {
            Core.toasts.tryEmit("Not connected to PC")
            return
        }
        if (!hasCamPerm) {
            camPermLauncher.launch(Manifest.permission.CAMERA)
            return
        }
        if (drivers.loaded && !drivers.vcam) {
            Core.toasts.tryEmit("Register Pro Webcam via Extra Drivers in AllDeck on Windows 11")
            return
        }
        val w = if (prefs.use1080p) 1920 else 1280
        val h = if (prefs.use1080p) 1080 else 720
        Core.conn.setWebcamStream(true, w, h)
    }

    fun toggleMicQuick() {
        hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        if (!online) {
            Core.toasts.tryEmit("Not connected to PC")
            return
        }
        if (micActive) {
            Core.conn.setPhoneMicMuted(!micMuted)
            return
        }
        if (drivers.loaded && !drivers.vbcable) {
            Core.toasts.tryEmit("Install Extra Drivers (VB-CABLE) in AllDeck on PC first")
            return
        }
        val granted = ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        if (granted) {
            Core.conn.setPhoneMic(true, initialMuted = false)
            Core.toasts.tryEmit("Wireless Mic enabled")
        } else {
            micPermLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    val statusDotColor by animateColorAsState(
        targetValue = when {
            !online -> Danger
            wcActive && wcConnected -> Good
            wcActive -> Warn
            drivers.loaded && !drivers.vcam -> Warn
            else -> Line
        },
        animationSpec = tween(160),
        label = "wcStatusDot",
    )
    val statusLabel = when {
        !online -> "Offline"
        wcActive && wcConnected -> buildString {
            append("LIVE")
            if (wcFps > 0) append(" · ${wcFps}fps")
            if (wcCodec.isNotBlank()) append(" · $wcCodec")
        }
        wcActive -> "Connecting…"
        drivers.loaded && !drivers.vcam -> "Setup Needed"
        else -> if (prefs.use1080p) "1080p Ready" else "720p Ready"
    }

    val controlsPanel: @Composable (Modifier) -> Unit = { mod ->
        Column(
            modifier = mod,
            verticalArrangement = Arrangement.spacedBy(if (landscape) 10.dp else 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            if (online && drivers.loaded && !drivers.vcam) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Surf)
                        .border(1.dp, Warn.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 9.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Default.Warning, null, tint = Warn, modifier = Modifier.size(18.dp))
                    Text(
                        "Requires Windows 11 · Click Extra Drivers in AllDeck on PC.",
                        color = Muted,
                        fontSize = 11.5.sp,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            } else if (!wcActive && wcStatus.err.isNotBlank()) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(Surf)
                        .border(1.dp, Danger.copy(alpha = 0.45f), RoundedCornerShape(12.dp))
                        .padding(horizontal = 12.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Icon(Icons.Default.Warning, null, tint = Danger, modifier = Modifier.size(16.dp))
                    Text(wcStatus.err, color = Danger, fontSize = 11.5.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }

            // Zoom presets + Resolution + Tools row
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val zoomPresets = remember(minZoom, maxZoom) {
                    buildList {
                        if (minZoom <= 0.72f) add(0.6f)
                        add(1.0f)
                        if (maxZoom >= 2.0f) add(2.0f)
                    }
                }
                zoomPresets.forEach { z ->
                    val sel = kotlin.math.abs(zoomRatio - z) < 0.15f
                    val lbl = if (z < 1f) "0.6×" else "${z.toInt()}×"
                    Box(
                        Modifier
                            .height(32.dp)
                            .clip(CircleShape)
                            .background(if (sel) Accent else Surf)
                            .clickable {
                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                val target = z.coerceIn(minZoom, maxZoom)
                                zoomRatio = target
                                runCatching { camera?.cameraControl?.setZoomRatio(target) }
                            }
                            .padding(horizontal = 11.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(lbl, color = if (sel) Ink else ChipText, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
                Box(
                    Modifier
                        .height(32.dp)
                        .clip(CircleShape)
                        .background(Surf)
                        .border(1.dp, Line, CircleShape)
                        .clickable {
                            hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            val next1080 = !prefs.use1080p
                            scope.launch { Core.store.setWebcamPrefs(next1080, prefs.frontCamera, prefs.mirror) }
                        }
                        .padding(horizontal = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (prefs.use1080p) "1080p" else "720p",
                        color = Ink,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }

            // Camera tools row: Flip, Mirror, Torch, Quick Mic
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                V2IconCircleBtn(
                    icon = Icons.Default.Cameraswitch,
                    contentDescription = "Switch camera",
                    onClick = {
                        scope.launch { Core.store.setWebcamPrefs(prefs.use1080p, !prefs.frontCamera, prefs.mirror) }
                    },
                    size = 44.dp,
                    iconSize = 21.dp,
                )
                V2IconCircleBtn(
                    icon = Icons.Default.Flip,
                    contentDescription = "Mirror",
                    onClick = {
                        scope.launch { Core.store.setWebcamPrefs(prefs.use1080p, prefs.frontCamera, !prefs.mirror) }
                    },
                    size = 44.dp,
                    iconSize = 21.dp,
                    active = prefs.mirror,
                )
                if (hasFlash) {
                    V2IconCircleBtn(
                        icon = if (torchOn) Icons.Default.FlashOn else Icons.Default.FlashOff,
                        contentDescription = "Flash",
                        onClick = {
                            val next = !torchOn
                            torchOn = next
                            runCatching { camera?.cameraControl?.enableTorch(next) }
                        },
                        size = 44.dp,
                        iconSize = 21.dp,
                        active = torchOn,
                    )
                }
                V2IconCircleBtn(
                    icon = if (micActive && micMuted) Icons.Default.MicOff else Icons.Default.Mic,
                    contentDescription = "Wireless Mic",
                    onClick = { toggleMicQuick() },
                    size = 44.dp,
                    iconSize = 21.dp,
                    active = micActive && !micMuted,
                    tint = if (micActive && micMuted) Warn else Ink,
                )
            }

            // Primary Start / Stop CTA
            val (ctaInt, ctaScale) = rememberPressInteraction(0.96f)
            val ctaBg by animateColorAsState(
                targetValue = if (wcActive) DangerFill else Accent,
                animationSpec = tween(160),
                label = "wcCtaBg",
            )
            Row(
                Modifier
                    .fillMaxWidth()
                    .scaleLayer(ctaScale)
                    .height(50.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(ctaBg)
                    .clickable(interactionSource = ctaInt, indication = LocalIndication.current) {
                        toggleWebcam()
                    },
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    if (wcActive) Icons.Default.Stop else Icons.Default.Videocam,
                    null,
                    tint = Ink,
                    modifier = Modifier.size(21.dp),
                )
                Text(
                    if (wcActive) "Stop Webcam" else "Start Webcam",
                    color = Ink,
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }
    }

    val viewfinderBox: @Composable (Modifier) -> Unit = { mod ->
        Box(
            modifier = mod
                .clip(RoundedCornerShape(18.dp))
                .background(Color(0xFF0A0A0C))
                .pointerInput(camera, previewView) {
                    detectTapGestures { offset ->
                        val cam = camera ?: return@detectTapGestures
                        val pv = previewView ?: return@detectTapGestures
                        focusPoint = offset
                        runCatching {
                            val pt = pv.meteringPointFactory.createPoint(offset.x, offset.y)
                            val act = FocusMeteringAction.Builder(pt)
                                .setAutoCancelDuration(3, TimeUnit.SECONDS)
                                .build()
                            cam.cameraControl.startFocusAndMetering(act)
                        }
                    }
                }
                .pointerInput(camera, minZoom, maxZoom) {
                    detectTransformGestures { _, _, zoomChange, _ ->
                        val cam = camera ?: return@detectTransformGestures
                        if (zoomChange != 1f) {
                            val next = (zoomRatio * zoomChange).coerceIn(minZoom, maxZoom)
                            zoomRatio = next
                            runCatching { cam.cameraControl.setZoomRatio(next) }
                        }
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            if (hasCamPerm) {
                AndroidView(
                    factory = { c ->
                        PreviewView(c).apply {
                            scaleType = PreviewView.ScaleType.FIT_CENTER
                            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                            previewView = this
                        }
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(24.dp),
                ) {
                    Icon(Icons.Default.Videocam, null, tint = Muted, modifier = Modifier.size(40.dp))
                    Text("Camera permission required", color = Muted, fontSize = 14.sp)
                    Box(
                        Modifier
                            .height(38.dp)
                            .clip(CircleShape)
                            .background(Accent)
                            .clickable { camPermLauncher.launch(Manifest.permission.CAMERA) }
                            .padding(horizontal = 18.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Allow Camera", color = Ink, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }

            // Animated tap-to-focus reticle
            focusPoint?.let { pt ->
                Canvas(Modifier.fillMaxSize()) {
                    drawCircle(
                        color = AccentTint,
                        radius = 28.dp.toPx(),
                        center = pt,
                        style = Stroke(width = 2.dp.toPx()),
                    )
                }
            }

            // Zoom badge when zoomed
            if (kotlin.math.abs(zoomRatio - 1f) >= 0.08f) {
                Box(
                    Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 10.dp)
                        .clip(CircleShape)
                        .background(Color(0xB8000000))
                        .padding(horizontal = 10.dp, vertical = 4.dp),
                ) {
                    Text(
                        "${"%.1f".format(zoomRatio)}×",
                        color = Ink,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
            }
        }
    }

    Box(Modifier.fillMaxSize().background(Bg)) {
        Column(
            Modifier
                .fillMaxSize()
                .windowInsetsPadding(WindowInsets.safeDrawing),
        ) {
            // Header bar
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = if (landscape) 8.dp else 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                V2IconCircleBtn(
                    icon = Icons.Default.ArrowBack,
                    contentDescription = "Back",
                    onClick = { exitClean() },
                    size = 40.dp,
                    iconSize = 20.dp,
                )
                Text(
                    "Pro Webcam",
                    color = Ink,
                    fontSize = if (landscape) 18.sp else 20.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Row(
                    Modifier
                        .height(30.dp)
                        .clip(CircleShape)
                        .background(Surf)
                        .padding(horizontal = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Box(Modifier.size(7.dp).clip(CircleShape).background(statusDotColor))
                    Text(
                        statusLabel,
                        color = if (wcActive && wcConnected) Ink else Muted,
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                    )
                }
                if (wcActive) {
                    V2IconCircleBtn(
                        icon = Icons.Default.DarkMode,
                        contentDescription = "Dim OLED screen",
                        onClick = { oledDimmed = true },
                        size = 38.dp,
                        iconSize = 19.dp,
                    )
                }
            }

            if (landscape) {
                Row(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 12.dp),
                    horizontalArrangement = Arrangement.spacedBy(14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    viewfinderBox(Modifier.weight(0.60f).fillMaxHeight())
                    controlsPanel(Modifier.weight(0.40f))
                }
            } else {
                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(14.dp),
                ) {
                    viewfinderBox(Modifier.weight(1f).fillMaxWidth())
                    controlsPanel(Modifier.fillMaxWidth())
                }
            }
        }

        // OLED Battery Saver pure-black overlay (keeps CameraX alive while saving screen power & preventing burn-in)
        AnimatedVisibility(
            visible = oledDimmed && wcActive,
            enter = fadeIn(tween(200)),
            exit = fadeOut(tween(150)),
        ) {
            Box(
                Modifier
                    .fillMaxSize()
                    .background(Color.Black)
                    .pointerInput(Unit) {
                        detectTapGestures(onDoubleTap = { oledDimmed = false })
                    },
                contentAlignment = Alignment.Center,
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(Good.copy(alpha = 0.65f)))
                        Text(
                            "Pro Webcam Live",
                            color = Muted.copy(alpha = 0.7f),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                        )
                    }
                    Text(
                        "Double-tap to wake preview",
                        color = Muted.copy(alpha = 0.42f),
                        fontSize = 12.sp,
                    )
                }
            }
        }
    }
}
