package com.pcremote

import android.Manifest
import android.content.pm.PackageManager
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.min

data class QrPairData(
    val host: String,
    val ips: List<String>,
    val port: Int,
    val pin: String,
    val fp: String?,
)

/** Memparsing payload JSON dari kode QR PC Remote Windows secara aman. */
fun parseQrPairPayload(raw: String): QrPairData? {
    val trimmed = raw.trim()
    if (!trimmed.startsWith("{")) return null
    val o = runCatching { JSONObject(trimmed) }.getOrNull() ?: return null
    val pin = o.optString("pin").filter { it.isDigit() }
    if (pin.length != 6) return null

    val port = o.optInt("p", Discovery.PORT).takeIf { it in 1..65535 } ?: Discovery.PORT
    val allIps = LinkedHashSet<String>()
    val h = o.optString("h").trim()
    if (h.isNotEmpty()) allIps.add(h)
    o.optJSONArray("ips")?.let { arr ->
        for (i in 0 until arr.length()) {
            val ip = arr.optString(i).trim()
            if (ip.isNotEmpty()) allIps.add(ip)
        }
    }
    if (allIps.isEmpty()) return null

    val fpRaw = o.optString("fp").trim()
    val fp = fpRaw.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F' } }
    val list = allIps.toList()
    return QrPairData(
        host = list.first(),
        ips = list.drop(1),
        port = port,
        pin = pin,
        fp = fp,
    )
}

/** Pemindai QR offline berkecepatan tinggi (CameraX + ZXing Y-plane) untuk pairing instan 1-scan dengan PC Remote Windows. */
@Composable
fun QrScannerScreen(
    onScanned: (QrPairData) -> Unit,
    onClose: () -> Unit,
) {
    BackHandler(onBack = onClose)

    val ctx = LocalContext.current
    val hf = LocalHapticFeedback.current
    var hasPerm by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED,
        )
    }
    var permAsked by remember { mutableStateOf(false) }

    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        hasPerm = granted
        permAsked = true
    }

    LaunchedEffect(Unit) {
        if (!hasPerm) {
            permLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        if (hasPerm) {
            QrCameraPreview(
                onScanned = { qr ->
                    hf.performHapticFeedback(HapticFeedbackType.LongPress)
                    onScanned(qr)
                },
                onClose = onClose,
            )
        } else {
            Column(
                Modifier
                    .fillMaxSize()
                    .background(Bg)
                    .windowInsetsPadding(WindowInsets.safeDrawing)
                    .padding(24.dp),
                verticalArrangement = Arrangement.Center,
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("Izin Kamera Diperlukan", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.SemiBold)
                Spacer(Modifier.height(8.dp))
                Text(
                    if (permAsked) "Aktifkan izin kamera untuk memindai kode QR dari jendela PC Remote."
                    else "Meminta izin kamera…",
                    color = Muted,
                    fontSize = 13.5.sp,
                    textAlign = TextAlign.Center,
                )
                Spacer(Modifier.height(18.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = onClose,
                        colors = ButtonDefaults.buttonColors(containerColor = Surf2, contentColor = Ink),
                        shape = RoundedCornerShape(14.dp),
                    ) { Text("Kembali") }
                    Button(
                        onClick = { permLauncher.launch(Manifest.permission.CAMERA) },
                        colors = ButtonDefaults.buttonColors(containerColor = Ink, contentColor = Bg),
                        shape = RoundedCornerShape(14.dp),
                    ) { Text("Izinkan Kamera", fontWeight = FontWeight.SemiBold) }
                }
            }
        }
    }
}

