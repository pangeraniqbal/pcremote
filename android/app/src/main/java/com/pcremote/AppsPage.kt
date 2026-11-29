package com.pcremote

import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Base64
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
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
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private const val PAGE_COLS = 3
private const val PAGE_ROWS = 2
private const val PAGE_SIZE = PAGE_COLS * PAGE_ROWS // 6 tombol per slide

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
private fun AppIconBadge(app: AppItem, size: Dp = 44.dp, fontSize: TextUnit = 18.sp) {
    val bmp = remember(app.icon) { decodeAppIcon(app.icon) }
    if (bmp != null) {
        Image(
            bitmap = bmp,
            contentDescription = app.name,
            modifier = Modifier.size(size).clip(RoundedCornerShape(12.dp)),
            contentScale = ContentScale.Fit,
        )
    } else {
        Box(Modifier.size(size).clip(CircleShape).background(Ink), contentAlignment = Alignment.Center) {
            Text(
                app.name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?",
                color = Bg, fontSize = fontSize, fontWeight = FontWeight.Bold,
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
            Box(
                Modifier
                    .height(5.dp)
                    .width(if (sel) 14.dp else 5.dp)
                    .clip(CircleShape)
                    .background(if (sel) Ink else Line),
            )
        }
    }
}

/**
 * Grid 3×2 (6 tombol per slide) dengan geser horizontal antar-slide dan drag-and-drop tekan-tahan
 * yang mendukung pindah posisi di dalam slide maupun lintas slide (edge-flip otomatis).
 */
@Composable
private fun <T> PagedReorderGrid(
    items: List<T>,
    keyOf: (T) -> String,
    pagerState: PagerState,
    modifier: Modifier = Modifier,
    gap: Dp = 8.dp,
    onTap: (T) -> Unit,
    onLongTap: (T) -> Unit,
    onReorder: (List<T>) -> Unit,
    onAdd: () -> Unit,
    tileContent: @Composable (item: T, isGhost: Boolean) -> Unit,
) {
    val hf = LocalHapticFeedback.current
    val density = LocalDensity.current
    val working = remember { mutableStateListOf<T>() }
    var draggingKey by remember { mutableStateOf<String?>(null) }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    var dragStart by remember { mutableStateOf(Offset.Zero) }
    var fingerPos by remember { mutableStateOf(Offset.Zero) }
    var dragMoved by remember { mutableStateOf(false) }
    var edgeDir by remember { mutableIntStateOf(0) }
    var suppressClickUntil by remember { mutableLongStateOf(0L) }

    val shown = if (draggingKey != null) working else items
    val pageCount = maxOf(1, (shown.size + PAGE_SIZE - 1) / PAGE_SIZE)

    val latestItems = rememberUpdatedState(items)
    val latestKeyOf = rememberUpdatedState(keyOf)
    val latestOnLongTap = rememberUpdatedState(onLongTap)
    val latestOnReorder = rememberUpdatedState(onReorder)
    val latestPageCount = rememberUpdatedState(pageCount)

    LaunchedEffect(pageCount, draggingKey) {
        if (draggingKey == null && pagerState.currentPage >= pageCount) {
            pagerState.scrollToPage((pageCount - 1).coerceAtLeast(0))
        }
    }

    // Geser halaman otomatis saat menyeret tombol ke tepi kiri/kanan slide
    LaunchedEffect(draggingKey, edgeDir) {
        val dKey = draggingKey ?: return@LaunchedEffect
        if (edgeDir == 0) return@LaunchedEffect
        while (draggingKey == dKey && edgeDir != 0) {
            delay(440L)
            if (draggingKey != dKey || edgeDir == 0) break
            val cur = pagerState.currentPage
            val maxPage = (latestPageCount.value - 1).coerceAtLeast(0)
            val next = (cur + edgeDir).coerceIn(0, maxPage)
            if (next == cur) break
            val fromIdx = working.indexOfFirst { latestKeyOf.value(it) == dKey }
            if (fromIdx >= 0 && working.isNotEmpty()) {
                val targetIdx = if (edgeDir > 0) {
                    (next * PAGE_SIZE).coerceAtMost(working.lastIndex)
                } else {
                    (next * PAGE_SIZE + PAGE_SIZE - 1).coerceAtMost(working.lastIndex)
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

    Box(
        modifier
            .onSizeChanged { boxSize = it }
            .pointerInput(Unit) {
                detectDragGesturesAfterLongPress(
                    onDragStart = { startOffset ->
                        val w = boxSize.width.toFloat()
                        val h = boxSize.height.toFloat()
                        if (w <= 0f || h <= 0f) return@detectDragGesturesAfterLongPress
                        val col = (startOffset.x / (w / PAGE_COLS)).toInt().coerceIn(0, PAGE_COLS - 1)
                        val row = (startOffset.y / (h / PAGE_ROWS)).toInt().coerceIn(0, PAGE_ROWS - 1)
                        val slot = row * PAGE_COLS + col
                        val listNow = latestItems.value
                        val idx = pagerState.currentPage * PAGE_SIZE + slot
                        if (idx !in listNow.indices) return@detectDragGesturesAfterLongPress

                        working.clear()
                        working.addAll(listNow)
                        draggingKey = latestKeyOf.value(working[idx])
                        dragStart = startOffset
                        fingerPos = startOffset
                        dragMoved = false
                        edgeDir = 0
                        suppressClickUntil = SystemClock.elapsedRealtime() + 10_000L
                        hf.performHapticFeedback(HapticFeedbackType.LongPress)
                    },
                    onDrag = { change, dragAmount ->
                        val dKey = draggingKey ?: return@detectDragGesturesAfterLongPress
                        change.consume()
                        fingerPos += dragAmount
                        if (!dragMoved && (fingerPos - dragStart).getDistance() > 16f) {
                            dragMoved = true
                        }
                        if (!dragMoved) return@detectDragGesturesAfterLongPress

                        val w = boxSize.width.toFloat()
                        val h = boxSize.height.toFloat()
                        if (w <= 0f || h <= 0f) return@detectDragGesturesAfterLongPress

                        val edgeMargin = w * 0.11f
                        edgeDir = when {
                            fingerPos.x < edgeMargin && pagerState.currentPage > 0 -> -1
                            fingerPos.x > w - edgeMargin && pagerState.currentPage < latestPageCount.value - 1 -> 1
                            else -> 0
                        }

                        val col = (fingerPos.x / (w / PAGE_COLS)).toInt().coerceIn(0, PAGE_COLS - 1)
                        val row = (fingerPos.y / (h / PAGE_ROWS)).toInt().coerceIn(0, PAGE_ROWS - 1)
                        val fromIdx = working.indexOfFirst { latestKeyOf.value(it) == dKey }
                        if (fromIdx >= 0 && working.isNotEmpty()) {
                            val targetIdx = (pagerState.currentPage * PAGE_SIZE + row * PAGE_COLS + col).coerceIn(0, working.lastIndex)
                            if (targetIdx != fromIdx) {
                                val movedItem = working.removeAt(fromIdx)
                                working.add(targetIdx, movedItem)
                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                        }
                    },
                    onDragEnd = {
                        val dKey = draggingKey
                        val moved = dragMoved
                        val snap = working.toList()
                        draggingKey = null
                        edgeDir = 0
                        suppressClickUntil = SystemClock.elapsedRealtime() + 260L
                        if (dKey != null) {
                            if (!moved) {
                                snap.firstOrNull { latestKeyOf.value(it) == dKey }?.let { latestOnLongTap.value(it) }
                            } else {
                                latestOnReorder.value(snap)
                            }
                        }
                    },
                    onDragCancel = {
                        val dKey = draggingKey
                        val moved = dragMoved
                        val snap = working.toList()
                        draggingKey = null
                        edgeDir = 0
                        suppressClickUntil = SystemClock.elapsedRealtime() + 260L
                        if (dKey != null && moved) {
                            latestOnReorder.value(snap)
                        }
                    },
                )
            },
    ) {
        HorizontalPager(
            state = pagerState,
            userScrollEnabled = draggingKey == null,
            pageSpacing = 12.dp,
            modifier = Modifier.fillMaxSize(),
        ) { page ->
            val start = page * PAGE_SIZE
            val showAddTile = draggingKey == null && page == pageCount - 1 && (shown.size == 0 || shown.size % PAGE_SIZE != 0)
            Column(
                Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(gap),
            ) {
                for (r in 0 until PAGE_ROWS) {
                    Row(
                        Modifier.weight(1f).fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(gap),
                    ) {
                        for (c in 0 until PAGE_COLS) {
                            val idx = start + r * PAGE_COLS + c
                            when {
                                idx in shown.indices -> {
                                    val item = shown[idx]
                                    val isDraggingThis = draggingKey == keyOf(item)
                                    if (isDraggingThis) {
                                        Box(
                                            Modifier
                                                .weight(1f)
                                                .fillMaxHeight()
                                                .clip(RoundedCornerShape(18.dp))
                                                .background(Surf2.copy(alpha = 0.35f))
                                                .border(1.dp, Line.copy(alpha = 0.6f), RoundedCornerShape(18.dp)),
                                        )
                                    } else {
                                        Box(
                                            Modifier
                                                .weight(1f)
                                                .fillMaxHeight()
                                                .clip(RoundedCornerShape(18.dp))
                                                .clickable {
                                                    if (draggingKey != null || SystemClock.elapsedRealtime() < suppressClickUntil) return@clickable
                                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                    onTap(item)
                                                },
                                        ) {
                                            tileContent(item, false)
                                        }
                                    }
                                }
                                showAddTile && idx == shown.size -> {
                                    Box(
                                        Modifier
                                            .weight(1f)
                                            .fillMaxHeight()
                                            .clip(RoundedCornerShape(18.dp))
                                            .background(Surf2)
                                            .clickable {
                                                if (draggingKey != null || SystemClock.elapsedRealtime() < suppressClickUntil) return@clickable
                                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                onAdd()
                                            },
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Icon(Icons.Default.Add, "Tambah", tint = Ink, modifier = Modifier.size(28.dp))
                                    }
                                }
                                else -> {
                                    Spacer(Modifier.weight(1f).fillMaxHeight())
                                }
                            }
                        }
                    }
                }
            }
        }

        // Bayangan tombol mengambang yang mengikuti jari saat drag-and-drop
        val dKey = draggingKey
        if (dKey != null && boxSize.width > 0 && boxSize.height > 0) {
            val ghost = working.firstOrNull { keyOf(it) == dKey }
            if (ghost != null) {
                val gapPx = with(density) { gap.toPx() }
                val cellWpx = ((boxSize.width - gapPx * (PAGE_COLS - 1)) / PAGE_COLS).coerceAtLeast(1f)
                val cellHpx = ((boxSize.height - gapPx * (PAGE_ROWS - 1)) / PAGE_ROWS).coerceAtLeast(1f)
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
                            scaleX = 1.06f
                            scaleY = 1.06f
                            alpha = 0.96f
                        }
                        .clip(RoundedCornerShape(18.dp))
                        .border(1.5.dp, Ink.copy(alpha = 0.7f), RoundedCornerShape(18.dp)),
                ) {
                    tileContent(ghost, true)
                }
            }
        }
    }
}

@Composable
fun AppsPage() {
    val apps by Core.store.apps.collectAsStateWithLifecycle(initialValue = emptyList())
    val macros by Core.store.macros.collectAsStateWithLifecycle(initialValue = emptyList())
    val pcApps by Core.conn.pcApps.collectAsStateWithLifecycle()
    val connState by Core.conn.state.collectAsStateWithLifecycle()
    val prog by Core.conn.macroProg.collectAsStateWithLifecycle()
    var picker by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<AppItem?>(null) }
    var curFolder by rememberSaveable { mutableStateOf("") }
    val scope = rememberCoroutineScope()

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
            if (changed) Core.store.setApps(updated)
        }
    }

    val folders = remember(macros) {
        macros.map { it.folder.trim() }.filter { it.isNotEmpty() }.distinct().sorted()
    }
    val hasSoundMacros = remember(macros) {
        macros.any { m -> m.steps.any { it.kind == "sound" } }
    }
    LaunchedEffect(folders) {
        if (curFolder.isNotEmpty() && curFolder !in folders) curFolder = ""
    }
    val visibleMacros = remember(macros, curFolder) {
        if (curFolder.isEmpty()) macros else macros.filter { it.folder.trim().equals(curFolder, ignoreCase = true) }
    }

    val appPageCount = maxOf(1, (apps.size + PAGE_SIZE - 1) / PAGE_SIZE)
    val macroPageCount = maxOf(1, (visibleMacros.size + PAGE_SIZE - 1) / PAGE_SIZE)
    val appPager = rememberPagerState(pageCount = { appPageCount })
    val macroPager = rememberPagerState(pageCount = { macroPageCount })

    var prevAppsCount by remember { mutableIntStateOf(apps.size) }
    var prevMacrosCount by remember { mutableIntStateOf(visibleMacros.size) }
    LaunchedEffect(apps.size) {
        if (apps.size > prevAppsCount && apps.size > PAGE_SIZE) {
            appPager.animateScrollToPage((apps.size - 1) / PAGE_SIZE)
        }
        prevAppsCount = apps.size
    }
    LaunchedEffect(visibleMacros.size) {
        if (visibleMacros.size > prevMacrosCount && visibleMacros.size > PAGE_SIZE) {
            macroPager.animateScrollToPage((visibleMacros.size - 1) / PAGE_SIZE)
        }
        prevMacrosCount = visibleMacros.size
    }

    val wide = isWideLayout()
    val narrow = isNarrowPane()
    val compact = isCompactChrome()
    val gap = if (narrow) 6.dp else if (compact) 8.dp else 10.dp

    val appsBlock: @Composable (Modifier) -> Unit = { blockMod ->
        Column(blockMod, verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("Aplikasi", color = Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                PageDots(appPageCount, appPager.currentPage, Modifier.weight(1f))
                if (appPageCount <= 1) Spacer(Modifier.weight(1f))
                Box(
                    Modifier
                        .size(if (narrow) 26.dp else 30.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(Surf2)
                        .clickable { picker = true },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Default.Add, "Tambah aplikasi", tint = Ink, modifier = Modifier.size(16.dp))
                }
            }
            PagedReorderGrid(
                items = apps,
                keyOf = { it.id },
                pagerState = appPager,
                modifier = if (compact && !wide) {
                    Modifier.fillMaxWidth().height(if (narrow) 166.dp else 192.dp)
                } else {
                    Modifier.weight(1f).fillMaxWidth()
                },
                gap = gap,
                onTap = { a ->
                    Core.conn.launch(a.id)
                    Core.toasts.tryEmit("Membuka ${a.name} di PC…")
                },
                onLongTap = { a -> removing = a },
                onReorder = { reordered -> scope.launch { Core.store.setApps(reordered) } },
                onAdd = { picker = true },
            ) { app, isGhost ->
                AppGridTile(app = app, compact = compact || narrow, ghost = isGhost)
            }
        }
    }

    val macroBlock: @Composable (Modifier) -> Unit = { blockMod ->
        Column(blockMod, verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text("Macro", color = Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                if (folders.isNotEmpty()) {
                    Row(
                        Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        MiniFilterChip("Semua", curFolder.isEmpty()) { curFolder = "" }
                        folders.forEach { f ->
                            MiniFilterChip(f, curFolder.equals(f, ignoreCase = true)) { curFolder = f }
                        }
                    }
                } else {
                    PageDots(macroPageCount, macroPager.currentPage, Modifier.weight(1f))
                    if (macroPageCount <= 1) Spacer(Modifier.weight(1f))
                }
                if (hasSoundMacros) {
                    Row(
                        Modifier
                            .height(if (narrow) 26.dp else 30.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(Surf2)
                            .clickable {
                                Core.conn.stopSounds()
                                Core.toasts.tryEmit("Suara dihentikan")
                            }
                            .padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Icon(Icons.Default.Stop, "Stop suara", tint = Danger, modifier = Modifier.size(14.dp))
                        Text("Stop", color = Danger, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    }
                }
                Box(
                    Modifier
                        .size(if (narrow) 26.dp else 30.dp)
                        .clip(RoundedCornerShape(9.dp))
                        .background(Surf2)
                        .clickable {
                            Core.editingMacro.value = null
                            Core.macroEditorOpen.value = true
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Default.Add, "Macro baru", tint = Ink, modifier = Modifier.size(16.dp))
                }
            }

            if (prog.running) {
                val totalOps = (prog.totalSteps * prog.totalLoops).coerceAtLeast(1)
                val doneOps = ((prog.loop - 1).coerceAtLeast(0) * prog.totalSteps + prog.step).coerceIn(0, totalOps)
                val fraction = doneOps.toFloat() / totalOps.toFloat()
                Column(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(Surf)
                        .padding(horizontal = 10.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Icon(Icons.Default.Bolt, null, tint = Good, modifier = Modifier.size(15.dp))
                        Text(
                            "${prog.name.ifBlank { "Macro" }} · ${prog.step}/${prog.totalSteps}",
                            color = Ink, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
                        )
                        Text(
                            "Stop",
                            color = Danger, fontSize = 12.sp, fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.clickable {
                                Core.conn.macroCancel()
                                Core.toasts.tryEmit("Macro dihentikan")
                            },
                        )
                    }
                    LinearProgressIndicator(
                        progress = { fraction },
                        modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)),
                        color = Ink,
                        trackColor = Surf2,
                    )
                }
            }

            PagedReorderGrid(
                items = visibleMacros,
                keyOf = { it.id },
                pagerState = macroPager,
                modifier = if (compact && !wide) {
                    Modifier.fillMaxWidth().height(if (narrow) 166.dp else 192.dp)
                } else {
                    Modifier.weight(1f).fillMaxWidth()
                },
                gap = gap,
                onTap = { m ->
                    val isRunning = prog.running && prog.id == m.id
                    val isPureSound = m.steps.size == 1 && m.steps[0].kind == "sound"
                    if (isRunning && !isPureSound) {
                        Core.conn.macroCancel()
                        Core.toasts.tryEmit("Macro dihentikan")
                    } else {
                        Core.conn.macroRun(m)
                        Core.toasts.tryEmit(if (isPureSound) "Memutar ${m.name}…" else "Menjalankan ${m.name}…")
                    }
                },
                onLongTap = { m ->
                    Core.editingMacro.value = m
                    Core.macroEditorOpen.value = true
                },
                onReorder = { reorderedVisible ->
                    scope.launch {
                        if (curFolder.isEmpty()) {
                            Core.store.setMacros(reorderedVisible)
                        } else {
                            var k = 0
                            val merged = macros.map { existing ->
                                if (existing.folder.trim().equals(curFolder, ignoreCase = true) && k < reorderedVisible.size) {
                                    reorderedVisible[k++]
                                } else existing
                            }
                            Core.store.setMacros(merged)
                        }
                    }
                },
                onAdd = {
                    Core.editingMacro.value = null
                    Core.macroEditorOpen.value = true
                },
            ) { m, isGhost ->
                val isRunning = prog.running && prog.id == m.id
                MacroGridTile(
                    macro = m,
                    running = isRunning,
                    compact = compact || narrow,
                    ghost = isGhost,
                )
            }

            if (folders.isNotEmpty() && macroPageCount > 1) {
                PageDots(macroPageCount, macroPager.currentPage, Modifier.fillMaxWidth())
            }
        }
    }

    if (wide) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            appsBlock(Modifier.weight(1f).fillMaxHeight())
            Box(Modifier.width(1.dp).fillMaxHeight().background(Line.copy(alpha = 0.28f)))
            macroBlock(Modifier.weight(1f).fillMaxHeight())
        }
    } else if (compact) {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = if (narrow) 10.dp else 16.dp, vertical = 6.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            appsBlock(Modifier.fillMaxWidth())
            Box(Modifier.fillMaxWidth().height(1.dp).background(Line.copy(alpha = 0.25f)))
            macroBlock(Modifier.fillMaxWidth())
            Spacer(Modifier.height(8.dp))
        }
    } else {
        Column(
            Modifier
                .fillMaxSize()
                .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            appsBlock(Modifier.weight(1f).fillMaxWidth())
            Box(Modifier.fillMaxWidth().height(1.dp).background(Line.copy(alpha = 0.25f)))
            macroBlock(Modifier.weight(1.06f).fillMaxWidth())
        }
    }

    if (picker) {
        AppPickerDialog(
            selected = apps.map { it.id }.toSet(),
            onPick = { a ->
                scope.launch {
                    Core.store.setApps(if (apps.any { it.id == a.id }) apps.filter { it.id != a.id } else apps + a)
                }
            },
            onDismiss = { picker = false },
        )
    }

    removing?.let { a ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Hapus ${a.name}?") },
            text = { Text("Hanya menghapus tombol di HP. Aplikasi di PC tidak terpengaruh.") },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch { Core.store.setApps(apps.filter { it.id != a.id }) }
                    removing = null
                }) { Text("Hapus", color = Danger) }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Batal") } },
        )
    }
}

