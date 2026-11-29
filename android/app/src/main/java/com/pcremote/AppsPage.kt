package com.pcremote

import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Base64
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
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
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Bolt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Tune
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
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private const val PAGE_COLS = 3
private const val PAGE_ROWS = 2
private const val PAGE_SIZE = PAGE_COLS * PAGE_ROWS // 6 tombol per slide
private val APP_QUICK_FOLDERS = listOf("Kerja", "Coding", "Desain", "Media", "Gaming")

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
 * Grid 3×2 (6 tombol per slide) bebas konflik gestur:
 * - Mode normal (reordering=false): tap cepat & tekan-tahan 100% native via combinedClickable + HorizontalPager mulus.
 * - Mode susun (reordering=true): sentuh langsung seret (tanpa tunggu tekan-tahan) untuk ubah posisi di slide maupun lintas slide.
 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun <T> PagedLauncherGrid(
    items: List<T>,
    keyOf: (T) -> String,
    pagerState: PagerState,
    reordering: Boolean,
    modifier: Modifier = Modifier,
    gap: Dp = 8.dp,
    onTap: (T) -> Unit,
    onLongTap: (T) -> Unit,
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

    val shown = if (draggingKey != null) working else items
    val pageCount = maxOf(1, (shown.size + PAGE_SIZE - 1) / PAGE_SIZE)

    val latestItems = rememberUpdatedState(items)
    val latestKeyOf = rememberUpdatedState(keyOf)
    val latestOnReorder = rememberUpdatedState(onReorder)
    val latestPageCount = rememberUpdatedState(pageCount)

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
    LaunchedEffect(draggingKey, edgeDir) {
        val dKey = draggingKey ?: return@LaunchedEffect
        if (edgeDir == 0) return@LaunchedEffect
        while (draggingKey == dKey && edgeDir != 0) {
            delay(420L)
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

    val dragMod = if (reordering) {
        Modifier.pointerInput(Unit) {
            detectDragGestures(
                onDragStart = { startOffset ->
                    val w = boxSize.width.toFloat()
                    val h = boxSize.height.toFloat()
                    if (w <= 0f || h <= 0f) return@detectDragGestures
                    val col = (startOffset.x / (w / PAGE_COLS)).toInt().coerceIn(0, PAGE_COLS - 1)
                    val row = (startOffset.y / (h / PAGE_ROWS)).toInt().coerceIn(0, PAGE_ROWS - 1)
                    val idx = pagerState.currentPage * PAGE_SIZE + row * PAGE_COLS + col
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
            val start = page * PAGE_SIZE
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
                            if (idx in shown.indices) {
                                val item = shown[idx]
                                val isDraggingThis = draggingKey == keyOf(item)
                                if (isDraggingThis) {
                                    Box(
                                        Modifier
                                            .weight(1f)
                                            .fillMaxHeight()
                                            .clip(RoundedCornerShape(18.dp))
                                            .background(Surf2.copy(alpha = 0.35f))
                                            .border(1.dp, Line.copy(alpha = 0.65f), RoundedCornerShape(18.dp)),
                                    )
                                } else {
                                    val cellMod = Modifier
                                        .weight(1f)
                                        .fillMaxHeight()
                                        .clip(RoundedCornerShape(18.dp))
                                        .let { m ->
                                            if (reordering) {
                                                m.border(1.dp, Ink.copy(alpha = 0.45f), RoundedCornerShape(18.dp))
                                            } else {
                                                m.border(1.dp, CardBorder, RoundedCornerShape(18.dp))
                                                    .combinedClickable(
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
                            } else {
                                Spacer(Modifier.weight(1f).fillMaxHeight())
                            }
                        }
                    }
                }
            }
        }

        // Bayangan tombol mengambang yang mengikuti jari saat mode susun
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
                        .border(1.5.dp, Ink.copy(alpha = 0.75f), RoundedCornerShape(18.dp)),
                ) {
                    tileContent(ghost, true)
                }
            }
        }
    }
}

@Composable
private fun ActiveProgressStrip(
    prog: MacroProgress,
    soundProg: SoundProgress,
    compact: Boolean,
    iconOnlyStop: Boolean = false,
) {
    if (!prog.running && !soundProg.playing) return

    var nowMs by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(soundProg.playing, soundProg.startedAt) {
        if (soundProg.playing) {
            while (true) {
                nowMs = SystemClock.elapsedRealtime()
                delay(50L)
            }
        }
    }

    val isMacro = prog.running
    val title = if (isMacro) {
        "${prog.name.ifBlank { "Macro" }} · ${prog.step}/${prog.totalSteps}"
    } else {
        val elapsedSec = ((nowMs - soundProg.startedAt).coerceAtLeast(0L) / 1000.0)
        val durSec = soundProg.durMs / 1000.0
        val baseName = soundProg.name.ifBlank { "Suara" }
        if (soundProg.durMs > 0) "$baseName · ${fmtTime(elapsedSec.coerceAtMost(durSec))} / ${fmtTime(durSec)}" else baseName
    }

    val fraction: Float? = if (isMacro) {
        val totalOps = (prog.totalSteps * prog.totalLoops).coerceAtLeast(1)
        val doneOps = ((prog.loop - 1).coerceAtLeast(0) * prog.totalSteps + prog.step).coerceIn(0, totalOps)
        doneOps.toFloat() / totalOps.toFloat()
    } else if (soundProg.durMs > 0) {
        val elapsed = (nowMs - soundProg.startedAt).coerceAtLeast(0L)
        (elapsed.toFloat() / soundProg.durMs.toFloat()).coerceIn(0f, 1f)
    } else {
        null
    }

    Column(
        Modifier
            .fillMaxWidth()
            .surfaceCard(14.dp)
            .padding(horizontal = if (compact) 10.dp else 12.dp, vertical = if (compact) 6.dp else 9.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Icon(
                if (isMacro) Icons.Default.Bolt else Icons.Default.VolumeUp,
                contentDescription = null,
                tint = Good,
                modifier = Modifier.size(16.dp),
            )
            Text(
                title,
                color = Ink,
                fontSize = if (compact) 11.5.sp else 12.5.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Row(
                Modifier
                    .clip(RoundedCornerShape(9.dp))
                    .background(Surf2)
                    .clickable {
                        if (isMacro) {
                            Core.conn.macroCancel()
                            Core.toasts.tryEmit("Macro dihentikan")
                        } else {
                            Core.conn.stopSounds()
                            Core.toasts.tryEmit("Suara dihentikan")
                        }
                    }
                    .padding(horizontal = if (iconOnlyStop) 6.dp else 8.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                Icon(Icons.Default.Stop, "Stop", tint = Danger, modifier = Modifier.size(if (iconOnlyStop) 15.dp else 13.dp))
                if (!iconOnlyStop) {
                    Text("Stop", color = Danger, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        if (fraction != null) {
            LinearProgressIndicator(
                progress = { fraction },
                modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)),
                color = Ink,
                trackColor = Surf2,
            )
        } else {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().height(4.dp).clip(RoundedCornerShape(2.dp)),
                color = Ink,
                trackColor = Surf2,
            )
        }
    }
}

@Composable
fun AppsPage() {
    val appsState by Core.store.apps.collectAsStateWithLifecycle<List<AppItem>?>(initialValue = null)
    val macrosState by Core.store.macros.collectAsStateWithLifecycle<List<Macro>?>(initialValue = null)
    val apps = appsState.orEmpty()
    val macros = macrosState.orEmpty()
    val pcApps by Core.conn.pcApps.collectAsStateWithLifecycle()
    val connState by Core.conn.state.collectAsStateWithLifecycle()
    val prog by Core.conn.macroProg.collectAsStateWithLifecycle()
    val soundProg by Core.conn.soundProg.collectAsStateWithLifecycle()

    var picker by remember { mutableStateOf(false) }
    var appMenu by remember { mutableStateOf<AppItem?>(null) }
    var appFolderEdit by remember { mutableStateOf<AppItem?>(null) }
    var macroMenu by remember { mutableStateOf<Macro?>(null) }
    var appReordering by remember { mutableStateOf(false) }
    var macroReordering by remember { mutableStateOf(false) }
    var curAppFolder by rememberSaveable { mutableStateOf("") }
    var curMacroFolder by rememberSaveable { mutableStateOf("") }
    var screenSubTab by rememberSaveable { mutableIntStateOf(0) } // 0 = Aplikasi, 1 = Macro saat mode tampil layar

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
        if (appsState != null && curAppFolder.isNotEmpty() && curAppFolder !in appFolders) curAppFolder = ""
    }
    LaunchedEffect(macrosState != null, macroFolders) {
        if (macrosState != null && curMacroFolder.isNotEmpty() && curMacroFolder !in macroFolders) curMacroFolder = ""
    }
    val visibleApps = remember(apps, curAppFolder) {
        if (curAppFolder.isEmpty()) apps else apps.filter { it.folder.trim().equals(curAppFolder, ignoreCase = true) }
    }
    val visibleMacros = remember(macros, curMacroFolder) {
        if (curMacroFolder.isEmpty()) macros else macros.filter { it.folder.trim().equals(curMacroFolder, ignoreCase = true) }
    }

    val appPageCount = maxOf(1, (visibleApps.size + PAGE_SIZE - 1) / PAGE_SIZE)
    val macroPageCount = maxOf(1, (visibleMacros.size + PAGE_SIZE - 1) / PAGE_SIZE)
    val appPager = rememberPagerState(initialPage = 0, pageCount = { appPageCount })
    val macroPager = rememberPagerState(initialPage = 0, pageCount = { macroPageCount })

    // Pastikan saat halaman Launcher baru dibuka (atau pindah folder) selalu mulai di slide pertama (halaman 0),
    // hanya geser ke slide baru ketika pengguna benar-benar menambah item setelah data awal termuat.
    var prevAppsFolder by remember { mutableStateOf(curAppFolder) }
    var prevAppsCount by remember { mutableIntStateOf(-1) }
    var prevMacrosFolder by remember { mutableStateOf(curMacroFolder) }
    var prevMacrosCount by remember { mutableIntStateOf(-1) }

    LaunchedEffect(appsState != null, curAppFolder, visibleApps.size) {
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
                if (visibleApps.size > prevAppsCount && visibleApps.size > PAGE_SIZE) {
                    appPager.animateScrollToPage((visibleApps.size - 1) / PAGE_SIZE)
                }
                prevAppsCount = visibleApps.size
            }
        }
    }
    LaunchedEffect(macrosState != null, curMacroFolder, visibleMacros.size) {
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
                if (visibleMacros.size > prevMacrosCount && visibleMacros.size > PAGE_SIZE) {
                    macroPager.animateScrollToPage((visibleMacros.size - 1) / PAGE_SIZE)
                }
                prevMacrosCount = visibleMacros.size
            }
        }
    }

    val wide = isWideLayout()
    val narrow = isNarrowPane()
    val screenOn = isScreenActive()
    val compact = isCompactChrome()
    val gap = if (narrow) 6.dp else if (compact) 8.dp else 10.dp

    val appsBlock: @Composable (Modifier) -> Unit = { blockMod ->
        Column(blockMod, verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (!screenOn) {
                    Text("Aplikasi", color = Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
                if (appReordering) {
                    Text(
                        "Geser tombol untuk urutkan",
                        color = Ink, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    DonePill { appReordering = false }
                } else {
                    if (appFolders.isNotEmpty()) {
                        Row(
                            Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            MiniFilterChip("Semua", curAppFolder.isEmpty()) { curAppFolder = "" }
                            appFolders.forEach { f ->
                                MiniFilterChip(f, curAppFolder.equals(f, ignoreCase = true)) { curAppFolder = f }
                            }
                        }
                    } else {
                        PageDots(appPageCount, appPager.currentPage, Modifier.weight(1f))
                        if (appPageCount <= 1) Spacer(Modifier.weight(1f))
                    }
                    AddIconBtn("Tambah aplikasi", compact = narrow) { picker = true }
                }
            }
            PagedLauncherGrid(
                items = visibleApps,
                keyOf = { it.id },
                pagerState = appPager,
                reordering = appReordering,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                gap = gap,
                onTap = { a ->
                    if (Core.conn.state.value !is Conn.Online) {
                        Core.toasts.tryEmit("Belum terhubung ke PC")
                    } else {
                        Core.conn.launch(a.id)
                        Core.toasts.tryEmit("Membuka ${a.name} di PC…")
                    }
                },
                onLongTap = { a -> appMenu = a },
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
                AppGridTile(app = app, compact = narrow, ghost = isGhost, iconOnly = screenOn)
            }
            if ((appFolders.isNotEmpty() || appReordering) && appPageCount > 1) {
                PageDots(appPageCount, appPager.currentPage, Modifier.fillMaxWidth())
            }
        }
    }

    val macroBlock: @Composable (Modifier, Boolean) -> Unit = { blockMod, showInlineProgress ->
        Column(blockMod, verticalArrangement = Arrangement.spacedBy(if (compact) 6.dp else 8.dp)) {
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                if (!screenOn) {
                    Text("Macro", color = Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
                if (macroReordering) {
                    Text(
                        "Geser tombol untuk urutkan",
                        color = Ink, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f),
                    )
                    DonePill { macroReordering = false }
                } else {
                    if (macroFolders.isNotEmpty()) {
                        Row(
                            Modifier.weight(1f).horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            MiniFilterChip("Semua", curMacroFolder.isEmpty()) { curMacroFolder = "" }
                            macroFolders.forEach { f ->
                                MiniFilterChip(f, curMacroFolder.equals(f, ignoreCase = true)) { curMacroFolder = f }
                            }
                        }
                    } else {
                        PageDots(macroPageCount, macroPager.currentPage, Modifier.weight(1f))
                        if (macroPageCount <= 1) Spacer(Modifier.weight(1f))
                    }
                    AddIconBtn("Macro baru", compact = narrow) {
                        Core.editingMacro.value = null
                        Core.macroEditorOpen.value = true
                    }
                }
            }

            if (showInlineProgress) {
                ActiveProgressStrip(prog = prog, soundProg = soundProg, compact = compact || narrow, iconOnlyStop = screenOn)
            }

            PagedLauncherGrid(
                items = visibleMacros,
                keyOf = { it.id },
                pagerState = macroPager,
                reordering = macroReordering,
                modifier = Modifier.weight(1f).fillMaxWidth(),
                gap = gap,
                onTap = { m ->
                    if (Core.conn.state.value !is Conn.Online) {
                        Core.toasts.tryEmit("Belum terhubung ke PC")
                        return@PagedLauncherGrid
                    }
                    val isRunning = prog.running && prog.id == m.id
                    val isPureSound = m.steps.size == 1 && m.steps[0].kind == "sound"
                    if (isRunning && !isPureSound) {
                        Core.conn.macroCancel()
                        Core.toasts.tryEmit("Macro dihentikan")
                    } else {
                        Core.conn.macroRun(m)
                    }
                },
                onLongTap = { m -> macroMenu = m },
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
                    compact = narrow,
                    ghost = isGhost,
                    hideSub = screenOn,
                )
            }

            if ((macroFolders.isNotEmpty() || macroReordering) && macroPageCount > 1) {
                PageDots(macroPageCount, macroPager.currentPage, Modifier.fillMaxWidth())
            }
        }
    }

    if (screenOn) {
        // Mode tampil layar (portrait maupun landscape split): 1 grid 3×2 penuh + switcher ikon-saja di bawah
        val sub = screenSubTab.coerceIn(0, 1)
        Column(
            Modifier
                .fillMaxSize()
                .padding(horizontal = if (narrow) 10.dp else 16.dp, vertical = if (narrow) 4.dp else 8.dp),
            verticalArrangement = Arrangement.spacedBy(if (narrow) 6.dp else 8.dp),
        ) {
            if (sub == 0) {
                appsBlock(Modifier.weight(1f).fillMaxWidth())
            } else {
                macroBlock(Modifier.weight(1f).fillMaxWidth(), false)
            }
            ActiveProgressStrip(prog = prog, soundProg = soundProg, compact = true, iconOnlyStop = true)
            Row(
                Modifier
                    .fillMaxWidth()
                    .surfaceCard(16.dp)
                    .padding(3.dp),
                horizontalArrangement = Arrangement.spacedBy(3.dp),
            ) {
                listOf("Aplikasi" to Icons.Default.Apps, "Macro" to Icons.Default.Bolt).forEachIndexed { i, (desc, icon) ->
                    val sel = sub == i
                    Box(
                        Modifier
                            .weight(1f)
                            .height(if (narrow) 30.dp else 34.dp)
                            .clip(RoundedCornerShape(13.dp))
                            .background(if (sel) Ink else Surf)
                            .clickable {
                                appReordering = false
                                macroReordering = false
                                screenSubTab = i
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            icon,
                            contentDescription = desc,
                            tint = if (sel) Bg else Muted,
                            modifier = Modifier.size(if (narrow) 17.dp else 19.dp),
                        )
                    }
                }
            }
        }
    } else if (wide) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            appsBlock(Modifier.weight(1f).fillMaxHeight())
            Box(Modifier.width(1.dp).fillMaxHeight().background(Line.copy(alpha = 0.28f)))
            macroBlock(Modifier.weight(1f).fillMaxHeight(), true)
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
            macroBlock(Modifier.weight(1.06f).fillMaxWidth(), true)
        }
    }

    if (picker) {
        AppPickerDialog(
            selected = apps.map { it.id }.toSet(),
            onPick = { a ->
                val target = if (curAppFolder.isNotEmpty()) a.copy(folder = curAppFolder) else a
                Core.scope.launch { Core.store.toggleApp(target) }
            },
            onDismiss = { picker = false },
        )
    }

    appMenu?.let { a ->
        ItemActionDialog(
            title = a.name,
            subtitle = if (a.folder.isNotBlank()) "Folder: ${a.folder}" else null,
            primaryLabel = "Atur Folder",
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
        AppFolderDialog(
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
        ItemActionDialog(
            title = m.name,
            subtitle = if (m.folder.isNotBlank()) "Folder: ${m.folder}" else "${m.steps.size} langkah",
            primaryLabel = "Edit Macro",
            primaryIcon = Icons.Default.Edit,
            onPrimary = {
                macroMenu = null
                Core.editingMacro.value = m
                Core.macroEditorOpen.value = true
            },
            onReorder = {
                macroMenu = null
                appReordering = false
                macroReordering = true
            },
            onDelete = {
                macroMenu = null
                Core.scope.launch { Core.store.deleteMacro(m.id) }
                Core.toasts.tryEmit("Macro dihapus")
            },
            onDismiss = { macroMenu = null },
        )
    }
}

@Composable
private fun AddIconBtn(desc: String, compact: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .size(if (compact) 26.dp else 30.dp)
            .surfaceCard(9.dp, bg = Surf2)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        Icon(Icons.Default.Add, desc, tint = Ink, modifier = Modifier.size(16.dp))
    }
}