@Composable
private fun QrCameraPreview(
    onScanned: (QrPairData) -> Unit,
    onClose: () -> Unit,
) {
    val ctx = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val handled = remember { AtomicBoolean(false) }
    val previewView = remember {
        PreviewView(ctx).apply {
            scaleType = PreviewView.ScaleType.FILL_CENTER
        }
    }
    var camera by remember { mutableStateOf<Camera?>(null) }
    var hasFlash by remember { mutableStateOf(false) }
    var torchOn by remember { mutableStateOf(false) }
    var camErr by remember { mutableStateOf<String?>(null) }

    DisposableEffect(lifecycleOwner) {
        var disposed = false
        var boundProvider: ProcessCameraProvider? = null
        val exec = Executors.newSingleThreadExecutor { r ->
            Thread(r, "pcremote-qr").apply { isDaemon = true }
        }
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
                    val reader = MultiFormatReader().apply {
                        setHints(
                            mapOf(
                                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                                DecodeHintType.TRY_HARDER to true,
                            ),
                        )
                    }
                    var yBuf = ByteArray(0)
                    val analysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                    analysis.setAnalyzer(exec) { proxy ->
                        try {
                            if (handled.get() || disposed) return@setAnalyzer
                            val plane = proxy.planes.firstOrNull() ?: return@setAnalyzer
                            val buf = plane.buffer
                            val rem = buf.remaining()
                            val w = proxy.width
                            val h = proxy.height
                            val stride = plane.rowStride
                            if (w <= 0 || h <= 0 || stride < w || rem <= 0) return@setAnalyzer
                            val need = maxOf(rem, stride * h)
                            if (yBuf.size < need) yBuf = ByteArray(need)
                            buf.get(yBuf, 0, rem)

                            val src = PlanarYUVLuminanceSource(yBuf, stride, h, 0, 0, w, h, false)
                            val bmp = BinaryBitmap(HybridBinarizer(src))
                            val text = try {
                                reader.decodeWithState(bmp)?.text
                            } catch (_: Throwable) {
                                null
                            } finally {
                                reader.reset()
                            }
                            if (!text.isNullOrBlank()) {
                                val parsed = parseQrPairPayload(text)
                                if (parsed != null && handled.compareAndSet(false, true)) {
                                    mainHandler.post { onScanned(parsed) }
                                }
                            }
                        } finally {
                            proxy.close()
                        }
                    }

                    provider.unbindAll()
                    val cam = provider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        analysis,
                    )
                    camera = cam
                    hasFlash = cam.cameraInfo.hasFlashUnit()
                }.onFailure {
                    camErr = "Kamera tidak dapat dibuka: ${it.message ?: "error"}"
                }
            },
            ContextCompat.getMainExecutor(ctx),
        )

        onDispose {
            disposed = true
            runCatching { camera?.cameraControl?.enableTorch(false) }
            runCatching { boundProvider?.unbindAll() }
            camera = null
            exec.shutdown()
        }
    }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        AndroidView(
            factory = { previewView },
            modifier = Modifier.fillMaxSize(),
        )

        // Bingkai viewfinder minimalis dengan sudut putih tajam (adaptif portrait & landscape)
        Canvas(Modifier.fillMaxSize()) {
            val side = min(size.width, size.height) * 0.62f
            val boxSize = side.coerceAtMost(260.dp.toPx())
            val left = (size.width - boxSize) / 2f
            val top = (size.height - boxSize) / 2f
            val right = left + boxSize
            val bottom = top + boxSize
            val scrim = Color(0x99000000)

            drawRect(scrim, Offset(0f, 0f), Size(size.width, top))
            drawRect(scrim, Offset(0f, bottom), Size(size.width, size.height - bottom))
            drawRect(scrim, Offset(0f, top), Size(left, boxSize))
            drawRect(scrim, Offset(right, top), Size(size.width - right, boxSize))

            val corner = 26.dp.toPx()
            val stroke = 3.5.dp.toPx()
            val c = Ink
            // Kiri atas
            drawLine(c, Offset(left, top + corner), Offset(left, top), stroke, StrokeCap.Round)
            drawLine(c, Offset(left, top), Offset(left + corner, top), stroke, StrokeCap.Round)
            // Kanan atas
            drawLine(c, Offset(right - corner, top), Offset(right, top), stroke, StrokeCap.Round)
            drawLine(c, Offset(right, top), Offset(right, top + corner), stroke, StrokeCap.Round)
            // Kiri bawah
            drawLine(c, Offset(left, bottom - corner), Offset(left, bottom), stroke, StrokeCap.Round)
            drawLine(c, Offset(left, bottom), Offset(left + corner, bottom), stroke, StrokeCap.Round)
            // Kanan bawah
            drawLine(c, Offset(right - corner, bottom), Offset(right, bottom), stroke, StrokeCap.Round)
            drawLine(c, Offset(right, bottom), Offset(right, bottom - corner), stroke, StrokeCap.Round)
        }

        // Bar atas mengambang (Kembali + Judul + Flash)
        Row(
            Modifier
                .align(Alignment.TopCenter)
                .fillMaxWidth()
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Color(0xCC131417))
                    .border(1.dp, CardBorder, RoundedCornerShape(12.dp))
                    .clickable(onClick = onClose),
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Default.ArrowBack, "Kembali", tint = Ink, modifier = Modifier.size(20.dp))
            }
            Text(
                "Scan QR PC",
                color = Ink,
                fontSize = 17.sp,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f),
            )
            if (hasFlash) {
                Box(
                    Modifier
                        .size(40.dp)
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (torchOn) Ink else Color(0xCC131417))
                        .border(1.dp, if (torchOn) Ink else CardBorder, RoundedCornerShape(12.dp))
                        .clickable {
                            torchOn = !torchOn
                            runCatching { camera?.cameraControl?.enableTorch(torchOn) }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (torchOn) Icons.Default.FlashOn else Icons.Default.FlashOff,
                        contentDescription = "Lampu flash",
                        tint = if (torchOn) Bg else Ink,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }
        }

        // Petunjuk bawah
        Box(
            Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.safeDrawing)
                .padding(horizontal = 20.dp, vertical = 22.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(Color(0xCC131417))
                .border(1.dp, CardBorder, RoundedCornerShape(14.dp))
                .padding(horizontal = 14.dp, vertical = 9.dp),
        ) {
            Text(
                camErr ?: "Buka PC Remote di Windows → tekan tombol QR",
                color = if (camErr != null) Danger else Ink,
                fontSize = 12.5.sp,
                textAlign = TextAlign.Center,
            )
        }
    }
}
