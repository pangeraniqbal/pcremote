package com.pcremote

import android.content.res.Configuration
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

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

/** Tombol besar (ikon + label). Dipakai di semua halaman Tools supaya konsisten dan mudah ditekan. */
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
    val bg = if (active) Ink else Surf
    val fg = if (active) Bg else if (danger) Danger else Ink
    Column(
        modifier = modifier
            .heightIn(min = 68.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(bg)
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
            .padding(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, tint = fg, modifier = Modifier.size(26.dp))
        Spacer(Modifier.height(6.dp))
        Text(
            label, color = fg, fontSize = 14.sp, lineHeight = 17.sp, fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
        )
        if (sub != null) Text(
            sub, color = if (active) Bg.copy(alpha = 0.7f) else Muted, fontSize = 11.sp,
            textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
fun CircleBtn(icon: ImageVector, size: Dp = 64.dp, filled: Boolean = false, onClick: () -> Unit) {
    val hf = LocalHapticFeedback.current
    Box(
        Modifier
            .size(size)
            .clip(CircleShape)
            .background(if (filled) Ink else Surf2)
            .clickable {
                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, null, tint = if (filled) Bg else Ink, modifier = Modifier.size(size * 0.5f))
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
    Box(
        modifier
            .height(if (compact) 30.dp else 40.dp)
            .clip(RoundedCornerShape(if (compact) 15.dp else 20.dp))
            .background(if (selected) Ink else unselectedBg)
            .clickable(onClick = onClick)
            .padding(horizontal = if (compact) 12.dp else 18.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = if (selected) Bg else Ink,
            fontSize = if (compact) 12.sp else 14.sp,
            fontWeight = FontWeight.Medium,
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
