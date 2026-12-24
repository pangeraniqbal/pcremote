package com.pcremote

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.Cameraswitch
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DocumentScanner
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.RotateRight
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.max

private const val SNAP_MAX_SIDE = 1920

private fun compressAndNormalizeBitmap(src: Bitmap, rotationDeg: Int, maxSide: Int = SNAP_MAX_SIDE, quality: Int = 88): ByteArray {
    var cur = src
    var owned = false
    try {
        val w = cur.width
        val h = cur.height
        val longest = max(w, h)
        val scale = if (longest > maxSide) maxSide.toFloat() / longest.toFloat() else 1f
        val needTransform = rotationDeg % 360 != 0 || scale < 0.999f
        if (needTransform) {
            val m = Matrix()
            if (scale < 0.999f) m.postScale(scale, scale)
            if (rotationDeg % 360 != 0) m.postRotate(rotationDeg.toFloat())
            val transformed = Bitmap.createBitmap(cur, 0, 0, w, h, m, true)
            if (transformed !== cur) {
                cur = transformed
                owned = true
            }
        }
        val out = ByteArrayOutputStream()
        cur.compress(Bitmap.CompressFormat.JPEG, quality, out)
        if (out.size() > 4_500_000 && quality > 75) {
            out.reset()
            cur.compress(Bitmap.CompressFormat.JPEG, 75, out)
        }
        return out.toByteArray()
    } finally {
        if (owned) runCatching { cur.recycle() }
    }
}

private fun decodeSampledBytes(raw: ByteArray, maxSide: Int = SNAP_MAX_SIDE): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeByteArray(raw, 0, raw.size, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (max(bounds.outWidth / sample, bounds.outHeight / sample) > maxSide * 2) sample *= 2
    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    return BitmapFactory.decodeByteArray(raw, 0, raw.size, opts)
}

internal fun prepareImageProxyToJpeg(image: ImageProxy): ByteArray? {
    val rot = image.imageInfo.rotationDegrees
    val buf = image.planes.firstOrNull()?.buffer ?: return null
    val raw = ByteArray(buf.remaining())
    buf.get(raw)
    val bmp = decodeSampledBytes(raw, SNAP_MAX_SIDE) ?: return null
    return try {
        compressAndNormalizeBitmap(bmp, rot, SNAP_MAX_SIDE, 88)
    } finally {
        runCatching { bmp.recycle() }
    }
}

internal fun prepareUriToSnapJpeg(ctx: Context, uri: Uri, maxSide: Int = SNAP_MAX_SIDE): ByteArray? = runCatching {
    val rot = ctx.contentResolver.openInputStream(uri)?.use { ins ->
        val exif = ExifInterface(ins)
        when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90
            ExifInterface.ORIENTATION_ROTATE_180 -> 180
            ExifInterface.ORIENTATION_ROTATE_270 -> 270
            else -> 0
        }
    } ?: 0

    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (max(bounds.outWidth / sample, bounds.outHeight / sample) > maxSide * 2) sample *= 2

    val opts = BitmapFactory.Options().apply { inSampleSize = sample }
    val bmp = ctx.contentResolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, opts) }
        ?: return null
    try {
        compressAndNormalizeBitmap(bmp, rot, maxSide, 88)
    } finally {
        runCatching { bmp.recycle() }
    }
}.getOrNull()

internal fun rotateJpeg90(jpeg: ByteArray): ByteArray? = runCatching {
    val bmp = BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size) ?: return null
    try {
        compressAndNormalizeBitmap(bmp, 90, SNAP_MAX_SIDE, 90)
    } finally {
        runCatching { bmp.recycle() }
    }
}.getOrNull()

internal fun decodePreviewImageBitmap(jpeg: ByteArray, maxSide: Int = 1280): ImageBitmap? = runCatching {
    decodeSampledBytes(jpeg, maxSide)?.asImageBitmap()
}.getOrNull()

internal fun saveJpegToPictures(ctx: Context, jpeg: ByteArray, fileName: String): Uri? = runCatching {
    val cv = ContentValues().apply {
        put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
        put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            put(MediaStore.Images.Media.RELATIVE_PATH, Environment.DIRECTORY_PICTURES + "/AllDeck")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
    }
    val cr = ctx.contentResolver
    val uri = cr.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv) ?: return null
    cr.openOutputStream(uri)?.use { it.write(jpeg); it.flush() }
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
        cv.clear()
        cv.put(MediaStore.Images.Media.IS_PENDING, 0)
        cr.update(uri, cv, null, null)
    }
    uri
}.getOrNull()