@Composable
private fun MiniFilterChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .height(26.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(if (selected) Ink else Surf)
            .clickable(onClick = onClick)
            .padding(horizontal = 9.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (selected) Bg else Muted,
            fontSize = 11.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun AppGridTile(app: AppItem, compact: Boolean, ghost: Boolean) {
    Column(
        Modifier
            .fillMaxSize()
            .background(if (ghost) Surf2 else Surf)
            .padding(if (compact) 5.dp else 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        AppIconBadge(
            app = app,
            size = if (compact) 30.dp else 44.dp,
            fontSize = if (compact) 14.sp else 18.sp,
        )
        Spacer(Modifier.height(if (compact) 4.dp else 8.dp))
        Text(
            app.name,
            color = Ink,
            fontSize = if (compact) 10.5.sp else 12.sp,
            lineHeight = if (compact) 12.5.sp else 14.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
            maxLines = 2,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun MacroGridTile(macro: Macro, running: Boolean, compact: Boolean, ghost: Boolean) {
    val hasSound = macro.steps.any { it.kind == "sound" }
    val isPureSound = macro.steps.size == 1 && macro.steps[0].kind == "sound"
    val bg = when {
        running -> Ink
        ghost -> Surf2
        else -> Surf
    }
    val fg = if (running) Bg else Ink
    val sub = if (isPureSound) {
        "${macro.steps[0].ms.coerceIn(0, 100)}%"
    } else {
        buildString {
            append("${macro.steps.size} langkah")
            if (macro.repeat > 1) append(" · ${macro.repeat}×")
        }
    }
    Column(
        Modifier
            .fillMaxSize()
            .background(bg)
            .padding(if (compact) 5.dp else 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            Modifier
                .size(if (compact) 28.dp else 38.dp)
                .clip(RoundedCornerShape(if (compact) 10.dp else 12.dp))
                .background(if (running) Bg.copy(alpha = 0.14f) else Surf2),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (hasSound) Icons.Default.VolumeUp else Icons.Default.Bolt,
                contentDescription = null,
                tint = fg,
                modifier = Modifier.size(if (compact) 16.dp else 21.dp),
            )
        }
        Spacer(Modifier.height(if (compact) 4.dp else 7.dp))
        Text(
            macro.name,
            color = fg,
            fontSize = if (compact) 11.sp else 12.5.sp,
            lineHeight = if (compact) 13.sp else 14.sp,
            fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center,
            maxLines = if (compact) 1 else 2,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            sub,
            color = if (running) Bg.copy(alpha = 0.7f) else Muted,
            fontSize = 10.sp,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Daftar aplikasi dari PC (menu Start). Dipakai di halaman Aplikasi dan editor Macro. */
@Composable
fun AppPickerDialog(selected: Set<String>, onPick: (AppItem) -> Unit, onDismiss: () -> Unit) {
    val list by Core.conn.pcApps.collectAsStateWithLifecycle()
    val st by Core.conn.state.collectAsStateWithLifecycle()
    val landscape = isLandscape()
    var q by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { Core.conn.requestApps() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Aplikasi di PC") },
        text = {
            Column {
                OutlinedTextField(
                    value = q, onValueChange = { q = it }, singleLine = true,
                    placeholder = { Text("Cari aplikasi…") }, modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                val l = list
                when {
                    l == null && st != Conn.Online ->
                        Text("Tidak terhubung ke PC.", color = Muted, modifier = Modifier.padding(16.dp))
                    l == null ->
                        Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(color = Ink)
                        }
                    else -> LazyColumn(Modifier.heightIn(max = if (landscape) 180.dp else 380.dp)) {
                        items(l.filter { it.name.contains(q, ignoreCase = true) }, key = { it.id }) { a ->
                            Row(
                                Modifier.fillMaxWidth().clickable { onPick(a) }.padding(vertical = 8.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                AppIconBadge(a, size = 34.dp, fontSize = 15.sp)
                                Spacer(Modifier.width(12.dp))
                                Text(a.name, color = Ink, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (a.id in selected) Icon(Icons.Default.Check, null, tint = Good)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Selesai") } },
    )
}
