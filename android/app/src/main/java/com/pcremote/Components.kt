package com.pcremote

import android.content.res.Configuration
import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.exclude
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.abs

@Composable
fun isLandscape(): Boolean = LocalConfiguration.current.orientation == Configuration.ORIENTATION_LANDSCAPE

@Composable
fun isScreenActive(): Boolean = Core.conn.screenStream.collectAsStateWithLifecycle().value

/** True hanya saat layar lebar penuh tersedia (landscape tanpa split tampilan layar PC). */
@Composable
fun isWideLayout(): Boolean = isLandscape() && !isScreenActive()

/** True saat panel kanan landscape 44% sedang aktif (butuh spacing & font lebih ringkas agar tidak terpotong). */
@Composable
fun isNarrowPane(): Boolean = isLandscape() && isScreenActive()

/** True saat ruang vertikal lebih ringkas (landscape atau tampilan layar PC sedang aktif). */
@Composable
fun isCompactChrome(): Boolean = isLandscape() || isScreenActive()

/** Modifier kartu V2 — secara bawaan tanpa garis tepi di atas kanvas hitam OLED #000000. */
fun Modifier.surfaceCard(
    radius: Dp = 20.dp,
    bg: Color = Surf,
    showBorder: Boolean = false,
    borderColor: Color = CardBorder,
): Modifier {
    val shape = RoundedCornerShape(radius)
    return this
        .clip(shape)
        .background(bg)
        .let { if (showBorder) it.border(1.dp, borderColor, shape) else it }
}

/** Kartu daftar terkelompok ala iOS (#1C1C1E tanpa border). */
@Composable
fun GroupedCard(
    modifier: Modifier = Modifier,
    radius: Dp = 16.dp,
    bg: Color = Surf,
    content: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(radius))
            .background(bg),
        content = content,
    )
}

/** Garis pemisah inset 1dp di dalam kartu grup. */
@Composable
fun InsetDivider(
    startInset: Dp = 16.dp,
    endInset: Dp = 0.dp,
    color: Color = Surf2,
) {
    Box(
        Modifier
            .fillMaxWidth()
            .padding(start = startInset, end = endInset)
            .height(1.dp)
            .background(color),
    )
}

/** Header kategori kecil (13sp SemiBold Muted). */
@Composable
fun V2SectionLabel(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        color = Muted,
        fontSize = 13.sp,
        fontWeight = FontWeight.SemiBold,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = modifier,
    )
}

/** Interaksi sentuh lembut (scale 0.95× dengan spring cepat) untuk seluruh tombol & kartu V2. */
@Composable
fun rememberPressInteraction(pressedScale: Float = 0.95f): Pair<MutableInteractionSource, Float> {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) pressedScale else 1f,
        animationSpec = spring(dampingRatio = 0.74f, stiffness = 640f),
        label = "pressScale",
    )
    return interaction to scale
}

fun Modifier.scaleLayer(scale: Float): Modifier = graphicsLayer {
    scaleX = scale
    scaleY = scale
}