@Composable
private fun DonePill(onClick: () -> Unit) {
    Box(
        Modifier
            .height(28.dp)
            .clip(RoundedCornerShape(10.dp))
            .background(Ink)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text("Selesai", color = Bg, fontSize = 11.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
    }
}

@Composable
private fun ItemActionDialog(
    title: String,
    subtitle: String?,
    primaryLabel: String,
    primaryIcon: ImageVector,
    onPrimary: () -> Unit,
    onReorder: () -> Unit,
    onDelete: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis)
                if (!subtitle.isNullOrBlank()) {
                    Text(subtitle, color = Muted, fontSize = 12.sp, fontWeight = FontWeight.Normal)
                }
            }
        },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                ActionOptionRow(primaryLabel, primaryIcon, onClick = onPrimary)
                ActionOptionRow("Atur Urutan (Drag & Drop)", Icons.Default.Tune, onClick = onReorder)
                ActionOptionRow("Hapus", Icons.Default.Delete, danger = true, onClick = onDelete)
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Batal") } },
    )
}

@Composable
private fun ActionOptionRow(
    label: String,
    icon: ImageVector,
    danger: Boolean = false,
    onClick: () -> Unit,
) {
    val fg = if (danger) Danger else Ink
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(Surf2)
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Icon(icon, null, tint = fg, modifier = Modifier.size(19.dp))
        Text(label, color = fg, fontSize = 14.sp, fontWeight = FontWeight.Medium)
    }
}

