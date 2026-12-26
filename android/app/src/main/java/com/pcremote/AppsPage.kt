package com.pcremote

import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Base64
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.PagerState
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.Remove
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private const val PAGE_COLS = 3
private const val PAGE_ROWS = 3
private const val LIVE_FOLDER_KEY = "__LIVE__"
private val APP_QUICK_FOLDERS = listOf("Work", "Coding", "Design", "Media", "Gaming")

private val iconBmpCache = java.util.concurrent.ConcurrentHashMap<String, ImageBitmap>()

private fun decodeAppIcon(b64: String): ImageBitmap? {
    if (b64.isBlank()) return null
    iconBmpCache[b64]?.let { return it }
    return runCatching {
        val bytes = Base64.decode(b64, Base64.DEFAULT)
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
        if (bmp != null) {
            if (iconBmpCache.size > 240) iconBmpCache.clear()
            iconBmpCache[b64] = bmp
        }
        bmp
    }.getOrNull()
}

@Composable
private fun AppIconBadge(app: AppItem, size: Dp = 46.dp, fontSize: TextUnit = 18.sp) {
    val cached = remember(app.icon) { if (app.icon.isBlank()) null else iconBmpCache[app.icon] }
    val bmp by produceState(initialValue = cached, key1 = app.icon) {
        if (app.icon.isBlank()) {
            value = null
        } else if (value == null) {
            value = withContext(Dispatchers.Default) { decodeAppIcon(app.icon) }
        }
    }
    val rad = if (size <= 38.dp) 10.dp else 13.dp
    val img = bmp
    if (img != null) {
        Image(
            bitmap = img,
            contentDescription = app.name,
            modifier = Modifier.size(size).clip(RoundedCornerShape(rad)),
            contentScale = ContentScale.Fit,
        )
    } else {
        Box(
            Modifier.size(size).clip(RoundedCornerShape(rad)).background(Surf2),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                app.name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?",
                color = Ink,
                fontSize = fontSize,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

@Composable
private fun PageDots(count: Int, current: Int, modifier: Modifier = Modifier) {
    if (count <= 1) return
    Row(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(5.dp, Alignment.CenterHorizontally),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        repeat(count) { i ->
            val sel = i == current
            val dotW by animateDpAsState(
                targetValue = if (sel) 16.dp else 5.dp,
                animationSpec = spring(dampingRatio = 0.78f, stiffness = 520f),
                label = "pageDotW",
            )
            val dotCol by animateColorAsState(if (sel) AccentTint else Line, tween(170), label = "pageDotCol")
            Box(
                Modifier
                    .height(5.dp)
                    .width(dotW)
                    .clip(CircleShape)
                    .background(dotCol),
            )
        }
    }
}

/**
 * Grid adaptif V2 (3×3 Portrait, 4×2 Landscape, 3×2 Landscape+Layar) dengan ubin "+ Tambah" di sel terakhir + drag-and-drop lintas slide.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun <T> PagedLauncherGrid(
    items: List<T>,
    keyOf: (T) -> String,
    pagerState: PagerState,
    reordering: Boolean,
    modifier: Modifier = Modifier,
    cols: Int = PAGE_COLS,
    rows: Int = PAGE_ROWS,
    gap: Dp = 10.dp,
    tileRadius: Dp = 20.dp,
    showAddTile: Boolean = true,
    onTap: (T) -> Unit,
    onLongTap: (T) -> Unit,
    onAddClick: () -> Unit,
    onReorder: (List<T>) -> Unit,
    tileContent: @Composable (item: T, isGhost: Boolean) -> Unit,
) {
    val hf = LocalHapticFeedback.current
    val density = LocalDensity.current
    val working = remember { mutableStateListOf<T>() }
    var draggingKey by remember { mutableStateOf<String?>(null) }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    var fingerPos by remember { mutableStateOf(Offset.Zero) }
    var edgeDir by remember { mutableIntStateOf(0) }

    val safeCols = cols.coerceIn(1, 4)
    val safeRows = rows.coerceIn(1, PAGE_ROWS)
    val pageSize = safeCols * safeRows
    val shown = if (draggingKey != null) working else items
    val totalSlots = if (reordering || !showAddTile) shown.size else shown.size + 1
    val pageCount = maxOf(1, (totalSlots + pageSize - 1) / pageSize)

    val latestItems = rememberUpdatedState(items)
    val latestKeyOf = rememberUpdatedState(keyOf)
    val latestOnReorder = rememberUpdatedState(onReorder)
    val latestPageCount = rememberUpdatedState(pageCount)
    val latestCols = rememberUpdatedState(safeCols)
    val latestRows = rememberUpdatedState(safeRows)

    LaunchedEffect(reordering) {
        if (!reordering) {
            draggingKey = null
            edgeDir = 0
        }
    }

    LaunchedEffect(pageCount, draggingKey) {
        if (draggingKey == null && pagerState.currentPage >= pageCount) {
            pagerState.scrollToPage((pageCount - 1).coerceAtLeast(0))
        }
    }

    // Pindah slide otomatis saat menyeret tombol ke tepi kiri/kanan pada mode susun
    LaunchedEffect(draggingKey, edgeDir, pageSize) {
        val dKey = draggingKey ?: return@LaunchedEffect
        if (edgeDir == 0) return@LaunchedEffect
        while (draggingKey == dKey && edgeDir != 0) {
            delay(420L)
            if (draggingKey != dKey || edgeDir == 0) break
            val cur = pagerState.currentPage
            val maxPage = (latestPageCount.value - 1).coerceAtLeast(0)
            val next = (cur + edgeDir).coerceIn(0, maxPage)
            if (next == cur) break
            val curPageSize = latestCols.value * latestRows.value
            val fromIdx = working.indexOfFirst { latestKeyOf.value(it) == dKey }
            if (fromIdx >= 0 && working.isNotEmpty()) {
                val targetIdx = if (edgeDir > 0) {
                    (next * curPageSize).coerceAtMost(working.lastIndex)
                } else {
                    (next * curPageSize + curPageSize - 1).coerceAtMost(working.lastIndex)
                }
                if (targetIdx != fromIdx) {
                    val movedItem = working.removeAt(fromIdx)
                    working.add(targetIdx, movedItem)
                }
            }
            hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            pagerState.animateScrollToPage(next)
            delay(180L)
        }
    }

    val dragMod = if (reordering) {
        Modifier.pointerInput(Unit) {
            detectDragGestures(
                onDragStart = { startOffset ->
                    val w = boxSize.width.toFloat()
                    val h = boxSize.height.toFloat()
                    if (w <= 0f || h <= 0f) return@detectDragGestures
                    val cCnt = latestCols.value
                    val rCnt = latestRows.value
                    val pSz = cCnt * rCnt
                    val col = (startOffset.x / (w / cCnt)).toInt().coerceIn(0, cCnt - 1)
                    val row = (startOffset.y / (h / rCnt)).toInt().coerceIn(0, rCnt - 1)
                    val idx = pagerState.currentPage * pSz + row * cCnt + col
                    val listNow = latestItems.value
                    if (idx !in listNow.indices) return@detectDragGestures
                    working.clear()
                    working.addAll(listNow)
                    draggingKey = latestKeyOf.value(working[idx])
                    fingerPos = startOffset
                    edgeDir = 0
                    hf.performHapticFeedback(HapticFeedbackType.LongPress)
                },
                onDrag = { change, dragAmount ->
                    val dKey = draggingKey ?: return@detectDragGestures
                    change.consume()
                    fingerPos += dragAmount
                    val w = boxSize.width.toFloat()
                    val h = boxSize.height.toFloat()
                    if (w <= 0f || h <= 0f) return@detectDragGestures

                    val edgeMargin = w * 0.11f
                    edgeDir = when {
                        fingerPos.x < edgeMargin && pagerState.currentPage > 0 -> -1
                        fingerPos.x > w - edgeMargin && pagerState.currentPage < latestPageCount.value - 1 -> 1
                        else -> 0
                    }

                    val cCnt = latestCols.value
                    val rCnt = latestRows.value
                    val pSz = cCnt * rCnt
                    val col = (fingerPos.x / (w / cCnt)).toInt().coerceIn(0, cCnt - 1)
                    val row = (fingerPos.y / (h / rCnt)).toInt().coerceIn(0, rCnt - 1)
                    val fromIdx = working.indexOfFirst { latestKeyOf.value(it) == dKey }
                    if (fromIdx >= 0 && working.isNotEmpty()) {
                        val targetIdx = (pagerState.currentPage * pSz + row * cCnt + col).coerceIn(0, working.lastIndex)
                        if (targetIdx != fromIdx) {
                            val movedItem = working.removeAt(fromIdx)
                            working.add(targetIdx, movedItem)
                            hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                    }
                },
                onDragEnd = {
                    val dKey = draggingKey
                    val snap = working.toList()
                    draggingKey = null
                    edgeDir = 0
                    if (dKey != null) latestOnReorder.value(snap)
                },
                onDragCancel = {
                    val dKey = draggingKey
                    val snap = working.toList()
                    draggingKey = null
                    edgeDir = 0
                    if (dKey != null) latestOnReorder.value(snap)
                },
            )
        }
    } else {
        Modifier
    }

    val shape = RoundedCornerShape(tileRadius)
    Box(
        modifier
            .onSizeChanged { boxSize = it }
            .then(dragMod),
    ) {
        HorizontalPager(
            state = pagerState,
            userScrollEnabled = !reordering,
            pageSpacing = 12.dp,
            modifier = Modifier.fillMaxSize(),
        ) { page ->
            val start = page * pageSize
            Column(
                Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(gap),
            ) {
                for (r in 0 until safeRows) {
                    Row(
                        Modifier.weight(1f).fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(gap),
                    ) {
                        for (c in 0 until safeCols) {
                            val idx = start + r * safeCols + c
                            if (idx in shown.indices) {
                                val item = shown[idx]
                                val isDraggingThis = draggingKey == keyOf(item)
                                if (isDraggingThis) {
                                    Box(
                                        Modifier
                                            .weight(1f)
                                            .fillMaxHeight()
                                            .clip(shape)
                                            .background(Surf2.copy(alpha = 0.35f))
                                            .border(1.dp, AccentTint.copy(alpha = 0.6f), shape),
                                    )
                                } else {
                                    val (cellInt, cellScale) = rememberPressInteraction(0.95f)
                                    val cellMod = Modifier
                                        .weight(1f)
                                        .fillMaxHeight()
                                        .let { if (!reordering) it.scaleLayer(cellScale) else it }
                                        .clip(shape)
                                        .let { m ->
                                            if (reordering) {
                                                m.border(1.dp, AccentTint.copy(alpha = 0.55f), shape)
                                            } else {
                                                m.combinedClickable(
                                                    interactionSource = cellInt,
                                                    indication = LocalIndication.current,
                                                    onClick = {
                                                        hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                        onTap(item)
                                                    },
                                                    onLongClick = {
                                                        hf.performHapticFeedback(HapticFeedbackType.LongPress)
                                                        onLongTap(item)
                                                    },
                                                )
                                            }
                                        }
                                    Box(cellMod) {
                                        tileContent(item, false)
                                    }
                                }
                            } else if (!reordering && showAddTile && idx == shown.size) {
                                // Ubin "+ Tambah" di akhir daftar (Figma V2: border #3A3A3CD9, aksen biru #4DA3FF)
                                val (addInt, addScale) = rememberPressInteraction(0.95f)
                                Column(
                                    Modifier
                                        .weight(1f)
                                        .fillMaxHeight()
                                        .scaleLayer(addScale)
                                        .clip(shape)
                                        .background(Surf)
                                        .border(1.dp, Color(0xD93A3A3C), shape)
                                        .clickable(interactionSource = addInt, indication = LocalIndication.current) {
                                            hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                            onAddClick()
                                        }
                                        .padding(6.dp),
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(4.dp, Alignment.CenterVertically),
                                ) {
                                    Icon(Icons.Default.Add, "Add", tint = AccentTint, modifier = Modifier.size(24.dp))
                                    Text("Add", color = AccentTint, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                                }
                            } else {
                                Spacer(Modifier.weight(1f).fillMaxHeight())
                            }
                        }
                    }
                }
            }
        }

        // Bayangan tombol mengambang mengikuti jari saat mode susun
        val dKey = draggingKey
        if (dKey != null && boxSize.width > 0 && boxSize.height > 0) {
            val ghost = working.firstOrNull { keyOf(it) == dKey }
            if (ghost != null) {
                val gapPx = with(density) { gap.toPx() }
                val cellWpx = ((boxSize.width - gapPx * (safeCols - 1)) / safeCols).coerceAtLeast(1f)
                val cellHpx = ((boxSize.height - gapPx * (safeRows - 1)) / safeRows).coerceAtLeast(1f)
                val cellWdp = with(density) { cellWpx.toDp() }
                val cellHdp = with(density) { cellHpx.toDp() }
                Box(
                    Modifier
                        .zIndex(10f)
                        .offset {
                            IntOffset(
                                (fingerPos.x - cellWpx / 2f).roundToInt(),
                                (fingerPos.y - cellHpx / 2f).roundToInt(),
                            )
                        }
                        .size(cellWdp, cellHdp)
                        .graphicsLayer {
                            scaleX = 1.05f
                            scaleY = 1.05f
                            alpha = 0.96f
                        }
                        .clip(shape)
                        .border(1.5.dp, AccentTint, shape),
                ) {
                    tileContent(ghost, true)
                }
            }
        }
    }
}

/** Bar progres Soundboard & Macro V2 di bagian bawah halaman Launcher (#1C1C1E + border biru halus). */
@Composable
private fun ActiveProgressStrip(
    prog: MacroProgress,
    soundProg: SoundProgress,
    compact: Boolean,
    narrow: Boolean = false,
) {
    if (!prog.running && !soundProg.playing) return

    val isMacro = prog.running
    val title = if (isMacro) prog.name.ifBlank { "Macro" } else soundProg.name.ifBlank { "Sound" }
    val macroStatus = if (isMacro) {
        when {
            prog.totalLoops == 0 -> "Running · ${prog.step}/${prog.totalSteps} · Loop ${prog.loop} (∞)"
            prog.totalLoops > 1 -> "Running · ${prog.step}/${prog.totalSteps} · ${prog.loop}/${prog.totalLoops}×"
            else -> "Running · ${prog.step}/${prog.totalSteps}"
        }
    } else ""

    val macroFraction: Float? = if (isMacro) {
        if (prog.totalLoops == 0) {
            if (prog.totalSteps > 0) prog.step.toFloat() / prog.totalSteps.toFloat() else null
        } else {
            val totalOps = (prog.totalSteps * prog.totalLoops).coerceAtLeast(1)
            val doneOps = ((prog.loop - 1).coerceAtLeast(0) * prog.totalSteps + prog.step).coerceIn(0, totalOps)
            doneOps.toFloat() / totalOps.toFloat()
        }
    } else null

    val soundNowState = remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(!isMacro && soundProg.playing, soundProg.startedAt) {
        if (!isMacro && soundProg.playing) {
            while (true) {
                soundNowState.longValue = SystemClock.elapsedRealtime()
                delay(50L)
            }
        }
    }

    val rad = if (compact) 14.dp else 18.dp
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(rad))
            .background(Surf)
            .border(1.dp, SoundBarBorder, RoundedCornerShape(rad))
            .padding(horizontal = if (narrow) 10.dp else 12.dp, vertical = if (compact) 8.dp else 10.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (narrow) 8.dp else 10.dp),
        ) {
            Box(
                Modifier
                    .size(if (compact) 32.dp else 36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Color(0x330A6CDB)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    if (isMacro) Icons.Default.Bolt else Icons.Default.VolumeUp,
                    contentDescription = null,
                    tint = AccentTint,
                    modifier = Modifier.size(if (compact) 17.dp else 19.dp),
                )
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(1.dp)) {
                Text(
                    title,
                    color = Ink,
                    fontSize = if (compact) 13.sp else 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (isMacro) {
                    Text(
                        macroStatus,
                        color = Muted,
                        fontSize = if (compact) 11.sp else 12.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                } else {
                    SoundElapsedText(soundProg = soundProg, nowState = soundNowState, compact = compact)
                }
            }
            Row(
                Modifier
                    .height(if (compact) 32.dp else 36.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Surf2)
                    .clickable {
                        if (isMacro) {
                            Core.conn.macroCancel()
                            Core.toasts.tryEmit("Macro stopped")
                        } else {
                            Core.conn.stopSounds()
                            Core.toasts.tryEmit("Sound stopped")
                        }
                    }
                    .padding(horizontal = if (narrow) 8.dp else 12.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(Icons.Default.Stop, "Stop", tint = Danger, modifier = Modifier.size(16.dp))
                if (!narrow) {
                    Text("Stop", color = Danger, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        if (isMacro) {
            if (macroFraction != null) {
                LinearProgressIndicator(
                    progress = { macroFraction },
                    modifier = Modifier.fillMaxWidth().height(3.5.dp).clip(CircleShape),
                    color = Accent,
                    trackColor = Line,
                )
            } else {
                LinearProgressIndicator(
                    modifier = Modifier.fillMaxWidth().height(3.5.dp).clip(CircleShape),
                    color = Accent,
                    trackColor = Line,
                )
            }
        } else {
            SoundElapsedBar(soundProg = soundProg, nowState = soundNowState)
        }
    }
}

@Composable
private fun SoundElapsedText(
    soundProg: SoundProgress,
    nowState: androidx.compose.runtime.LongState,
    compact: Boolean,
) {
    val nowMs = nowState.longValue
    val elapsedSec = ((nowMs - soundProg.startedAt).coerceAtLeast(0L) / 1000.0)
    val durSec = soundProg.durMs / 1000.0
    val statusText = if (soundProg.durMs > 0) {
        "Playing · ${fmtTime(elapsedSec.coerceAtMost(durSec))} / ${fmtTime(durSec)}"
    } else "Playing"
    Text(
        statusText,
        color = Muted,
        fontSize = if (compact) 11.sp else 12.sp,
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
    )
}

@Composable
private fun SoundElapsedBar(
    soundProg: SoundProgress,
    nowState: androidx.compose.runtime.LongState,
) {
    if (soundProg.durMs > 0) {
        LinearProgressIndicator(
            progress = {
                val elapsed = (nowState.longValue - soundProg.startedAt).coerceAtLeast(0L)
                (elapsed.toFloat() / soundProg.durMs.toFloat()).coerceIn(0f, 1f)
            },
            modifier = Modifier.fillMaxWidth().height(3.5.dp).clip(CircleShape),
            color = Accent,
            trackColor = Line,
        )
    } else {
        LinearProgressIndicator(
            modifier = Modifier.fillMaxWidth().height(3.5.dp).clip(CircleShape),
            color = Accent,
            trackColor = Line,
        )
    }
}

/**
 * Halaman Launcher V2: Segmented Control atas ("Aplikasi | Macro") + chip filter folder + grid 3×3 + ubin + Tambah.
 */
@Composable
fun AppsPage() {
    val appsState by Core.store.apps.collectAsStateWithLifecycle<List<AppItem>?>(initialValue = null)
    val macrosState by Core.store.macros.collectAsStateWithLifecycle<List<Macro>?>(initialValue = null)
    val apps = appsState.orEmpty()
    val macros = macrosState.orEmpty()
    val pcApps by Core.conn.pcApps.collectAsStateWithLifecycle()
    val liveWindows by Core.conn.liveWindows.collectAsStateWithLifecycle()
    val connState by Core.conn.state.collectAsStateWithLifecycle()
    val drivers by Core.conn.drivers.collectAsStateWithLifecycle()
    val soundToMic by Core.conn.soundToMic.collectAsStateWithLifecycle()
    val prog by Core.conn.macroProg.collectAsStateWithLifecycle()
    val soundProg by Core.conn.soundProg.collectAsStateWithLifecycle()

    var activeTab by rememberSaveable { mutableIntStateOf(0) } // 0 = Aplikasi, 1 = Macro
    var picker by remember { mutableStateOf(false) }
    var appMenu by remember { mutableStateOf<AppItem?>(null) }
    var appFolderEdit by remember { mutableStateOf<AppItem?>(null) }
    var macroMenu by remember { mutableStateOf<Macro?>(null) }
    var liveMenu by remember { mutableStateOf<LiveWindowItem?>(null) }
    var appReordering by remember { mutableStateOf(false) }
    var macroReordering by remember { mutableStateOf(false) }
    var curAppFolder by rememberSaveable { mutableStateOf("") }
    var curMacroFolder by rememberSaveable { mutableStateOf("") }

    BackHandler(enabled = appReordering || macroReordering) {
        appReordering = false
        macroReordering = false
    }

    LaunchedEffect(connState, apps.size) {
        if (connState == Conn.Online && apps.any { it.icon.isBlank() } && pcApps == null) {
            Core.conn.requestApps()
        }
    }
    LaunchedEffect(pcApps, apps) {
        val list = pcApps ?: return@LaunchedEffect
        if (apps.any { it.icon.isBlank() }) {
            val byId = list.associateBy { it.id }
            var changed = false
            val updated = apps.map { a ->
                val fresh = byId[a.id]
                if (a.icon.isBlank() && fresh != null && fresh.icon.isNotBlank()) {
                    changed = true
                    a.copy(icon = fresh.icon)
                } else a
            }
            if (changed) Core.scope.launch { Core.store.setApps(updated) }
        }
    }

    val appFolders = remember(apps) {
        apps.map { it.folder.trim() }.filter { it.isNotEmpty() }.distinct().sorted()
    }
    val macroFolders = remember(macros) {
        macros.map { it.folder.trim() }.filter { it.isNotEmpty() }.distinct().sorted()
    }
    LaunchedEffect(appsState != null, appFolders) {
        if (appsState != null && curAppFolder.isNotEmpty() && curAppFolder != LIVE_FOLDER_KEY && curAppFolder !in appFolders) curAppFolder = ""
    }
    LaunchedEffect(macrosState != null, macroFolders) {
        if (macrosState != null && curMacroFolder.isNotEmpty() && curMacroFolder !in macroFolders) curMacroFolder = ""
    }
    val isAppsTab = activeTab == 0
    val isLiveView = isAppsTab && curAppFolder == LIVE_FOLDER_KEY

    // Aktifkan stream real-time daftar aplikasi terbuka PC hanya saat kategori Live sedang dilihat
    DisposableEffect(isLiveView, connState) {
        if (isLiveView && connState is Conn.Online) {
            Core.conn.watchLiveWindows(true)
        }
        onDispose {
            if (isLiveView && Core.conn.state.value is Conn.Online) {
                Core.conn.watchLiveWindows(false)
            }
        }
    }

    val visibleApps = remember(apps, curAppFolder) {
        if (curAppFolder.isEmpty() || curAppFolder == LIVE_FOLDER_KEY) apps
        else apps.filter { it.folder.trim().equals(curAppFolder, ignoreCase = true) }
    }
    val visibleMacros = remember(macros, curMacroFolder) {
        if (curMacroFolder.isEmpty()) macros else macros.filter { it.folder.trim().equals(curMacroFolder, ignoreCase = true) }
    }

    val wide = isWideLayout()
    val narrow = isNarrowPane()
    val compact = isCompactChrome()
    val gridCols = if (wide) 4 else PAGE_COLS
    val gridRows = if (wide || narrow) 2 else PAGE_ROWS
    val pageSize = gridCols * gridRows
    val gap = if (narrow) 7.dp else if (compact) 8.dp else 10.dp
    val tileRadius = if (narrow) 14.dp else if (compact) 16.dp else 20.dp

    val appSlots = if (appReordering) visibleApps.size else visibleApps.size + 1
    val macroSlots = if (macroReordering) visibleMacros.size else visibleMacros.size + 1
    val appPageCount = maxOf(1, (appSlots + pageSize - 1) / pageSize)
    val livePageCount = maxOf(1, (liveWindows.size + pageSize - 1) / pageSize)
    val macroPageCount = maxOf(1, (macroSlots + pageSize - 1) / pageSize)
    val appPager = rememberPagerState(initialPage = 0, pageCount = { appPageCount })
    val livePager = rememberPagerState(initialPage = 0, pageCount = { livePageCount })
    val macroPager = rememberPagerState(initialPage = 0, pageCount = { macroPageCount })

    LaunchedEffect(isLiveView) {
        if (isLiveView && livePager.currentPage != 0) livePager.scrollToPage(0)
    }

    var prevAppsFolder by remember { mutableStateOf(curAppFolder) }
    var prevAppsCount by remember { mutableIntStateOf(-1) }
    var prevMacrosFolder by remember { mutableStateOf(curMacroFolder) }
    var prevMacrosCount by remember { mutableIntStateOf(-1) }

    LaunchedEffect(appsState != null, curAppFolder, visibleApps.size, pageSize) {
        if (appsState == null) return@LaunchedEffect
        when {
            curAppFolder != prevAppsFolder -> {
                prevAppsFolder = curAppFolder
                prevAppsCount = visibleApps.size
                if (appPager.currentPage != 0) appPager.scrollToPage(0)
            }
            prevAppsCount < 0 -> {
                prevAppsCount = visibleApps.size
                if (appPager.currentPage != 0) appPager.scrollToPage(0)
            }
            else -> {
                if (visibleApps.size > prevAppsCount && visibleApps.size > pageSize) {
                    appPager.animateScrollToPage((visibleApps.size - 1) / pageSize)
                }
                prevAppsCount = visibleApps.size
            }
        }
    }
    LaunchedEffect(macrosState != null, curMacroFolder, visibleMacros.size, pageSize) {
        if (macrosState == null) return@LaunchedEffect
        when {
            curMacroFolder != prevMacrosFolder -> {
                prevMacrosFolder = curMacroFolder
                prevMacrosCount = visibleMacros.size
                if (macroPager.currentPage != 0) macroPager.scrollToPage(0)
            }
            prevMacrosCount < 0 -> {
                prevMacrosCount = visibleMacros.size
                if (macroPager.currentPage != 0) macroPager.scrollToPage(0)
            }
            else -> {
                if (visibleMacros.size > prevMacrosCount && visibleMacros.size > pageSize) {
                    macroPager.animateScrollToPage((visibleMacros.size - 1) / pageSize)
                }
                prevMacrosCount = visibleMacros.size
            }
        }
    }

    val curReordering = if (isAppsTab) appReordering else macroReordering
    val curFolders = if (isAppsTab) appFolders else macroFolders
    val curFolder = if (isAppsTab) curAppFolder else curMacroFolder
    val showToMicPill = !isAppsTab && !curReordering && (drivers.vbcable || soundToMic)

    val filterRow: @Composable (Modifier) -> Unit = { mod ->
        if (curReordering) {
            Row(
                mod.height(if (compact) 32.dp else 38.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(
                    "Drag tiles to reorder",
                    color = Ink,
                    fontSize = if (narrow) 12.sp else 13.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Box(
                    Modifier
                        .height(if (compact) 30.dp else 34.dp)
                        .clip(CircleShape)
                        .background(Accent)
                        .clickable {
                            appReordering = false
                            macroReordering = false
                        }
                        .padding(horizontal = 14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("Done", color = Ink, fontSize = 12.5.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        } else {
            Row(
                mod,
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(7.dp),
            ) {
                Row(
                    Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(7.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (isAppsTab || curFolders.isNotEmpty() || wide) {
                        Pill("All", curFolder.isEmpty(), compact = compact) {
                            if (isAppsTab) curAppFolder = "" else curMacroFolder = ""
                        }
                        if (isAppsTab) {
                            LiveFilterPill(
                                selected = curAppFolder == LIVE_FOLDER_KEY,
                                online = connState is Conn.Online,
                                compact = compact,
                                onClick = {
                                    appReordering = false
                                    curAppFolder = LIVE_FOLDER_KEY
                                },
                            )
                        }
                        curFolders.forEach { f ->
                            Pill(f, curFolder.equals(f, ignoreCase = true), compact = compact) {
                                if (isAppsTab) curAppFolder = f else curMacroFolder = f
                            }
                        }
                    }
                }
                if (showToMicPill) {
                    val (mInt, mScale) = rememberPressInteraction(0.94f)
                    val mBg by animateColorAsState(if (soundToMic) Accent else Surf, tween(160), label = "s2mBg")
                    val mFg by animateColorAsState(if (soundToMic) Ink else ChipText, tween(160), label = "s2mFg")
                    Row(
                        Modifier
                            .scaleLayer(mScale)
                            .height(if (compact) 32.dp else 38.dp)
                            .clip(CircleShape)
                            .background(mBg)
                            .clickable(interactionSource = mInt, indication = LocalIndication.current) {
                                val next = !soundToMic
                                Core.conn.setSoundToMic(next)
                                Core.toasts.tryEmit(if (next) "Soundboard -> PC Mic ON" else "Soundboard -> PC Mic OFF")
                            }
                            .padding(horizontal = if (compact) 11.dp else 13.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Icon(Icons.Default.Mic, null, tint = mFg, modifier = Modifier.size(if (compact) 14.dp else 16.dp))
                        Text(
                            if (narrow) "Mic" else "To Mic",
                            color = mFg,
                            fontSize = if (compact) 12.sp else 13.sp,
                            fontWeight = if (soundToMic) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false,
                        )
                    }
                }
            }
        }
    }

    Column(
        Modifier
            .fillMaxSize()
            .padding(
                start = if (narrow) 12.dp else 16.dp,
                end = if (narrow) 12.dp else 16.dp,
                top = if (narrow) 8.dp else 6.dp,
                bottom = if (compact) 8.dp else 12.dp,
            ),
        verticalArrangement = Arrangement.spacedBy(if (narrow) 8.dp else if (compact) 10.dp else 12.dp),
    ) {
        if (wide) {
            // Landscape tanpa layar V2 (785:5042): Toolbar 1 baris — Segmented Control 236dp di kiri + filter chip di kanan
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                V2SegmentedControl(
                    options = listOf("Apps", "Macros"),
                    selectedIndex = activeTab,
                    onSelect = { idx ->
                        appReordering = false
                        macroReordering = false
                        activeTab = idx
                    },
                    height = 42.dp,
                    modifier = Modifier.width(236.dp),
                )
                filterRow(Modifier.weight(1f))
            }
        } else {
            V2SegmentedControl(
                options = listOf("Apps", "Macros"),
                selectedIndex = activeTab,
                onSelect = { idx ->
                    appReordering = false
                    macroReordering = false
                    activeTab = idx
                },
                height = if (narrow) 40.dp else if (compact) 42.dp else 46.dp,
                fontSize = if (narrow) 13.sp else 14.5.sp,
                modifier = Modifier.fillMaxWidth(),
            )
            if (curReordering || isAppsTab || curFolders.isNotEmpty() || showToMicPill) {
                filterRow(Modifier.fillMaxWidth())
            }
        }

        Crossfade(
            targetState = isAppsTab,
            animationSpec = tween(170, easing = FastOutSlowInEasing),
            modifier = Modifier.weight(1f).fillMaxWidth(),
            label = "launcherTabCrossfade",
        ) { appsSelected ->
            Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(if (narrow) 6.dp else 8.dp)) {
                if (appsSelected) {
                    if (curAppFolder == LIVE_FOLDER_KEY) {
                        if (liveWindows.isEmpty()) {
                            Box(
                                Modifier
                                    .weight(1f)
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(tileRadius))
                                    .background(Surf)
                                    .padding(16.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Column(
                                    horizontalAlignment = Alignment.CenterHorizontally,
                                    verticalArrangement = Arrangement.spacedBy(8.dp),
                                ) {
                                    Icon(
                                        Icons.Default.DesktopWindows,
                                        contentDescription = null,
                                        tint = Muted,
                                        modifier = Modifier.size(if (compact) 26.dp else 32.dp),
                                    )
                                    Text(
                                        if (connState is Conn.Online) "No open windows on PC" else "Not connected to PC",
                                        color = Muted,
                                        fontSize = if (compact) 12.5.sp else 14.sp,
                                        fontWeight = FontWeight.Medium,
                                        textAlign = TextAlign.Center,
                                    )
                                }
                            }
                        } else {
                            PagedLauncherGrid(
                                items = liveWindows,
                                keyOf = { it.hwnd.toString() },
                                pagerState = livePager,
                                reordering = false,
                                modifier = Modifier.weight(1f).fillMaxWidth(),
                                cols = gridCols,
                                rows = gridRows,
                                gap = gap,
                                tileRadius = tileRadius,
                                showAddTile = false,
                                onTap = { w ->
                                    if (Core.conn.state.value !is Conn.Online) {
                                        Core.toasts.tryEmit("Not connected to PC")
                                    } else {
                                        Core.conn.focusWindow(w.hwnd)
                                        Core.toasts.tryEmit("Switched to ${friendlyLiveAppName(w.proc)}")
                                    }
                                },
                                onLongTap = { w -> liveMenu = w },
                                onAddClick = {},
                                onReorder = {},
                            ) { w, _ ->
                                LiveWindowTile(
                                    window = w,
                                    wide = wide,
                                    compact = compact || narrow,
                                    tileRadius = tileRadius,
                                )
                            }
                            if (livePageCount > 1) {
                                PageDots(livePageCount, livePager.currentPage, Modifier.fillMaxWidth())
                            }
                        }
                    } else {
                        PagedLauncherGrid(
                            items = visibleApps,
                            keyOf = { it.id },
                            pagerState = appPager,
                            reordering = appReordering,
                            modifier = Modifier.weight(1f).fillMaxWidth(),
                            cols = gridCols,
                            rows = gridRows,
                            gap = gap,
                            tileRadius = tileRadius,
                            onTap = { a ->
                                if (Core.conn.state.value !is Conn.Online) {
                                    Core.toasts.tryEmit("Not connected to PC")
                                } else {
                                    Core.conn.launch(a.id)
                                    Core.toasts.tryEmit("Opening ${a.name} on PC…")
                                }
                            },
                            onLongTap = { a -> appMenu = a },
                            onAddClick = { picker = true },
                            onReorder = { reorderedVisible ->
                                Core.scope.launch {
                                    if (curAppFolder.isEmpty()) {
                                        Core.store.setApps(reorderedVisible)
                                    } else {
                                        var k = 0
                                        val merged = apps.map { existing ->
                                            if (existing.folder.trim().equals(curAppFolder, ignoreCase = true) && k < reorderedVisible.size) {
                                                reorderedVisible[k++]
                                            } else existing
                                        }
                                        Core.store.setApps(merged)
                                    }
                                }
                            },
                        ) { app, isGhost ->
                            AppGridTile(app = app, wide = wide, compact = compact || narrow, ghost = isGhost)
                        }
                        if (appPageCount > 1) {
                            PageDots(appPageCount, appPager.currentPage, Modifier.fillMaxWidth())
                        }
                    }
                } else {
                    PagedLauncherGrid(
                        items = visibleMacros,
                        keyOf = { it.id },
                        pagerState = macroPager,
                        reordering = macroReordering,
                        modifier = Modifier.weight(1f).fillMaxWidth(),
                        cols = gridCols,
                        rows = gridRows,
                        gap = gap,
                        tileRadius = tileRadius,
                        onTap = { m ->
                            if (Core.conn.state.value !is Conn.Online) {
                                Core.toasts.tryEmit("Not connected to PC")
                                return@PagedLauncherGrid
                            }
                            val isRunning = prog.running && prog.id == m.id
                            val isPureSound = m.steps.size == 1 && m.steps[0].kind == "sound" && m.repeat == 1
                            if (isRunning && !isPureSound) {
                                Core.conn.macroCancel()
                                Core.toasts.tryEmit("Macro stopped")
                            } else {
                                Core.conn.macroRun(m, macros)
                            }
                        },
                        onLongTap = { m -> macroMenu = m },
                        onAddClick = {
                            Core.editingMacro.value = null
                            Core.macroEditorOpen.value = true
                        },
                        onReorder = { reorderedVisible ->
                            Core.scope.launch {
                                if (curMacroFolder.isEmpty()) {
                                    Core.store.setMacros(reorderedVisible)
                                } else {
                                    var k = 0
                                    val merged = macros.map { existing ->
                                        if (existing.folder.trim().equals(curMacroFolder, ignoreCase = true) && k < reorderedVisible.size) {
                                            reorderedVisible[k++]
                                        } else existing
                                    }
                                    Core.store.setMacros(merged)
                                }
                            }
                        },
                    ) { m, isGhost ->
                        val isPureSound = m.steps.size == 1 && m.steps[0].kind == "sound"
                        val isActive = (prog.running && prog.id == m.id) || (soundProg.playing && isPureSound && m.steps[0].v == soundProg.id)
                        MacroGridTile(
                            macro = m,
                            running = isActive,
                            wide = wide,
                            compact = compact || narrow,
                            ghost = isGhost,
                            tileRadius = tileRadius,
                        )
                    }
                    if (macroPageCount > 1) {
                        PageDots(macroPageCount, macroPager.currentPage, Modifier.fillMaxWidth())
                    }
                }
            }
        }

        // Bar aktif Soundboard / Macro selalu mudah dijangkau dengan animasi muncul/hilang lembut
        AnimatedVisibility(
            visible = prog.running || soundProg.playing,
            enter = fadeIn(tween(180)) + expandVertically(tween(200, easing = FastOutSlowInEasing)),
            exit = fadeOut(tween(140)) + shrinkVertically(tween(170)),
        ) {
            ActiveProgressStrip(prog = prog, soundProg = soundProg, compact = compact || narrow, narrow = narrow)
        }
    }

    if (picker) {
        AppPickerDialog(
            selected = apps.map { it.id }.toSet(),
            onPick = { a ->
                val target = if (curAppFolder.isNotEmpty() && curAppFolder != LIVE_FOLDER_KEY) a.copy(folder = curAppFolder) else a
                Core.scope.launch { Core.store.toggleApp(target) }
            },
            onDismiss = { picker = false },
        )
    }

    liveMenu?.let { w ->
        val appLabel = friendlyLiveAppName(w.proc)
        LiveWindowActionSheet(
            window = w,
            appLabel = appLabel,
            onFocus = {
                liveMenu = null
                Core.conn.windowAction(w.hwnd, "focus")
                Core.toasts.tryEmit("Switched to $appLabel")
            },
            onMinimize = {
                liveMenu = null
                Core.conn.windowAction(w.hwnd, "min")
                Core.toasts.tryEmit("Minimized $appLabel")
            },
            onClose = {
                liveMenu = null
                Core.conn.windowAction(w.hwnd, "close")
                Core.toasts.tryEmit("Closed $appLabel")
            },
            onDismiss = { liveMenu = null },
        )
    }

    appMenu?.let { a ->
        ItemActionSheet(
            title = a.name,
            subtitle = if (a.folder.isNotBlank()) "Folder: ${a.folder}" else "No folder",
            primaryLabel = "Set folder",
            primaryIcon = Icons.Default.Folder,
            onPrimary = {
                appMenu = null
                appFolderEdit = a
            },
            onReorder = {
                appMenu = null
                macroReordering = false
                appReordering = true
            },
            onDelete = {
                appMenu = null
                Core.scope.launch { Core.store.removeApp(a.id) }
            },
            onDismiss = { appMenu = null },
        )
    }

    appFolderEdit?.let { a ->
        AppFolderSheet(
            app = a,
            existingFolders = appFolders,
            onSave = { f ->
                Core.scope.launch { Core.store.setAppFolder(a.id, f) }
                appFolderEdit = null
            },
            onDismiss = { appFolderEdit = null },
        )
    }

    macroMenu?.let { m ->
        ItemActionSheet(
            title = m.name,
            subtitle = if (m.folder.isNotBlank()) "Folder: ${m.folder}" else if (m.steps.size == 1) "1 step" else "${m.steps.size} steps",
            primaryLabel = "Edit macro",
            primaryIcon = Icons.Default.Edit,
            onPrimary = {
                macroMenu = null
                Core.editingMacro.value = m
                Core.macroEditorOpen.value = true
            },
            onDuplicate = {
                macroMenu = null
                val copy = m.copy(
                    id = java.util.UUID.randomUUID().toString(),
                    name = "${m.name} (Copy)",
                )
                Core.scope.launch { Core.store.upsertMacro(copy) }
                Core.toasts.tryEmit("Macro duplicated: ${copy.name}")
            },
            onReorder = {
                macroMenu = null
                appReordering = false
                macroReordering = true
            },
            onDelete = {
                macroMenu = null
                Core.scope.launch { Core.store.deleteMacro(m.id) }
                Core.toasts.tryEmit("Macro deleted")
            },
            onDismiss = { macroMenu = null },
        )
    }
}

/** Bottom Sheet menu tekan-tahan V2 (Figma V2 788:5986). */
@Composable
private fun ItemActionSheet(
    title: String,
    subtitle: String?,
    primaryLabel: String,
    primaryIcon: ImageVector,
    onPrimary: () -> Unit,
    onDuplicate: (() -> Unit)? = null,
    onReorder: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    V2BottomSheet(onDismiss = onDismiss) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(title, color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (!subtitle.isNullOrBlank()) {
                    Text(subtitle, color = Muted, fontSize = 13.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            GroupedCard(radius = 16.dp, bg = Surf) {
                ActionSheetRow(primaryLabel, primaryIcon, onClick = onPrimary)
                if (onDuplicate != null) {
                    InsetDivider(startInset = 50.dp)
                    ActionSheetRow("Duplicate macro", Icons.Default.ContentCopy, onClick = onDuplicate)
                }
                InsetDivider(startInset = 50.dp)
                ActionSheetRow("Reorder (drag & drop)", Icons.Default.Tune, onClick = onReorder)
                InsetDivider(startInset = 50.dp)
                ActionSheetRow("Delete", Icons.Default.Delete, danger = true, showChevron = false, onClick = onDelete)
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Surf2)
                    .clickable(onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Text("Cancel", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun ActionSheetRow(
    label: String,
    icon: ImageVector,
    danger: Boolean = false,
    showChevron: Boolean = true,
    onClick: () -> Unit,
) {
    val fg = if (danger) Danger else Ink
    Row(
        Modifier
            .fillMaxWidth()
            .height(50.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Icon(icon, null, tint = fg, modifier = Modifier.size(20.dp))
        Text(label, color = fg, fontSize = 15.sp, fontWeight = FontWeight.Medium, modifier = Modifier.weight(1f))
        if (showChevron) {
            Icon(Icons.Default.KeyboardArrowRight, null, tint = Muted, modifier = Modifier.size(20.dp))
        }
    }
}

@Composable
private fun AppFolderSheet(
    app: AppItem,
    existingFolders: List<String>,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var folder by remember { mutableStateOf(app.folder) }
    val suggestions = remember(existingFolders) { (existingFolders + APP_QUICK_FOLDERS).distinct() }
    V2BottomSheet(onDismiss = onDismiss) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Folder · ${app.name}", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            V2TextField(
                value = folder,
                onValueChange = { folder = it.take(20) },
                placeholder = "Folder name (leave blank for none)",
                bg = Surf,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                suggestions.forEach { f ->
                    val sel = folder.equals(f, ignoreCase = true)
                    Pill(f, sel, compact = true, unselectedBg = Surf2) {
                        folder = if (sel) "" else f
                    }
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Box(
                    Modifier
                        .weight(1f)
                        .height(48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Surf2)
                        .clickable {
                            if (app.folder.isNotBlank()) onSave("") else onDismiss()
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        if (app.folder.isNotBlank()) "Remove folder" else "Cancel",
                        color = if (app.folder.isNotBlank()) Danger else Ink,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                    )
                }
                Box(
                    Modifier
                        .weight(1f)
                        .height(48.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(Accent)
                        .clickable { onSave(folder.trim()) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text("Save", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
    }
}

@Composable
private fun LiveFilterPill(
    selected: Boolean,
    online: Boolean,
    compact: Boolean,
    onClick: () -> Unit,
) {
    val (interaction, scale) = rememberPressInteraction(0.94f)
    val bg by animateColorAsState(if (selected) Accent else Surf, tween(160), label = "livePillBg")
    val fg by animateColorAsState(if (selected) Ink else ChipText, tween(160), label = "livePillFg")
    val dotColor by animateColorAsState(
        when {
            !online -> Muted
            selected -> Ink
            else -> Good
        },
        tween(180),
        label = "livePillDot",
    )
    Row(
        Modifier
            .scaleLayer(scale)
            .height(if (compact) 32.dp else 38.dp)
            .clip(CircleShape)
            .background(bg)
            .clickable(interactionSource = interaction, indication = LocalIndication.current, onClick = onClick)
            .padding(horizontal = if (compact) 12.dp else 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Box(Modifier.size(6.dp).clip(CircleShape).background(dotColor))
        Text(
            "Live",
            color = fg,
            fontSize = if (compact) 12.sp else 13.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
        )
    }
}

private fun friendlyLiveAppName(proc: String): String {
    val p = proc.trim().lowercase().removeSuffix(".exe")
    return when (p) {
        "chrome" -> "Chrome"
        "msedge" -> "Edge"
        "brave" -> "Brave"
        "firefox" -> "Firefox"
        "opera" -> "Opera"
        "vivaldi" -> "Vivaldi"
        "code" -> "VS Code"
        "cursor" -> "Cursor"
        "antigravity" -> "Antigravity"
        "devenv" -> "Visual Studio"
        "idea64" -> "IntelliJ"
        "studio64" -> "Android Studio"
        "explorer" -> "File Explorer"
        "windowsterminal", "wt" -> "Terminal"
        "cmd" -> "Command Prompt"
        "powershell", "pwsh" -> "PowerShell"
        "discord" -> "Discord"
        "spotify" -> "Spotify"
        "whatsapp", "whatsapp.root" -> "WhatsApp"
        "telegram" -> "Telegram"
        "slack" -> "Slack"
        "ms-teams", "teams" -> "Teams"
        "zoom" -> "Zoom"
        "vlc" -> "VLC"
        "obs64", "obs32" -> "OBS Studio"
        "photoshop" -> "Photoshop"
        "illustrator" -> "Illustrator"
        "afterfx" -> "After Effects"
        "adobe premiere pro" -> "Premiere Pro"
        "figma" -> "Figma"
        "blender" -> "Blender"
        "capcut" -> "CapCut"
        "notepad" -> "Notepad"
        "notepad++" -> "Notepad++"
        "winword" -> "Word"
        "excel" -> "Excel"
        "powerpnt" -> "PowerPoint"
        "onenote" -> "OneNote"
        "outlook", "olk" -> "Outlook"
        "steam", "steamwebhelper" -> "Steam"
        "robloxplayerbeta" -> "Roblox"
        "systemsettings" -> "Settings"
        "calculatorapp" -> "Calculator"
        "photos" -> "Photos"
        "microsoft.media.player" -> "Media Player"
        "applicationframehost" -> "App"
        else -> p.replaceFirstChar { if (it.isLowerCase()) it.titlecase() else it.toString() }.ifBlank { "Window" }
    }
}

private fun cleanLiveSubtitle(title: String, appName: String, minimized: Boolean): String {
    val raw = title.trim()
    val stripped = listOf(
        " - Google Chrome",
        " - Microsoft\u200B Edge",
        " - Microsoft Edge",
        " - Brave",
        " — Mozilla Firefox",
        " - Mozilla Firefox",
        " - Visual Studio Code",
        " - $appName",
        " — $appName",
    ).fold(raw) { acc, suffix ->
        if (acc.endsWith(suffix, ignoreCase = true) && acc.length > suffix.length + 1) {
            acc.dropLast(suffix.length).trim()
        } else acc
    }
    return when {
        minimized && stripped.isNotBlank() && !stripped.equals(appName, ignoreCase = true) -> "Min · $stripped"
        minimized -> "Minimized"
        stripped.equals(appName, ignoreCase = true) -> "Open"
        stripped.isNotBlank() -> stripped
        else -> "Open"
    }
}

@Composable
private fun LiveAppIconBadge(iconB64: String, label: String, size: Dp, fontSize: TextUnit, dimmed: Boolean) {
    val cached = remember(iconB64) { if (iconB64.isBlank()) null else iconBmpCache[iconB64] }
    val bmp by produceState(initialValue = cached, key1 = iconB64) {
        if (iconB64.isBlank()) {
            value = null
        } else if (value == null) {
            value = withContext(Dispatchers.Default) { decodeAppIcon(iconB64) }
        }
    }
    val rad = if (size <= 38.dp) 10.dp else 13.dp
    val img = bmp
    val alphaMod = if (dimmed) Modifier.alpha(0.58f) else Modifier
    if (img != null) {
        Image(
            bitmap = img,
            contentDescription = label,
            modifier = alphaMod.size(size).clip(RoundedCornerShape(rad)),
            contentScale = ContentScale.Fit,
        )
    } else {
        Box(
            alphaMod.size(size).clip(RoundedCornerShape(rad)).background(Surf2),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                label.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?",
                color = Ink,
                fontSize = fontSize,
                fontWeight = FontWeight.Bold,
            )
        }
    }
}

@Composable
private fun LiveWindowTile(
    window: LiveWindowItem,
    wide: Boolean,
    compact: Boolean,
    tileRadius: Dp = 20.dp,
) {
    val appName = remember(window.proc) { friendlyLiveAppName(window.proc) }
    val sub = remember(window.title, appName, window.minimized) {
        cleanLiveSubtitle(window.title, appName, window.minimized)
    }
    val bg by animateColorAsState(if (window.active) PlayingCardBg else Surf, tween(170), label = "liveTileBg")
    val tileShape = RoundedCornerShape(tileRadius)
    val baseMod = Modifier
        .fillMaxSize()
        .background(bg)
        .let { if (window.active) it.border(1.5.dp, PlayingCardBorder, tileShape) else it }

    Box(baseMod) {
        if (wide) {
            Row(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                LiveAppIconBadge(window.icon, appName, size = 38.dp, fontSize = 16.sp, dimmed = window.minimized)
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        if (window.active) {
                            Box(Modifier.size(6.dp).clip(CircleShape).background(Good))
                        }
                        Text(
                            appName,
                            color = if (window.minimized) Ink.copy(alpha = 0.78f) else Ink,
                            fontSize = 13.5.sp,
                            lineHeight = 17.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(
                        sub,
                        color = if (window.active) AccentTint else Muted,
                        fontSize = 11.5.sp,
                        lineHeight = 14.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        } else {
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(if (compact) 6.dp else 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center,
            ) {
                LiveAppIconBadge(
                    iconB64 = window.icon,
                    label = appName,
                    size = if (compact) 34.dp else 42.dp,
                    fontSize = if (compact) 14.sp else 17.sp,
                    dimmed = window.minimized,
                )
                Spacer(Modifier.height(if (compact) 4.dp else 6.dp))
                Text(
                    appName,
                    color = if (window.minimized) Ink.copy(alpha = 0.78f) else Ink,
                    fontSize = if (compact) 11.5.sp else 13.sp,
                    lineHeight = if (compact) 14.sp else 16.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    sub,
                    color = if (window.active) AccentTint else Muted,
                    fontSize = if (compact) 10.sp else 11.sp,
                    lineHeight = if (compact) 12.sp else 14.sp,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (window.active) {
                Box(
                    Modifier
                        .align(Alignment.TopEnd)
                        .padding(if (compact) 7.dp else 9.dp)
                        .size(7.dp)
                        .clip(CircleShape)
                        .background(Good),
                )
            }
        }
    }
}

@Composable
private fun LiveWindowActionSheet(
    window: LiveWindowItem,
    appLabel: String,
    onFocus: () -> Unit,
    onMinimize: () -> Unit,
    onClose: () -> Unit,
    onDismiss: () -> Unit,
) {
    V2BottomSheet(onDismiss = onDismiss) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(appLabel, color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (window.title.isNotBlank()) {
                    Text(window.title, color = Muted, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
            GroupedCard(radius = 16.dp, bg = Surf) {
                ActionSheetRow("Switch to window", Icons.Default.OpenInNew, onClick = onFocus)
                InsetDivider(startInset = 50.dp)
                if (window.minimized) {
                    ActionSheetRow("Restore window", Icons.Default.DesktopWindows, onClick = onFocus)
                } else {
                    ActionSheetRow("Minimize window", Icons.Default.Remove, onClick = onMinimize)
                }
                InsetDivider(startInset = 50.dp)
                ActionSheetRow("Close window", Icons.Default.Close, danger = true, showChevron = false, onClick = onClose)
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Surf2)
                    .clickable(onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Text("Cancel", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}

@Composable
private fun AppGridTile(app: AppItem, wide: Boolean, compact: Boolean, ghost: Boolean) {
    val bg = if (ghost) Surf2 else Surf
    if (wide) {
        Row(
            Modifier
                .fillMaxSize()
                .background(bg)
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            AppIconBadge(app = app, size = 38.dp, fontSize = 16.sp)
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    app.name,
                    color = Ink,
                    fontSize = 13.5.sp,
                    lineHeight = 17.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    app.folder.ifBlank { "App" },
                    color = Muted,
                    fontSize = 11.5.sp,
                    lineHeight = 14.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    } else {
        Column(
            Modifier
                .fillMaxSize()
                .background(bg)
                .padding(if (compact) 6.dp else 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            AppIconBadge(
                app = app,
                size = if (compact) 36.dp else 44.dp,
                fontSize = if (compact) 14.sp else 17.sp,
            )
            Spacer(Modifier.height(if (compact) 4.dp else 6.dp))
            Text(
                app.name,
                color = Ink,
                fontSize = if (compact) 11.5.sp else 13.sp,
                lineHeight = if (compact) 14.sp else 16.sp,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun MacroGridTile(macro: Macro, running: Boolean, wide: Boolean, compact: Boolean, ghost: Boolean, tileRadius: Dp = 20.dp) {
    val hasSound = macro.steps.any { it.kind == "sound" }
    val isPureSound = macro.steps.size == 1 && macro.steps[0].kind == "sound"
    val bg by animateColorAsState(
        when {
            running -> PlayingCardBg
            ghost -> Surf2
            else -> Surf
        },
        tween(180),
        label = "macroTileBg",
    )
    val iconBoxBg by animateColorAsState(
        when {
            running -> Color(0x590A6CDB)
            hasSound -> Color(0x2E0A6CDB)
            else -> Surf2
        },
        tween(180),
        label = "macroIconBoxBg",
    )
    val iconTint = when {
        running -> Ink
        hasSound -> AccentTint
        else -> Ink
    }
    val sub = when {
        running -> "Playing"
        isPureSound -> "${macro.steps[0].ms.coerceIn(0, 100)}%"
        else -> buildString {
            append(if (macro.steps.size == 1) "1 step" else "${macro.steps.size} steps")
            if (macro.repeat == 0) append(" · ∞")
            else if (macro.repeat > 1) append(" · repeat ${macro.repeat - 1}×")
        }
    }
    val tileShape = RoundedCornerShape(tileRadius)
    val baseMod = Modifier
        .fillMaxSize()
        .background(bg)
        .let { if (running) it.border(1.5.dp, PlayingCardBorder, tileShape) else it }

    if (wide) {
        Row(
            baseMod.padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Box(
                Modifier.size(38.dp).clip(RoundedCornerShape(11.dp)).background(iconBoxBg),
                contentAlignment = Alignment.Center,
            ) {
                Icon(if (hasSound) Icons.Default.VolumeUp else Icons.Default.Bolt, null, tint = iconTint, modifier = Modifier.size(20.dp))
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(macro.name, color = Ink, fontSize = 13.5.sp, lineHeight = 17.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(sub, color = if (running) AccentTint else Muted, fontSize = 11.5.sp, lineHeight = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    } else {
        Column(
            baseMod.padding(if (compact) 6.dp else 8.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Box(
                Modifier
                    .size(if (compact) 36.dp else 44.dp)
                    .clip(RoundedCornerShape(if (compact) 10.dp else 13.dp))
                    .background(iconBoxBg),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    if (hasSound) Icons.Default.VolumeUp else Icons.Default.Bolt,
                    contentDescription = null,
                    tint = iconTint,
                    modifier = Modifier.size(if (compact) 18.dp else 22.dp),
                )
            }
            Spacer(Modifier.height(if (compact) 4.dp else 6.dp))
            Text(
                macro.name,
                color = Ink,
                fontSize = if (compact) 11.5.sp else 13.sp,
                lineHeight = if (compact) 14.sp else 16.sp,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                sub,
                color = if (running) AccentTint else Muted,
                fontSize = if (compact) 10.sp else 11.sp,
                lineHeight = if (compact) 12.sp else 14.sp,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/** Daftar aplikasi dari PC (menu Start) dalam V2 Bottom Sheet. Dipakai di halaman Launcher dan editor Macro. */
@Composable
fun AppPickerDialog(selected: Set<String>, onPick: (AppItem) -> Unit, onDismiss: () -> Unit) {
    val list by Core.conn.pcApps.collectAsStateWithLifecycle()
    val st by Core.conn.state.collectAsStateWithLifecycle()
    var q by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { Core.conn.requestApps() }

    V2BottomSheet(onDismiss = onDismiss, scrollable = false) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("PC Apps", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            V2TextField(
                value = q,
                onValueChange = { q = it },
                placeholder = "Search apps…",
                bg = Surf,
                height = 44.dp,
                trailing = { Icon(Icons.Default.Search, null, tint = Muted, modifier = Modifier.size(18.dp)) },
                modifier = Modifier.fillMaxWidth(),
            )
            val l = list
            when {
                l == null && st != Conn.Online ->
                    Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                        Text("Not connected to PC.", color = Muted, fontSize = 14.sp)
                    }
                l == null ->
                    Box(Modifier.fillMaxWidth().padding(28.dp), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = Accent)
                    }
                else -> {
                    val filtered = l.filter { it.name.contains(q, ignoreCase = true) }
                    if (filtered.isEmpty()) {
                        Box(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(16.dp))
                                .background(Surf)
                                .padding(20.dp),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text("No matching apps found.", color = Muted, fontSize = 13.5.sp)
                        }
                    } else {
                        LazyColumn(
                            Modifier
                                .fillMaxWidth()
                                .weight(1f, fill = false)
                                .clip(RoundedCornerShape(16.dp))
                                .background(Surf),
                        ) {
                            items(filtered, key = { it.id }) { a ->
                                Row(
                                    Modifier
                                        .fillMaxWidth()
                                        .clickable { onPick(a) }
                                        .padding(horizontal = 14.dp, vertical = 10.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                                ) {
                                    AppIconBadge(a, size = 34.dp, fontSize = 14.sp)
                                    Text(a.name, color = Ink, fontSize = 14.5.sp, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (a.id in selected) Icon(Icons.Default.Check, null, tint = Good, modifier = Modifier.size(20.dp))
                                }
                                InsetDivider(startInset = 60.dp)
                            }
                        }
                    }
                }
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Accent)
                    .clickable(onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Text("Done", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
