package com.pcremote

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.displayCutout
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Crop
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.WebAsset
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.positionChange
import androidx.compose.ui.input.pointer.positionChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Bottom sheet pemilih jendela untuk Window Peek (v26.1):
 * Menampilkan seluruh jendela PC yang sedang terbuka (urut Z-order terbaru) dan memungkinkan
 * user mengintip 1 jendela saja bahkan saat tertutup jendela lain di monitor PC.
 */
@Composable
fun WindowPeekSheet(
    currentTarget: ScreenTargetState,
    onDismiss: () -> Unit,
) {
    val windows by Core.conn.peekWindows.collectAsStateWithLifecycle()
    val hf = LocalHapticFeedback.current

    LaunchedEffect(Unit) {
        Core.conn.requestPeekWindows()
    }

    AppBottomSheet(onDismiss = onDismiss) {
        Column(
            Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(Icons.Default.PictureInPictureAlt, null, tint = AccentTint, modifier = Modifier.size(20.dp))
                Text(
                    "Window Peek",
                    color = Ink,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    Modifier
                        .size(36.dp)
                        .clip(CircleShape)
                        .background(Surf2)
                        .clickable {
                            hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            Core.conn.requestPeekWindows()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Default.Refresh, "Refresh windows", tint = Ink, modifier = Modifier.size(18.dp))
                }
            }

            // Opsi cepat kembali ke Full Screen bila sedang Window Peek atau Crop
            if (currentTarget.isActive) {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(AccentBg)
                        .border(1.dp, AccentTint.copy(alpha = 0.45f), RoundedCornerShape(14.dp))
                        .clickable {
                            hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            Core.conn.setScreenTargetFull()
                            Core.toasts.tryEmit("Switched to Full Screen")
                            onDismiss()
                        }
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Box(
                        Modifier
                            .size(36.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(Accent),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Default.DesktopWindows, null, tint = Ink, modifier = Modifier.size(19.dp))
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                        Text("Full Screen", color = Ink, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                        Text("Show entire primary monitor", color = AccentTint, fontSize = 12.sp)
                    }
                }
            }

            if (windows.isEmpty()) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Surf)
                        .padding(vertical = 26.dp, horizontal = 16.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("No open windows found on PC", color = Muted, fontSize = 13.5.sp)
                }
            } else {
                LazyColumn(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = 360.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                    contentPadding = PaddingValues(bottom = 4.dp),
                ) {
                    items(windows, key = { it.hwnd }) { item ->
                        val selected = currentTarget.isWindow && currentTarget.hwnd == item.hwnd
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(if (selected) AccentBg else Surf)
                                .let {
                                    if (selected) it.border(1.dp, Accent, RoundedCornerShape(14.dp))
                                    else it
                                }
                                .clickable {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    Core.conn.setScreenTargetWindow(item.hwnd)
                                    onDismiss()
                                }
                                .padding(horizontal = 12.dp, vertical = 11.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(11.dp),
                        ) {
                            Box(
                                Modifier
                                    .size(36.dp)
                                    .clip(RoundedCornerShape(10.dp))
                                    .background(if (selected) Accent else Surf2),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(Icons.Default.WebAsset, null, tint = Ink, modifier = Modifier.size(19.dp))
                            }
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    item.title.ifBlank { item.proc },
                                    color = Ink,
                                    fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    if (item.active) {
                                        Box(Modifier.size(6.dp).clip(CircleShape).background(Good))
                                    }
                                    val meta = buildString {
                                        append(item.proc)
                                        if (item.minimized) append(" · Minimized")
                                        else if (item.width > 0 && item.height > 0) append(" · ${item.width}×${item.height}")
                                    }
                                    Text(
                                        meta,
                                        color = if (item.minimized) AccentTint else Muted,
                                        fontSize = 12.sp,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            if (selected) {
                                Icon(Icons.Default.Check, "Selected", tint = AccentTint, modifier = Modifier.size(20.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

private enum class CropHandle {
    NONE, TOP_LEFT, TOP_RIGHT, BOTTOM_LEFT, BOTTOM_RIGHT, LEFT, TOP, RIGHT, BOTTOM, MOVE
}

/**
 * Overlay interaktif Live Area Crop (v26.1) di atas tampilan layar penuh:
 * User menyeret sudut/sisi/kotak biru untuk memilih sub-area monitor mana saja, lalu PC
 * hanya meng-encode & mengalirkan area tersebut pada ketajaman piksel 1:1 (GPU zero-copy).
 */
@Composable
fun LiveAreaCropOverlay(
    boxWpx: Float,
    boxHpx: Float,
    dispWpx: Float,
    dispHpx: Float,
    srcW: Int,
    srcH: Int,
    initialTarget: ScreenTargetState?,
    onApply: (x: Float, y: Float, w: Float, h: Float) -> Unit,
    onResetFull: () -> Unit,
    onCancel: () -> Unit,
) {
    val hf = LocalHapticFeedback.current
    val density = LocalDensity.current

    val vidLeft = ((boxWpx - dispWpx) * 0.5f).coerceAtLeast(0f)
    val vidTop = ((boxHpx - dispHpx) * 0.5f).coerceAtLeast(0f)
    val vidW = dispWpx.coerceAtLeast(1f)
    val vidH = dispHpx.coerceAtLeast(1f)

    val safeSrcW = srcW.coerceAtLeast(320)
    val safeSrcH = srcH.coerceAtLeast(200)
    val minNormW = max(0.08f, 128f / safeSrcW.toFloat()).coerceAtMost(0.6f)
    val minNormH = max(0.08f, 128f / safeSrcH.toFloat()).coerceAtMost(0.6f)

    var left by remember(initialTarget) {
        mutableFloatStateOf(
            if (initialTarget?.isCrop == true) initialTarget.x.coerceIn(0f, 1f - minNormW) else 0.18f,
        )
    }
    var top by remember(initialTarget) {
        mutableFloatStateOf(
            if (initialTarget?.isCrop == true) initialTarget.y.coerceIn(0f, 1f - minNormH) else 0.18f,
        )
    }
    var right by remember(initialTarget) {
        mutableFloatStateOf(
            if (initialTarget?.isCrop == true) (initialTarget.x + initialTarget.w).coerceIn(minNormW, 1f) else 0.82f,
        )
    }
    var bottom by remember(initialTarget) {
        mutableFloatStateOf(
            if (initialTarget?.isCrop == true) (initialTarget.y + initialTarget.h).coerceIn(minNormH, 1f) else 0.82f,
        )
    }

    val cropPxW = (((right - left) * safeSrcW).roundToInt() and 1.inv()).coerceAtLeast(128)
    val cropPxH = (((bottom - top) * safeSrcH).roundToInt() and 1.inv()).coerceAtLeast(128)
    val cornerHitPx = with(density) { 36.dp.toPx() }
    val edgeHitPx = with(density) { 22.dp.toPx() }

    Box(Modifier.fillMaxSize()) {
        // Lapisan gambar & gestur kotak crop 1:1 terhadap batas video
        Canvas(
            Modifier
                .fillMaxSize()
                .pointerInput(vidLeft, vidTop, vidW, vidH, minNormW, minNormH) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = true)
                        down.consume()

                        val rx1 = vidLeft + left * vidW
                        val ry1 = vidTop + top * vidH
                        val rx2 = vidLeft + right * vidW
                        val ry2 = vidTop + bottom * vidH
                        val px = down.position.x
                        val py = down.position.y

                        fun near(ax: Float, ay: Float): Boolean =
                            abs(px - ax) <= cornerHitPx && abs(py - ay) <= cornerHitPx

                        val handle = when {
                            near(rx1, ry1) -> CropHandle.TOP_LEFT
                            near(rx2, ry1) -> CropHandle.TOP_RIGHT
                            near(rx1, ry2) -> CropHandle.BOTTOM_LEFT
                            near(rx2, ry2) -> CropHandle.BOTTOM_RIGHT
                            abs(px - rx1) <= edgeHitPx && py in (ry1 - edgeHitPx)..(ry2 + edgeHitPx) -> CropHandle.LEFT
                            abs(px - rx2) <= edgeHitPx && py in (ry1 - edgeHitPx)..(ry2 + edgeHitPx) -> CropHandle.RIGHT
                            abs(py - ry1) <= edgeHitPx && px in (rx1 - edgeHitPx)..(rx2 + edgeHitPx) -> CropHandle.TOP
                            abs(py - ry2) <= edgeHitPx && px in (rx1 - edgeHitPx)..(rx2 + edgeHitPx) -> CropHandle.BOTTOM
                            px in rx1..rx2 && py in ry1..ry2 -> CropHandle.MOVE
                            else -> CropHandle.NONE
                        }
                        if (handle == CropHandle.NONE) return@awaitEachGesture

                        while (true) {
                            val ev = awaitPointerEvent()
                            val p = ev.changes.firstOrNull { it.pressed } ?: break
                            val d = p.positionChange()
                            if (d != Offset.Zero) {
                                val dx = d.x / vidW
                                val dy = d.y / vidH
                                when (handle) {
                                    CropHandle.TOP_LEFT -> {
                                        left = (left + dx).coerceIn(0f, right - minNormW)
                                        top = (top + dy).coerceIn(0f, bottom - minNormH)
                                    }
                                    CropHandle.TOP_RIGHT -> {
                                        right = (right + dx).coerceIn(left + minNormW, 1f)
                                        top = (top + dy).coerceIn(0f, bottom - minNormH)
                                    }
                                    CropHandle.BOTTOM_LEFT -> {
                                        left = (left + dx).coerceIn(0f, right - minNormW)
                                        bottom = (bottom + dy).coerceIn(top + minNormH, 1f)
                                    }
                                    CropHandle.BOTTOM_RIGHT -> {
                                        right = (right + dx).coerceIn(left + minNormW, 1f)
                                        bottom = (bottom + dy).coerceIn(top + minNormH, 1f)
                                    }
                                    CropHandle.LEFT -> {
                                        left = (left + dx).coerceIn(0f, right - minNormW)
                                    }
                                    CropHandle.RIGHT -> {
                                        right = (right + dx).coerceIn(left + minNormW, 1f)
                                    }
                                    CropHandle.TOP -> {
                                        top = (top + dy).coerceIn(0f, bottom - minNormH)
                                    }
                                    CropHandle.BOTTOM -> {
                                        bottom = (bottom + dy).coerceIn(top + minNormH, 1f)
                                    }
                                    CropHandle.MOVE -> {
                                        val w = right - left
                                        val h = bottom - top
                                        val nl = (left + dx).coerceIn(0f, 1f - w)
                                        val nt = (top + dy).coerceIn(0f, 1f - h)
                                        left = nl
                                        right = nl + w
                                        top = nt
                                        bottom = nt + h
                                    }
                                    CropHandle.NONE -> {}
                                }
                                if (p.positionChanged()) p.consume()
                            }
                        }
                    }
                },
        ) {
            val rx1 = vidLeft + left * vidW
            val ry1 = vidTop + top * vidH
            val rx2 = vidLeft + right * vidW
            val ry2 = vidTop + bottom * vidH
            val rw = (rx2 - rx1).coerceAtLeast(1f)
            val rh = (ry2 - ry1).coerceAtLeast(1f)

            val scrim = Color.Black.copy(alpha = 0.60f)
            // 4 pita gelap di sekeliling kotak crop (bagian dalam tetap 100% terang & tajam)
            if (ry1 > 0f) drawRect(scrim, Offset.Zero, Size(size.width, ry1))
            if (ry2 < size.height) drawRect(scrim, Offset(0f, ry2), Size(size.width, size.height - ry2))
            if (rx1 > 0f) drawRect(scrim, Offset(0f, ry1), Size(rx1, rh))
            if (rx2 < size.width) drawRect(scrim, Offset(rx2, ry1), Size(size.width - rx2, rh))

            // Garis bantu 3×3 tipis
            val grid = Color.White.copy(alpha = 0.22f)
            val gridStroke = 1.dp.toPx()
            drawLine(grid, Offset(rx1 + rw / 3f, ry1), Offset(rx1 + rw / 3f, ry2), gridStroke)
            drawLine(grid, Offset(rx1 + rw * 2f / 3f, ry1), Offset(rx1 + rw * 2f / 3f, ry2), gridStroke)
            drawLine(grid, Offset(rx1, ry1 + rh / 3f), Offset(rx2, ry1 + rh / 3f), gridStroke)
            drawLine(grid, Offset(rx1, ry1 + rh * 2f / 3f), Offset(rx2, ry1 + rh * 2f / 3f), gridStroke)

            // Bingkai utama System Blue
            drawRect(
                color = Accent,
                topLeft = Offset(rx1, ry1),
                size = Size(rw, rh),
                style = Stroke(width = 2.dp.toPx()),
            )

            // Siku pegangan putih tebal di 4 sudut (mudah disentuh)
            val arm = minOf(24.dp.toPx(), rw * 0.35f, rh * 0.35f)
            val sw = 4.dp.toPx()
            val hc = Color.White
            // Top-Left
            drawLine(hc, Offset(rx1, ry1), Offset(rx1 + arm, ry1), sw, StrokeCap.Round)
            drawLine(hc, Offset(rx1, ry1), Offset(rx1, ry1 + arm), sw, StrokeCap.Round)
            // Top-Right
            drawLine(hc, Offset(rx2 - arm, ry1), Offset(rx2, ry1), sw, StrokeCap.Round)
            drawLine(hc, Offset(rx2, ry1), Offset(rx2, ry1 + arm), sw, StrokeCap.Round)
            // Bottom-Left
            drawLine(hc, Offset(rx1, ry2 - arm), Offset(rx1, ry2), sw, StrokeCap.Round)
            drawLine(hc, Offset(rx1, ry2), Offset(rx1 + arm, ry2), sw, StrokeCap.Round)
            // Bottom-Right
            drawLine(hc, Offset(rx2 - arm, ry2), Offset(rx2, ry2), sw, StrokeCap.Round)
            drawLine(hc, Offset(rx2, ry2 - arm), Offset(rx2, ry2), sw, StrokeCap.Round)
        }

        // Badge dimensi crop di atas tengah
        Row(
            Modifier
                .align(Alignment.TopCenter)
                .windowInsetsPadding(WindowInsets.displayCutout.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                .padding(top = 12.dp)
                .clip(CircleShape)
                .background(Surf.copy(alpha = 0.92f))
                .border(1.dp, Color(0x29FFFFFF), CircleShape)
                .padding(horizontal = 14.dp, vertical = 7.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(7.dp),
        ) {
            Icon(Icons.Default.Crop, null, tint = AccentTint, modifier = Modifier.size(15.dp))
            Text(
                "Live Crop · ${cropPxW}×${cropPxH}",
                color = Ink,
                fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }

        // Bar aksi mengambang di bawah
        Row(
            Modifier
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Bottom + WindowInsetsSides.Horizontal))
                .padding(bottom = 14.dp)
                .clip(RoundedCornerShape(22.dp))
                .background(Surf.copy(alpha = 0.95f))
                .border(1.dp, Color(0x26FFFFFF), RoundedCornerShape(22.dp))
                .padding(horizontal = 6.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier
                    .height(40.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Surf2)
                    .clickable {
                        hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        onCancel()
                    }
                    .padding(horizontal = 14.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Icon(Icons.Default.Close, null, tint = Muted, modifier = Modifier.size(17.dp))
                Text("Cancel", color = Ink, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
            }

            if (initialTarget?.isActive == true) {
                Row(
                    Modifier
                        .height(40.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Surf2)
                        .clickable {
                            hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onResetFull()
                        }
                        .padding(horizontal = 14.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(5.dp),
                ) {
                    Icon(Icons.Default.DesktopWindows, null, tint = AccentTint, modifier = Modifier.size(17.dp))
                    Text("Full", color = Ink, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }

            Row(
                Modifier
                    .height(40.dp)
                    .clip(RoundedCornerShape(16.dp))
                    .background(Accent)
                    .clickable {
                        hf.performHapticFeedback(HapticFeedbackType.LongPress)
                        onApply(left, top, right - left, bottom - top)
                    }
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Icon(Icons.Default.Check, null, tint = Ink, modifier = Modifier.size(18.dp))
                Text("Apply Crop", color = Ink, fontSize = 13.5.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