/** Segmented control V2 dengan pil indikator geser halus (#1C1C1E / #000000 track + #48484A active pill). */
@Composable
fun V2SegmentedControl(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
    height: Dp = 44.dp,
    trackBg: Color = Surf,
    fontSize: TextUnit = 14.sp,
) {
    val hf = LocalHapticFeedback.current
    val count = options.size.coerceAtLeast(1)
    val safeIdx = selectedIndex.coerceIn(0, count - 1)
    BoxWithConstraints(
        modifier = modifier
            .height(height)
            .clip(RoundedCornerShape(12.dp))
            .background(trackBg)
            .padding(4.dp),
    ) {
        val segW = maxWidth / count
        val thumbX by animateDpAsState(
            targetValue = segW * safeIdx,
            animationSpec = spring(dampingRatio = 0.84f, stiffness = 520f),
            label = "segThumbX",
        )
        Box(
            Modifier
                .offset(x = thumbX)
                .width(segW)
                .fillMaxHeight()
                .clip(RoundedCornerShape(9.dp))
                .background(SegActive),
        )
        Row(
            Modifier.fillMaxSize(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            options.forEachIndexed { idx, label ->
                val sel = idx == safeIdx
                val textColor by animateColorAsState(
                    targetValue = if (sel) Ink else Muted,
                    animationSpec = tween(160),
                    label = "segTxt",
                )
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(9.dp))
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {
                            if (!sel) {
                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                onSelect(idx)
                            }
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        color = textColor,
                        fontSize = fontSize,
                        fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

/** Tombol switch iOS V2: 48×28dp, track hijau #30D158 saat ON, #3A3A3C saat OFF, knob putih 24dp. */
@Composable
fun IosSwitch(
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
) {
    val hf = LocalHapticFeedback.current
    val trackColor by animateColorAsState(
        targetValue = if (checked) Good else Line,
        animationSpec = tween(160),
        label = "iosSwitchTrack",
    )
    val thumbOffset by animateDpAsState(
        targetValue = if (checked) 22.dp else 2.dp,
        animationSpec = tween(160),
        label = "iosSwitchThumb",
    )
    Box(
        modifier = modifier
            .size(width = 48.dp, height = 28.dp)
            .clip(CircleShape)
            .background(trackColor)
            .clickable(
                indication = null,
                interactionSource = remember { MutableInteractionSource() },
            ) {
                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onCheckedChange(!checked)
            },
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            Modifier
                .offset(x = thumbOffset)
                .size(24.dp)
                .clip(CircleShape)
                .background(Color.White),
        )
    }
}

/** Tombol ikon bundar V2 (Header, Back, Flash, Mixer) dengan transisi warna & press-scale halus. */
@Composable
fun V2IconCircleBtn(
    icon: ImageVector,
    contentDescription: String?,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    size: Dp = 44.dp,
    iconSize: Dp = 22.dp,
    active: Boolean = false,
    bg: Color = Surf,
    tint: Color = Ink,
) {
    val hf = LocalHapticFeedback.current
    val (interaction, scale) = rememberPressInteraction(0.92f)
    val animBg by animateColorAsState(if (active) Accent else bg, tween(160), label = "iconCircleBg")
    val animTint by animateColorAsState(if (active) Ink else tint, tween(160), label = "iconCircleTint")
    Box(
        modifier = modifier
            .scaleLayer(scale)
            .size(size)
            .clip(CircleShape)
            .background(animBg)
            .clickable(interactionSource = interaction, indication = LocalIndication.current) {
                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription, tint = animTint, modifier = Modifier.size(iconSize))
    }
}

/** Field teks bersih gaya V2 (#1C1C1E atau #2C2C2E, radius 14dp). */
@Composable
fun V2TextField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    modifier: Modifier = Modifier,
    bg: Color = Surf,
    height: Dp = 48.dp,
    singleLine: Boolean = true,
    fontSize: TextUnit = 15.sp,
    keyboardOptions: KeyboardOptions = KeyboardOptions.Default,
    keyboardActions: KeyboardActions = KeyboardActions.Default,
    trailing: (@Composable () -> Unit)? = null,
) {
    Row(
        modifier = modifier
            .height(height)
            .clip(RoundedCornerShape(14.dp))
            .background(bg)
            .padding(horizontal = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Box(Modifier.weight(1f), contentAlignment = Alignment.CenterStart) {
            if (value.isEmpty()) {
                Text(placeholder, color = Muted, fontSize = fontSize, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            BasicTextField(
                value = value,
                onValueChange = onValueChange,
                singleLine = singleLine,
                textStyle = TextStyle(color = Ink, fontSize = fontSize, fontWeight = FontWeight.Normal),
                cursorBrush = SolidColor(AccentTint),
                keyboardOptions = keyboardOptions,
                keyboardActions = keyboardActions,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        trailing?.invoke()
    }
}

/**
 * Host overlay di dalam jendela utama MainActivity sehingga Bottom Sheet & Alert Dialog
 * selalu menerima WindowInsets asli Android 15/16 (gesture/3-tombol nav bar, cutout, dan keyboard IME)
 * tanpa pernah terpotong di bawah seperti Dialog terpisah.
 */
internal class OverlayEntry(
    val id: Long,
    val content: MutableState<@Composable () -> Unit>,
)

internal class OverlayHostState {
    val entries = mutableStateListOf<OverlayEntry>()
    private var nextId = 0L
    fun allocId(): Long = ++nextId
}

internal val LocalOverlayHost = staticCompositionLocalOf<OverlayHostState?> { null }

@Composable
internal fun AppOverlayHost(host: OverlayHostState) {
    host.entries.forEach { entry ->
        key(entry.id) {
            entry.content.value()
        }
    }
}

@Composable
private fun HostOverlay(content: @Composable () -> Unit) {
    val host = LocalOverlayHost.current
    if (host == null) {
        content()
        return
    }
    val entry = remember(host) { OverlayEntry(host.allocId(), mutableStateOf(content)) }
    entry.content.value = content
    DisposableEffect(host, entry) {
        host.entries.add(entry)
        onDispose { host.entries.remove(entry) }
    }
}

/**
 * Bottom Sheet V2 (#242426, sudut atas 24dp, pegangan garis putih snap-smooth).
 * - Geser ke atas sedikit -> langsung meluas mulus hingga mentok atas.
 * - Geser ke bawah sedikit -> langsung meluncur turun dan menutup.
 * - Ketuk ganda garis putih -> toggle ukuran penuh / normal.
 * Aman 100% di atas navigation bar & keyboard IME pada portrait maupun landscape.
 */
@Composable
fun V2BottomSheet(
    onDismiss: () -> Unit,
    scrollable: Boolean = true,
    content: @Composable ColumnScope.() -> Unit,
) {
    val latestDismiss = rememberUpdatedState(onDismiss)
    HostOverlay {
        val hf = LocalHapticFeedback.current
        val density = LocalDensity.current
        val scope = rememberCoroutineScope()

        var entered by remember { mutableStateOf(false) }
        var closing by remember { mutableStateOf(false) }
        var expanded by remember { mutableStateOf(false) }
        var dragging by remember { mutableStateOf(false) }
        var measuredNaturalPx by remember { mutableFloatStateOf(0f) }
        var dragTotalPx by remember { mutableFloatStateOf(0f) }
        var lastDragDy by remember { mutableFloatStateOf(0f) }

        fun dismissSmooth() {
            if (closing) return
            closing = true
            scope.launch {
                delay(165L)
                latestDismiss.value()
            }
        }

        BackHandler(onBack = { dismissSmooth() })
        LaunchedEffect(Unit) { entered = true }

        val snapUpPx = with(density) { 28.dp.toPx() }
        val snapDownPx = with(density) { 28.dp.toPx() }
        val instantExpandPx = with(density) { 42.dp.toPx() }
        val instantClosePx = with(density) { 78.dp.toPx() }
        val maxPullUpPx = with(density) { 18.dp.toPx() }
        val dimRangePx = with(density) { 240.dp.toPx() }.coerceAtLeast(1f)

        val visualDragPx = when {
            dragTotalPx >= 0f -> dragTotalPx
            !expanded -> (dragTotalPx * 0.25f).coerceAtLeast(-maxPullUpPx)
            else -> (dragTotalPx * 0.12f).coerceAtLeast(-maxPullUpPx * 0.5f)
        }

        val backdropTarget = if (entered && !closing) {
            (1f - (dragTotalPx.coerceAtLeast(0f) / dimRangePx).coerceIn(0f, 0.72f))
        } else {
            0f
        }
        val backdropAlpha by animateFloatAsState(
            targetValue = backdropTarget,
            animationSpec = tween(if (dragging) 0 else 170, easing = FastOutSlowInEasing),
            label = "sheetBackdrop",
        )
        val enterOffsetPx by animateFloatAsState(
            targetValue = if (entered && !closing) 0f else with(density) { 76.dp.toPx() },
            animationSpec = tween(if (closing) 160 else 210, easing = FastOutSlowInEasing),
            label = "sheetEnterSlide",
        )
        val animatedDragPx by animateFloatAsState(
            targetValue = if (closing) with(density) { 420.dp.toPx() } else visualDragPx,
            animationSpec = if (dragging) tween(0) else spring(dampingRatio = 0.86f, stiffness = 460f),
            label = "sheetDragSlide",
        )
        val grabberWidth by animateDpAsState(
            targetValue = if (dragging) 52.dp else 40.dp,
            animationSpec = spring(dampingRatio = 0.76f, stiffness = 540f),
            label = "grabberW",
        )
        val grabberColor by animateColorAsState(
            targetValue = if (dragging) Color(0xEBFFFFFF) else Color(0x9EFFFFFF),
            animationSpec = tween(140),
            label = "grabberCol",
        )

        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.65f * backdropAlpha))
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = { dismissSmooth() },
                ),
        ) {
            BoxWithConstraints(
                Modifier
                    .fillMaxSize()
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
                    .windowInsetsPadding(WindowInsets.ime.exclude(WindowInsets.navigationBars)),
                contentAlignment = Alignment.BottomCenter,
            ) {
                val maxSheetH = maxHeight
                val initialMaxH = if (scrollable) {
                    val pref = (maxHeight * 0.76f).coerceAtLeast(280.dp.coerceAtMost(maxSheetH))
                    minOf(maxSheetH, pref)
                } else {
                    val pref = (maxHeight * 0.72f).coerceAtLeast(240.dp.coerceAtMost(maxSheetH))
                    minOf(maxSheetH, pref)
                }
                LaunchedEffect(maxSheetH) {
                    if (!dragging) {
                        dragTotalPx = 0f
                    }
                }
                val naturalDp = with(density) {
                    if (measuredNaturalPx > 0f) measuredNaturalPx.toDp().coerceAtMost(maxSheetH) else initialMaxH
                }
                val animatedExpandedH by animateDpAsState(
                    targetValue = if (expanded) maxSheetH else naturalDp,
                    animationSpec = spring(dampingRatio = 0.88f, stiffness = 380f),
                    label = "sheetExpandH",
                )
                val sheetSizeMod = if (expanded) {
                    Modifier.height(animatedExpandedH)
                } else {
                    Modifier.heightIn(max = initialMaxH)
                }

                Column(
                    Modifier
                        .fillMaxWidth()
                        .widthIn(max = 560.dp)
                        .then(sheetSizeMod)
                        .onSizeChanged { sz ->
                            if (!expanded && !dragging && sz.height > 0) {
                                measuredNaturalPx = sz.height.toFloat()
                            }
                        }
                        .graphicsLayer {
                            translationY = enterOffsetPx + animatedDragPx
                            alpha = if (closing) backdropAlpha else (0.25f + 0.75f * backdropAlpha).coerceIn(0f, 1f)
                        }
                        .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                        .background(SurfClick)
                        .clickable(
                            indication = null,
                            interactionSource = remember { MutableInteractionSource() },
                            onClick = {},
                        )
                        .windowInsetsPadding(WindowInsets.navigationBars.only(WindowInsetsSides.Bottom))
                        .padding(start = 16.dp, end = 16.dp, bottom = 18.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    // Garis pegangan putih snap-smooth: geser atas sedikit = mentok atas, geser bawah sedikit = tutup
                    Box(
                        Modifier
                            .fillMaxWidth()
                            .pointerInput(Unit) {
                                detectTapGestures(
                                    onDoubleTap = {
                                        hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                        expanded = !expanded
                                    },
                                )
                            }
                            .pointerInput(snapUpPx, snapDownPx, instantExpandPx, instantClosePx) {
                                var acted = false
                                detectVerticalDragGestures(
                                    onDragStart = {
                                        dragging = true
                                        acted = false
                                        dragTotalPx = 0f
                                        lastDragDy = 0f
                                    },
                                    onVerticalDrag = { change, dragAmount ->
                                        change.consume()
                                        if (acted || closing) return@detectVerticalDragGestures
                                        lastDragDy = dragAmount
                                        dragTotalPx += dragAmount
                                        if (!expanded && dragTotalPx <= -instantExpandPx) {
                                            acted = true
                                            dragging = false
                                            dragTotalPx = 0f
                                            hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            expanded = true
                                        } else if (dragTotalPx >= instantClosePx) {
                                            acted = true
                                            dragging = false
                                            hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            dismissSmooth()
                                        }
                                    },
                                    onDragEnd = {
                                        dragging = false
                                        if (acted || closing) {
                                            dragTotalPx = 0f
                                            return@detectVerticalDragGestures
                                        }
                                        val flickUp = lastDragDy <= -with(density) { 8.dp.toPx() }
                                        val flickDown = lastDragDy >= with(density) { 8.dp.toPx() }
                                        when {
                                            dragTotalPx >= snapDownPx || (flickDown && dragTotalPx > 0f) -> {
                                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                dismissSmooth()
                                            }
                                            !expanded && (dragTotalPx <= -snapUpPx || (flickUp && dragTotalPx < 0f)) -> {
                                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                dragTotalPx = 0f
                                                expanded = true
                                            }
                                            else -> {
                                                dragTotalPx = 0f
                                            }
                                        }
                                    },
                                    onDragCancel = {
                                        dragging = false
                                        acted = false
                                        dragTotalPx = 0f
                                    },
                                )
                            }
                            .padding(top = 10.dp, bottom = 14.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier
                                .size(width = grabberWidth, height = 5.dp)
                                .clip(CircleShape)
                                .background(grabberColor),
                        )
                    }
                    if (scrollable) {
                        Column(
                            Modifier.fillMaxWidth().weight(1f, fill = false).verticalScroll(rememberScrollState()),
                            content = content,
                        )
                    } else {
                        Column(
                            Modifier.fillMaxWidth().weight(1f, fill = false),
                            content = content,
                        )
                    }
                }
            }
        }
    }
}

/** Dialog konfirmasi terpusat V2 (hanya untuk aksi destruktif seperti Matikan Wi-Fi / Lupakan PC / Shutdown). */
@Composable
fun V2AlertDialog(
    title: String,
    message: String,
    confirmLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
    cancelLabel: String = "Cancel",
    confirmColor: Color = DangerFill,
) {
    val hf = LocalHapticFeedback.current
    val latestDismiss = rememberUpdatedState(onDismiss)
    val latestConfirm = rememberUpdatedState(onConfirm)
    HostOverlay {
        BackHandler(onBack = { latestDismiss.value() })
        var entered by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) { entered = true }
        val backdropAlpha by animateFloatAsState(
            targetValue = if (entered) 1f else 0f,
            animationSpec = tween(160, easing = FastOutSlowInEasing),
            label = "dlgBackdrop",
        )
        val dlgScale by animateFloatAsState(
            targetValue = if (entered) 1f else 0.94f,
            animationSpec = spring(dampingRatio = 0.82f, stiffness = 580f),
            label = "dlgScale",
        )
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0xA6000000).copy(alpha = 0.65f * backdropAlpha))
                .clickable(
                    indication = null,
                    interactionSource = remember { MutableInteractionSource() },
                    onClick = { latestDismiss.value() },
                )
                .windowInsetsPadding(WindowInsets.safeDrawing.union(WindowInsets.ime)),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                Modifier
                    .padding(horizontal = 24.dp, vertical = 16.dp)
                    .widthIn(max = 340.dp)
                    .fillMaxWidth()
                    .graphicsLayer {
                        scaleX = dlgScale
                        scaleY = dlgScale
                        alpha = backdropAlpha
                    }
                    .clip(RoundedCornerShape(24.dp))
                    .background(SurfClick)
                    .clickable(
                        indication = null,
                        interactionSource = remember { MutableInteractionSource() },
                        onClick = {},
                    )
                    .verticalScroll(rememberScrollState())
                    .padding(20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(title, color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Text(message, color = Muted, fontSize = 14.sp, lineHeight = 20.sp)
                Spacer(Modifier.height(4.dp))
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Box(
                        Modifier
                            .weight(1f)
                            .height(48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Surf2)
                            .clickable { latestDismiss.value() },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(cancelLabel, color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    }
                    Box(
                        Modifier
                            .weight(1f)
                            .height(48.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(confirmColor)
                            .clickable {
                                hf.performHapticFeedback(HapticFeedbackType.LongPress)
                                latestConfirm.value()
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(confirmLabel, color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

/** Tombol besar V2 (ikon + label + opsional sublabel). Borderless #1C1C1E, #0A6CDB saat aktif. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun Tile(
    label: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    sub: String? = null,
    danger: Boolean = false,
    warn: Boolean = false,
    radius: Dp = 18.dp,
    onLong: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val hf = LocalHapticFeedback.current
    val (interaction, scale) = rememberPressInteraction(0.95f)
    val shape = RoundedCornerShape(radius)
    val bg by animateColorAsState(if (active) Accent else Surf, tween(160), label = "tileBg")
    val fg by animateColorAsState(
        when {
            active -> Ink
            danger -> Danger
            warn -> Warn
            else -> Ink
        },
        tween(160),
        label = "tileFg",
    )
    Column(
        modifier = modifier
            .scaleLayer(scale)
            .heightIn(min = 64.dp)
            .clip(shape)
            .background(bg)
            .combinedClickable(
                interactionSource = interaction,
                indication = LocalIndication.current,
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
            label,
            color = fg,
            fontSize = 13.5.sp,
            lineHeight = 16.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (sub != null) {
            Spacer(Modifier.height(2.dp))
            Text(
                sub,
                color = if (active) Ink.copy(alpha = 0.8f) else Muted,
                fontSize = 11.5.sp,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Tombol lingkaran V2: filled = biru #0A6CDB, unfilled = #1C1C1E borderless, dengan press-scale interaktif. */
@Composable
fun CircleBtn(icon: ImageVector, size: Dp = 64.dp, filled: Boolean = false, onClick: () -> Unit) {
    val hf = LocalHapticFeedback.current
    val (interaction, scale) = rememberPressInteraction(0.92f)
    val bg by animateColorAsState(if (filled) Accent else Surf, tween(160), label = "circleBtnBg")
    Box(
        Modifier
            .scaleLayer(scale)
            .size(size)
            .clip(CircleShape)
            .background(bg)
            .clickable(interactionSource = interaction, indication = LocalIndication.current) {
                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, null, tint = Ink, modifier = Modifier.size(size * 0.44f))
    }
}

/** Chip pil filter V2 (CircleShape, #0A6CDB saat aktif, #1C1C1E borderless saat tidak aktif). */
@Composable
fun Pill(
    text: String,
    selected: Boolean,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    unselectedBg: Color = Surf,
    onClick: () -> Unit,
) {
    val (interaction, scale) = rememberPressInteraction(0.94f)
    val bg by animateColorAsState(if (selected) Accent else unselectedBg, tween(160), label = "pillBg")
    val fg by animateColorAsState(if (selected) Ink else ChipText, tween(160), label = "pillFg")
    Box(
        modifier
            .scaleLayer(scale)
            .height(if (compact) 32.dp else 38.dp)
            .clip(CircleShape)
            .background(bg)
            .clickable(interactionSource = interaction, indication = LocalIndication.current, onClick = onClick)
            .padding(horizontal = if (compact) 14.dp else 18.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text,
            color = fg,
            fontSize = if (compact) 12.5.sp else 14.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
fun Header(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.headlineSmall,
        color = Ink,
        fontWeight = FontWeight.Bold,
        modifier = modifier.padding(vertical = 10.dp),
    )
}

/**
 * Slider pil V2 bergaya iOS (scroll-safe):
 * - Track abu #3A3A3C, fill aktif biru #0A6CDB, sudut penuh (CircleShape), tanpa tonjolan thumb.
 * - Mengabaikan geseran vertikal (verticalScroll) & fling-stop sehingga tidak pernah berubah tanpa sengaja saat scroll halaman.
 * - Hanya berubah saat drag horizontal yang jelas atau ketuk cepat bersih (< 280 ms tanpa gerakan vertikal).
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
    var dragging by remember { mutableStateOf(false) }
    val baseTrackH = if (slim) 7.dp else 8.dp
    val trackH by animateDpAsState(
        targetValue = if (dragging) baseTrackH + 3.dp else baseTrackH,
        animationSpec = spring(dampingRatio = 0.78f, stiffness = 540f),
        label = "sliderTrackH",
    )
    val touchH = if (slim) 22.dp else 28.dp
    val latestOnChange = rememberUpdatedState(onValueChange)
    val latestOnFinished = rememberUpdatedState(onValueChangeFinished)

    Box(
        modifier
            .height(touchH)
            .onSizeChanged { widthPx = it.width }
            .pointerInput(enabled, valueRange) {
                if (!enabled) return@pointerInput
                val slop = viewConfiguration.touchSlop
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = true)
                    val startPos = down.position
                    val downTime = down.uptimeMillis
                    var committed = false
                    var cancelledByVertical = false
                    fun emitAt(x: Float) {
                        val usable = widthPx.toFloat().coerceAtLeast(1f)
                        val f = (x / usable).coerceIn(0f, 1f)
                        latestOnChange.value(valueRange.start + f * span)
                    }
                    try {
                        while (true) {
                            val ev = awaitPointerEvent()
                            val p = ev.changes.firstOrNull { it.id == down.id } ?: break
                            if (!p.pressed) {
                                // Ketuk cepat bersih (bukan scroll vertikal & bukan fling-stop)
                                if (!committed && !cancelledByVertical && !p.isConsumed) {
                                    val dx = abs(p.position.x - startPos.x)
                                    val dy = abs(p.position.y - startPos.y)
                                    val elapsed = p.uptimeMillis - downTime
                                    if (dx < slop * 0.6f && dy < slop * 0.6f && elapsed < 240L) {
                                        p.consume()
                                        emitAt(p.position.x)
                                        latestOnFinished.value?.invoke()
                                    }
                                }
                                break
                            }
                            if (!committed) {
                                if (p.isConsumed) {
                                    cancelledByVertical = true
                                    break
                                }
                                val dx = abs(p.position.x - startPos.x)
                                val dy = abs(p.position.y - startPos.y)
                                if (dy > slop * 0.75f && dy > dx) {
                                    // Gerakan scroll vertikal -> biarkan tidak dikonsumsi untuk parent scroll
                                    cancelledByVertical = true
                                    break
                                }
                                if (dx > slop && dx > dy * 1.25f) {
                                    committed = true
                                    dragging = true
                                    p.consume()
                                    emitAt(p.position.x)
                                }
                            } else {
                                p.consume()
                                emitAt(p.position.x)
                            }
                        }
                    } finally {
                        if (committed) {
                            dragging = false
                            latestOnFinished.value?.invoke()
                        }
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
                .background(if (enabled) Accent else Line),
        )
    }
}

/** Alias ramping untuk mode tampil layar / kartu padat. */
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