/**
 * Instant "Snap-to-PC" Scanner (v26.0):
 * - Jepret foto dokumen / catatan / whiteboard (atau pilih dari Galeri) -> langsung Paste Image (Ctrl+V),
 *   Windows 11 Native Offline OCR Text (Ctrl+V), atau Save & Open di PC dalam 1 ketuk.
 */
@Composable
fun SnapScannerScreen(onExit: () -> Unit) {
    val ctx = LocalContext.current
    val hf = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    val connState by Core.conn.state.collectAsStateWithLifecycle()
    val online = connState is Conn.Online

    var hasPerm by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED,
        )
    }
    var permAsked by remember { mutableStateOf(false) }

    var capturedJpeg by remember { mutableStateOf<ByteArray?>(null) }
    var previewBmp by remember { mutableStateOf<ImageBitmap?>(null) }
    var autoPaste by remember { mutableStateOf(true) }
    var busyLabel by remember { mutableStateOf<String?>(null) }
    var ocrResultText by remember { mutableStateOf<String?>(null) }
    var errMsg by remember { mutableStateOf<String?>(null) }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasPerm = granted
        permAsked = true
    }

    val galleryLauncher = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            busyLabel = "Preparing image…"
            errMsg = null
            val bytes = withContext(Dispatchers.IO) { prepareUriToSnapJpeg(ctx, uri) }
            val bmp = if (bytes != null) withContext(Dispatchers.Default) { decodePreviewImageBitmap(bytes) } else null
            busyLabel = null
            if (bytes != null && bmp != null) {
                capturedJpeg = bytes
                previewBmp = bmp
                ocrResultText = null
            } else {
                errMsg = "Could not load selected image"
            }
        }
    }

    LaunchedEffect(Unit) {
        if (!hasPerm) permLauncher.launch(Manifest.permission.CAMERA)
    }

    fun resetToCamera() {
        capturedJpeg = null
        previewBmp = null
        ocrResultText = null
        errMsg = null
    }

    BackHandler {
        when {
            busyLabel != null -> {}
            ocrResultText != null -> ocrResultText = null
            capturedJpeg != null -> resetToCamera()
            else -> onExit()
        }
    }

    fun sendToPc(action: String) {
        val bytes = capturedJpeg ?: return
        if (!online) {
            errMsg = "Not connected to PC"
            return
        }
        scope.launch {
            errMsg = null
            busyLabel = when (action) {
                "ocr" -> "Extracting text on PC…"
                "save_open" -> "Saving to PC…"
                else -> if (autoPaste) "Pasting image to PC…" else "Copying image to PC…"
            }
            val res = withContext(Dispatchers.IO) { Core.conn.sendSnap(bytes, action, autoPaste) }
            busyLabel = null
            if (!res.ok) {
                errMsg = res.err.ifBlank { "Action failed on PC" }
                return@launch
            }
            hf.performHapticFeedback(HapticFeedbackType.LongPress)
            when (action) {
                "ocr" -> {
                    ocrResultText = res.text
                    Core.toasts.tryEmit(if (autoPaste) "OCR text pasted on PC" else "OCR text copied to PC")
                }
                "save_open" -> {
                    Core.toasts.tryEmit("Saved & opened on PC")
                    resetToCamera()
                }
                else -> {
                    Core.toasts.tryEmit(if (autoPaste) "Image pasted on PC" else "Image copied to PC")
                    resetToCamera()
                }
            }
        }
    }

    Box(Modifier.fillMaxSize().background(Bg)) {
        val ocrText = ocrResultText
        val curBmp = previewBmp
        val curBytes = capturedJpeg

        when {
            ocrText != null -> {
                SnapOcrResultView(
                    text = ocrText,
                    autoPaste = autoPaste,
                    onCopyPhone = {
                        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("AllDeck OCR", ocrText))
                        Core.toasts.tryEmit("Copied to phone clipboard")
                    },
                    onScanNext = { resetToCamera() },
                    onDone = onExit,
                )
            }
            curBmp != null && curBytes != null -> {
                SnapReviewView(
                    bitmap = curBmp,
                    sizeKb = (curBytes.size / 1024).coerceAtLeast(1),
                    online = online,
                    autoPaste = autoPaste,
                    busyLabel = busyLabel,
                    errMsg = errMsg,
                    onToggleAutoPaste = { autoPaste = !autoPaste },
                    onRotate = {
                        if (busyLabel != null) return@SnapReviewView
                        scope.launch {
                            busyLabel = "Rotating…"
                            val rotated = withContext(Dispatchers.Default) { rotateJpeg90(curBytes) }
                            val bmp = if (rotated != null) withContext(Dispatchers.Default) { decodePreviewImageBitmap(rotated) } else null
                            busyLabel = null
                            if (rotated != null && bmp != null) {
                                capturedJpeg = rotated
                                previewBmp = bmp
                            }
                        }
                    },
                    onRetake = { resetToCamera() },
                    onAction = { sendToPc(it) },
                    onClose = onExit,
                )
            }
            hasPerm -> {
                SnapCameraCaptureView(
                    online = online,
                    busyLabel = busyLabel,
                    errMsg = errMsg,
                    onCaptured = { bytes ->
                        scope.launch {
                            val bmp = withContext(Dispatchers.Default) { decodePreviewImageBitmap(bytes) }
                            busyLabel = null
                            if (bmp != null) {
                                capturedJpeg = bytes
                                previewBmp = bmp
                                errMsg = null
                            } else {
                                errMsg = "Failed to decode photo"
                            }
                        }
                    },
                    onBusyChange = { busyLabel = it },
                    onError = { errMsg = it },
                    onPickGallery = { galleryLauncher.launch("image/*") },
                    onClose = onExit,
                )
            }
            else -> {
                Column(
                    Modifier
                        .fillMaxSize()
                        .windowInsetsPadding(WindowInsets.safeDrawing)
                        .padding(24.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text("Camera Permission Required", color = Ink, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(8.dp))
                    Text(
                        if (permAsked) "Allow camera access to snap documents and photos directly to your PC, or pick an image from Gallery."
                        else "Requesting camera permission…",
                        color = Muted,
                        fontSize = 14.sp,
                        textAlign = TextAlign.Center,
                    )
                    Spacer(Modifier.height(22.dp))
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Box(
                            Modifier
                                .weight(1f)
                                .height(48.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(Surf2)
                                .clickable(onClick = onExit),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("Back", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        }
                        Box(
                            Modifier
                                .weight(1f)
                                .height(48.dp)
                                .clip(RoundedCornerShape(14.dp))
                                .background(Accent)
                                .clickable { permLauncher.launch(Manifest.permission.CAMERA) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("Allow Camera", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    Spacer(Modifier.height(10.dp))
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp)
                            .height(48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Surf)
                            .clickable { galleryLauncher.launch("image/*") },
                        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Default.PhotoLibrary, null, tint = AccentTint, modifier = Modifier.size(19.dp))
                        Text("Pick from Gallery", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun SnapCameraCaptureView(
    online: Boolean,
    busyLabel: String?,
    errMsg: String?,
    onCaptured: (ByteArray) -> Unit,
    onBusyChange: (String?) -> Unit,
    onError: (String?) -> Unit,
    onPickGallery: () -> Unit,
    onClose: () -> Unit,
) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val hf = LocalHapticFeedback.current
    val landscape = isLandscape()

    val previewView = remember {
        PreviewView(ctx).apply { scaleType = PreviewView.ScaleType.FILL_CENTER }
    }
    var camera by remember { mutableStateOf<Camera?>(null) }
    var imageCapture by remember { mutableStateOf<ImageCapture?>(null) }
    var useFront by remember { mutableStateOf(false) }
    var flashMode by remember { mutableIntStateOf(ImageCapture.FLASH_MODE_OFF) }
    var hasFlash by remember { mutableStateOf(false) }
    val captureExec = remember {
        Executors.newSingleThreadExecutor { r -> Thread(r, "alldeck-snap").apply { isDaemon = true } }
    }
    DisposableEffect(Unit) { onDispose { captureExec.shutdown() } }

    DisposableEffect(lifecycleOwner, useFront) {
        var disposed = false
        var boundProvider: ProcessCameraProvider? = null
        val future = ProcessCameraProvider.getInstance(ctx)
        future.addListener(
            {
                if (disposed) return@addListener
                runCatching {
                    val provider = future.get()
                    boundProvider = provider
                    val preview = Preview.Builder().build().also {
                        it.setSurfaceProvider(previewView.surfaceProvider)
                    }
                    val cap = ImageCapture.Builder()
                        .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                        .setFlashMode(flashMode)
                        .build()
                    val selector = if (useFront) CameraSelector.DEFAULT_FRONT_CAMERA else CameraSelector.DEFAULT_BACK_CAMERA
                    provider.unbindAll()
                    val cam = provider.bindToLifecycle(lifecycleOwner, selector, preview, cap)
                    camera = cam
                    imageCapture = cap
                    hasFlash = cam.cameraInfo.hasFlashUnit()
                    onError(null)
                }.onFailure {
                    onError("Unable to open camera: ${it.message ?: "error"}")
                }
            },
            ContextCompat.getMainExecutor(ctx),
        )
        onDispose {
            disposed = true
            runCatching { boundProvider?.unbindAll() }
            camera = null
            imageCapture = null
        }
    }

    LaunchedEffect(flashMode, imageCapture) {
        imageCapture?.flashMode = flashMode
    }

    fun takePhoto() {
        val cap = imageCapture ?: return
        if (busyLabel != null) return
        hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        onError(null)
        onBusyChange("Capturing…")
        cap.takePicture(
            captureExec,
            object : ImageCapture.OnImageCapturedCallback() {
                override fun onCaptureSuccess(image: ImageProxy) {
                    val bytes = try {
                        prepareImageProxyToJpeg(image)
                    } finally {
                        image.close()
                    }
                    ContextCompat.getMainExecutor(ctx).execute {
                        if (bytes != null) onCaptured(bytes)
                        else {
                            onBusyChange(null)
                            onError("Failed to process photo")
                        }
                    }
                }

                override fun onError(exception: ImageCaptureException) {
                    ContextCompat.getMainExecutor(ctx).execute {
                        onBusyChange(null)
                        onError("Capture failed: ${exception.message ?: "error"}")
                    }
                }
            },
        )
    }

    val viewfinder: @Composable (Modifier) -> Unit = { mod ->
        Box(
            mod
                .clip(RoundedCornerShape(22.dp))
                .background(Surf)
                .pointerInput(Unit) {
                    detectTapGestures { pos ->
                        val cam = camera ?: return@detectTapGestures
                        runCatching {
                            val pt = previewView.meteringPointFactory.createPoint(pos.x, pos.y)
                            val act = FocusMeteringAction.Builder(pt)
                                .setAutoCancelDuration(3, TimeUnit.SECONDS)
                                .build()
                            cam.cameraControl.startFocusAndMetering(act)
                        }
                    }
                }
                .pointerInput(Unit) {
                    detectTransformGestures { _, _, zoom, _ ->
                        val cam = camera ?: return@detectTransformGestures
                        val zs = cam.cameraInfo.zoomState.value ?: return@detectTransformGestures
                        val next = (zs.zoomRatio * zoom).coerceIn(zs.minZoomRatio, zs.maxZoomRatio)
                        cam.cameraControl.setZoomRatio(next)
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            AndroidView(factory = { previewView }, modifier = Modifier.fillMaxSize())
            // Sudut bingkai halus pemandu dokumen
            Canvas(Modifier.fillMaxSize().padding(22.dp)) {
                val corner = 24.dp.toPx()
                val stroke = 2.5.dp.toPx()
                val c = Ink.copy(alpha = 0.72f)
                drawLine(c, Offset(0f, corner), Offset(0f, 0f), stroke, StrokeCap.Round)
                drawLine(c, Offset(0f, 0f), Offset(corner, 0f), stroke, StrokeCap.Round)
                drawLine(c, Offset(size.width - corner, 0f), Offset(size.width, 0f), stroke, StrokeCap.Round)
                drawLine(c, Offset(size.width, 0f), Offset(size.width, corner), stroke, StrokeCap.Round)
                drawLine(c, Offset(0f, size.height - corner), Offset(0f, size.height), stroke, StrokeCap.Round)
                drawLine(c, Offset(0f, size.height), Offset(corner, size.height), stroke, StrokeCap.Round)
                drawLine(c, Offset(size.width - corner, size.height), Offset(size.width, size.height), stroke, StrokeCap.Round)
                drawLine(c, Offset(size.width, size.height), Offset(size.width, size.height - corner), stroke, StrokeCap.Round)
            }
            if (busyLabel != null) {
                Box(
                    Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.45f)),
                    contentAlignment = Alignment.Center,
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        CircularProgressIndicator(color = Accent, strokeWidth = 2.5.dp, modifier = Modifier.size(28.dp))
                        Text(busyLabel, color = Ink, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
    }

    val controlsCluster: @Composable (Boolean) -> Unit = { vertical ->
        val galleryBtn: @Composable () -> Unit = {
            V2IconCircleBtn(
                icon = Icons.Default.PhotoLibrary,
                contentDescription = "Pick from Gallery",
                onClick = onPickGallery,
                size = 50.dp,
                iconSize = 22.dp,
                bg = Surf2,
            )
        }
        val shutterBtn: @Composable () -> Unit = {
            val (shInt, shScale) = rememberPressInteraction(0.90f)
            Box(
                Modifier
                    .scaleLayer(shScale)
                    .size(72.dp)
                    .clip(CircleShape)
                    .border(3.5.dp, Ink, CircleShape)
                    .padding(6.dp)
                    .clip(CircleShape)
                    .background(if (busyLabel == null) Ink else Muted)
                    .clickable(interactionSource = shInt, indication = null, enabled = busyLabel == null) { takePhoto() },
            )
        }
        val flipBtn: @Composable () -> Unit = {
            V2IconCircleBtn(
                icon = Icons.Default.Cameraswitch,
                contentDescription = "Switch camera",
                onClick = { useFront = !useFront },
                size = 50.dp,
                iconSize = 22.dp,
                bg = Surf2,
            )
        }
        if (vertical) {
            Column(
                Modifier.fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(20.dp, Alignment.CenterVertically),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                flipBtn()
                shutterBtn()
                galleryBtn()
            }
        } else {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 8.dp),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                galleryBtn()
                shutterBtn()
                flipBtn()
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            V2IconCircleBtn(icon = Icons.Default.ArrowBack, contentDescription = "Back", onClick = onClose, size = 44.dp)
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Snap to PC", color = Ink, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                Box(Modifier.size(8.dp).clip(CircleShape).background(if (online) Good else Danger))
            }
            if (hasFlash && !useFront) {
                val on = flashMode == ImageCapture.FLASH_MODE_ON
                V2IconCircleBtn(
                    icon = if (on) Icons.Default.FlashOn else Icons.Default.FlashOff,
                    contentDescription = "Flash",
                    active = on,
                    onClick = { flashMode = if (on) ImageCapture.FLASH_MODE_OFF else ImageCapture.FLASH_MODE_ON },
                    size = 44.dp,
                )
            } else {
                Spacer(Modifier.width(44.dp))
            }
        }

        if (!errMsg.isNullOrBlank()) {
            Text(errMsg, color = Danger, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
        }

        if (landscape) {
            Row(
                Modifier.weight(1f).fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                viewfinder(Modifier.weight(1f).fillMaxHeight())
                controlsCluster(true)
            }
        } else {
            viewfinder(Modifier.weight(1f).fillMaxWidth())
            controlsCluster(false)
        }
    }
}

@Composable
private fun SnapReviewView(
    bitmap: ImageBitmap,
    sizeKb: Int,
    online: Boolean,
    autoPaste: Boolean,
    busyLabel: String?,
    errMsg: String?,
    onToggleAutoPaste: () -> Unit,
    onRotate: () -> Unit,
    onRetake: () -> Unit,
    onAction: (String) -> Unit,
    onClose: () -> Unit,
) {
    val landscape = isLandscape()
    val busy = busyLabel != null

    val actionsBlock: @Composable (Modifier) -> Unit = { mod ->
        Column(mod, verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    Modifier
                        .height(34.dp)
                        .clip(CircleShape)
                        .background(if (autoPaste) AccentBg else Surf)
                        .border(1.dp, if (autoPaste) AccentTint.copy(alpha = 0.6f) else Line, CircleShape)
                        .clickable(enabled = !busy, onClick = onToggleAutoPaste)
                        .padding(horizontal = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (autoPaste) Icon(Icons.Default.Check, null, tint = AccentTint, modifier = Modifier.size(14.dp))
                    Text(
                        "Auto-Paste (Ctrl+V)",
                        color = if (autoPaste) AccentTint else Muted,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Text("${sizeKb} KB", color = Muted, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            }

            if (!errMsg.isNullOrBlank()) {
                Text(errMsg, color = Danger, fontSize = 12.5.sp, lineHeight = 17.sp)
            }

            SnapActionButton(
                label = if (autoPaste) "Paste Image" else "Copy Image",
                icon = Icons.Default.ContentPaste,
                primary = true,
                enabled = online && !busy,
                onClick = { onAction("paste_image") },
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                SnapActionButton(
                    label = "OCR Text",
                    icon = Icons.Default.DocumentScanner,
                    primary = false,
                    enabled = online && !busy,
                    modifier = Modifier.weight(1f),
                    onClick = { onAction("ocr") },
                )
                SnapActionButton(
                    label = "Save & Open",
                    icon = Icons.Default.FolderOpen,
                    primary = false,
                    enabled = online && !busy,
                    modifier = Modifier.weight(1f),
                    onClick = { onAction("save_open") },
                )
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            V2IconCircleBtn(icon = Icons.Default.ArrowBack, contentDescription = "Back", onClick = onClose, size = 44.dp)
            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Review Snap", color = Ink, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 1)
                Box(Modifier.size(8.dp).clip(CircleShape).background(if (online) Good else Danger))
            }
            V2IconCircleBtn(icon = Icons.Default.RotateRight, contentDescription = "Rotate", onClick = onRotate, size = 42.dp)
            V2IconCircleBtn(icon = Icons.Default.Refresh, contentDescription = "Retake", onClick = onRetake, size = 42.dp)
        }

        val imageCard: @Composable (Modifier) -> Unit = { mod ->
            Box(
                mod
                    .clip(RoundedCornerShape(20.dp))
                    .background(Surf),
                contentAlignment = Alignment.Center,
            ) {
                Image(
                    bitmap = bitmap,
                    contentDescription = "Captured photo",
                    contentScale = ContentScale.Fit,
                    modifier = Modifier.fillMaxSize(),
                )
                if (busyLabel != null) {
                    Box(
                        Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.55f)),
                        contentAlignment = Alignment.Center,
                    ) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            CircularProgressIndicator(color = Accent, strokeWidth = 2.5.dp, modifier = Modifier.size(30.dp))
                            Text(busyLabel, color = Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
            }
        }

        if (landscape) {
            Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                imageCard(Modifier.weight(1.1f).fillMaxHeight())
                actionsBlock(Modifier.weight(0.9f))
            }
        } else {
            imageCard(Modifier.weight(1f).fillMaxWidth())
            actionsBlock(Modifier.fillMaxWidth())
        }
    }
}

@Composable
private fun SnapOcrResultView(
    text: String,
    autoPaste: Boolean,
    onCopyPhone: () -> Unit,
    onScanNext: () -> Unit,
    onDone: () -> Unit,
) {
    Column(
        Modifier
            .fillMaxSize()
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            V2IconCircleBtn(icon = Icons.Default.ArrowBack, contentDescription = "Back", onClick = onScanNext, size = 44.dp)
            Column(Modifier.weight(1f)) {
                Text("OCR Text", color = Ink, fontSize = 20.sp, fontWeight = FontWeight.Bold)
                Text(
                    if (autoPaste) "Pasted & copied to PC" else "Copied to PC clipboard",
                    color = Good,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.Medium,
                )
            }
        }

        Box(
            Modifier
                .weight(1f)
                .fillMaxWidth()
                .clip(RoundedCornerShape(18.dp))
                .background(Surf)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
        ) {
            Text(text, color = Ink, fontSize = 14.5.sp, lineHeight = 22.sp)
        }

        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            SnapActionButton(
                label = "Copy Phone",
                icon = Icons.Default.ContentCopy,
                primary = false,
                enabled = true,
                modifier = Modifier.weight(1f),
                onClick = onCopyPhone,
            )
            SnapActionButton(
                label = "Scan Next",
                icon = Icons.Default.DocumentScanner,
                primary = false,
                enabled = true,
                modifier = Modifier.weight(1f),
                onClick = onScanNext,
            )
        }
        SnapActionButton(
            label = "Done",
            icon = Icons.Default.Check,
            primary = true,
            enabled = true,
            onClick = onDone,
        )
    }
}

@Composable
private fun SnapActionButton(
    label: String,
    icon: ImageVector,
    primary: Boolean,
    enabled: Boolean,
    modifier: Modifier = Modifier.fillMaxWidth(),
    onClick: () -> Unit,
) {
    val (interaction, scale) = rememberPressInteraction(0.96f)
    val bg = when {
        !enabled -> Surf2.copy(alpha = 0.55f)
        primary -> Accent
        else -> Surf2
    }
    Row(
        modifier
            .scaleLayer(scale)
            .height(50.dp)
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .clickable(interactionSource = interaction, indication = null, enabled = enabled, onClick = onClick)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
    ) {
        Icon(icon, null, tint = if (enabled) Ink else Muted, modifier = Modifier.size(19.dp))
        Text(
            label,
            color = if (enabled) Ink else Muted,
            fontSize = 14.5.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
