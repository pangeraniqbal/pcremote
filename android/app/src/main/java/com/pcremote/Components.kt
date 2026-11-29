package com.pcremote

import android.content.res.Configuration
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.roundToInt

@Composable
fun isLandscape(): Boolean = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

@Composable
fun isScreenActive(): Boolean = Core.conn.screenStream.collectAsStateWithLifecycle().value

/** True hanya saat layar lebar penuh tersedia (landscape tanpa split tampilan layar PC). */
@Composable
fun isWideLayout(): Boolean = isLandscape() && !isScreenActive()

/** True saat panel kanan landscape 40% sedang aktif (butuh spacing & font lebih ringkas agar tidak terpotong). */
@Composable
fun isNarrowPane(): Boolean = isLandscape() && isScreenActive()

/** True saat ruang vertikal lebih ringkas (landscape atau tampilan layar PC sedang aktif). */
@Composable
fun isCompactChrome(): Boolean = isLandscape() || isScreenActive()

/** Modifier kartu seragam (permukaan Surf + garis tipis CardBorder untuk kedalaman rapi di layar OLED). */
fun Modifier.surfaceCard(radius: Dp = 20.dp, bg: Color = Surf, showBorder: Boolean = true): Modifier {
    val shape = RoundedCornerShape(radius)
    return this
        .clip(shape)
        .background(bg)
        .let { if (showBorder) it.border(1.dp, CardBorder, shape) else it }
}

/** Tombol besar (ikon + label). Dipakai konsisten di halaman PC & Tools. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Tile(
    label: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    sub: String? = null,
    danger: Boolean = false,
    onLong: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val hf = LocalHapticFeedback.current
    val shape = RoundedCornerShape(18.dp)
    val bg = if (active) Ink else Surf
    val fg = if (active) Bg else if (danger) Danger else Ink
    Column(
        modifier = modifier
            .heightIn(min = 66.dp)
            .clip(shape)
            .background(bg)
            .let { if (!active) it.border(1.dp, CardBorder, shape) else it }
            .combinedClickable(
                onClick = {
                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onClick()
                },
                onLongClick = onLong?.let { f ->
                    {
                        hf.performHapticFeedback(HapticFeedbackType.LongPress)
                        f()
                    }
                },
            )
            .padding(horizontal = 12.dp, vertical = 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, tint = fg, modifier = Modifier.size(24.dp))
        Spacer(Modifier.height(6.dp))
        Text(
            label, color = fg, fontSize = 13.5.sp, lineHeight = 16.sp, fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        if (sub != null) {
            Spacer(Modifier.height(2.dp))
            Text(
                sub, color = if (active) Bg.copy(alpha = 0.72f) else Muted, fontSize = 11.sp,
                textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
fun CircleBtn(icon: ImageVector, size: Dp = 64.dp, filled: Boolean = false, onClick: () -> Unit) {
    val hf = LocalHapticFeedback.current
    Box(
        Modifier
            .size(size)
            .clip(CircleShape)
            .background(if (filled) Ink else Surf)
            .let { if (!filled) it.border(1.dp, CardBorder, CircleShape) else it }
            .clickable {
                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, null, tint = if (filled) Bg else Ink, modifier = Modifier.size(size * 0.46f))
    }
}

@Composable
fun Pill(
    text: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    unselectedBg: Color = Surf,
    onClick: () -> Unit,
) {
    val shape = RoundedCornerShape(if (compact) 14.dp else 18.dp)
    Box(
        modifier
            .height(if (compact) 30.dp else 38.dp)
            .clip(shape)
            .background(if (selected) Ink else unselectedBg)
            .let { if (!selected) it.border(1.dp, CardBorder, shape) else it }
            .clickable(onClick = onClick)
            .padding(horizontal = if (compact) 12.dp else 16.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = if (selected) Bg else Ink,
            fontSize = if (compact) 12.sp else 13.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
fun Header(text: String, modifier: Modifier = Modifier) {
    Text(
        text, style = MaterialTheme.typography.headlineSmall, color = Ink,
        fontWeight = FontWeight.SemiBold, modifier = modifier.padding(vertical = 12.dp),
    )
}

/**
 * Slider bersih & konsisten di seluruh aplikasi (menggantikan gaya Material3 stick-thumb agar tampil presisi dan modern).
 * - slim = false: tinggi sentuh 32dp, track 5.5dp, thumb lingkaran 16dp ber-ring rapi.
 * - slim = true : tinggi sentuh 22dp, track 4dp, thumb lingkaran 12dp untuk mode tampil layar.
 */
@Composable
fun CleanSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    enabled: Boolean = true,
    slim: Boolean = false,
    onValueChangeFinished: (() -> Unit)? = null,
) {
    val span = (valueRange.endInclusive - valueRange.start).coerceAtLeast(0.0001f)
    val frac = ((value - valueRange.start) / span).coerceIn(0f, 1f)
    var widthPx by remember { mutableIntStateOf(0) }
    val thumbSize = if (slim) 12.dp else 16.dp
    val trackH = if (slim) 4.dp else 5.5.dp
    val touchH = if (slim) 22.dp else 32.dp
    val thumbPx = with(LocalDensity.current) { thumbSize.toPx() }
    val latestOnChange = rememberUpdatedState(onValueChange)
    val latestOnFinished = rememberUpdatedState(onValueChangeFinished)

    Box(
        modifier
            .height(touchH)
            .onSizeChanged { widthPx = it.width }
            .pointerInput(enabled, valueRange) {
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    fun emitAt(x: Float) {
                        val half = thumbPx / 2f
                        val usable = (widthPx.toFloat() - thumbPx).coerceAtLeast(1f)
                        val f = ((x - half) / usable).coerceIn(0f, 1f)
                        latestOnChange.value(valueRange.start + f * span)
                    }
                    down.consume()
                    emitAt(down.position.x)
                    try {
                        while (true) {
                            val ev = awaitPointerEvent()
                            val p = ev.changes.firstOrNull { it.id == down.id } ?: break
                            if (!p.pressed) break
                            p.consume()
                            emitAt(p.position.x)
                        }
                    } finally {
                        latestOnFinished.value?.invoke()
                    }
                }
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .fillMaxWidth()
                .height(trackH)
                .clip(CircleShape)
                .background(if (enabled) Line else Surf2),
        )
        Box(
            Modifier
                .fillMaxWidth(frac)
                .height(trackH)
                .clip(CircleShape)
                .background(if (enabled) Ink else Line),
        )
        if (widthPx > 0) {
            val travel = (widthPx - thumbPx).coerceAtLeast(0f)
            Box(
                Modifier
                    .offset { IntOffset((travel * frac).roundToInt(), 0) }
                    .size(thumbSize)
                    .clip(CircleShape)
                    .background(if (enabled) Ink else Line)
                    .border(if (slim) 1.dp else 1.5.dp, Bg, CircleShape),
            )
        }
    }
}

/** Alias ramping untuk mode tampil layar. */
@Composable
fun SlimSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    enabled: Boolean = true,
    onValueChangeFinished: (() -> Unit)? = null,
) = CleanSlider(
    value = value,
    onValueChange = onValueChange,
    modifier = modifier,
    valueRange = valueRange,
    enabled = enabled,
    slim = true,
    onValueChangeFinished = onValueChangeFinished,
)