@Composable
private fun AppFolderDialog(
    app: AppItem,
    existingFolders: List<String>,
    onSave: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var folder by remember { mutableStateOf(app.folder) }
    val suggestions = remember(existingFolders) {
        (existingFolders + APP_QUICK_FOLDERS).distinct()
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Folder · ${app.name}", maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedTextField(
                    value = folder,
                    onValueChange = { folder = it.take(20) },
                    label = { Text("Nama folder (kosongkan untuk tanpa folder)") },
                    singleLine = true,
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
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(folder.trim()) }) { Text("Simpan") }
        },
        dismissButton = {
            Row {
                if (app.folder.isNotBlank()) {
                    TextButton(onClick = { onSave("") }) { Text("Hapus folder", color = Danger) }
                }
                TextButton(onClick = onDismiss) { Text("Batal") }
            }
        },
    )
}

@Composable
private fun MiniFilterChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .height(26.dp)
            .surfaceCard(10.dp, bg = if (selected) Ink else Surf, showBorder = !selected)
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
private fun AppGridTile(app: AppItem, compact: Boolean, ghost: Boolean, iconOnly: Boolean = false) {
    val logoOnly = iconOnly && app.icon.isNotBlank()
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
            size = if (logoOnly) (if (compact) 38.dp else 48.dp) else (if (compact) 32.dp else 44.dp),
            fontSize = if (compact) 14.sp else 18.sp,
        )
        if (!logoOnly) {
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
}

@Composable
private fun MacroGridTile(macro: Macro, running: Boolean, compact: Boolean, ghost: Boolean, hideSub: Boolean = false) {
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
        if (!hideSub) {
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
}

/** Daftar aplikasi dari PC (menu Start). Dipakai di halaman Launcher dan editor Macro. */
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
