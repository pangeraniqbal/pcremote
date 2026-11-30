package com.pcremote

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.math.abs

private data class LyricLine(val sec: Double, val text: String)

private sealed interface LyricsState {
    data object Idle : LyricsState
    data object Loading : LyricsState
    data class Loaded(val lines: List<LyricLine>, val synced: Boolean, val source: String) : LyricsState
    data class Error(val msg: String) : LyricsState
}

private val lyricsCache = object : LinkedHashMap<String, LyricsState.Loaded>(32, 0.75f, true) {
    override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, LyricsState.Loaded>?) = size > 30
}

private val lyricsHttp = OkHttpClient.Builder()
    .connectTimeout(5, TimeUnit.SECONDS)
    .readTimeout(6, TimeUnit.SECONDS)
    .build()

private val EXT_RX = Regex("(?i)\\.(mp3|flac|wav|m4a|ogg|aac|mp4|mkv|webm)$")
private val YT_SUFFIX_RX = Regex("(?i)\\s*[-–|]\\s*(youtube music|youtube)\\s*$")
private val NOISE_TAG_RX = Regex("(?i)\\s*[(\\[][^)\\]]*(official|lyric|video|audio|visualizer|live|hd|4k|mv|remaster|karaoke)[^)\\]]*[)\\]]")
private val ARTIST_SUFFIX_RX = Regex("(?i)\\s*(-\\s*topic|vevo|official)\\s*$")
private val LRC_LINE_RX = Regex("^((?:\\[\\d{1,3}:\\d{2}(?:[.:]\\d{1,3})?])+)(.*)$")
private val LRC_TAG_RX = Regex("\\[(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?]")

private fun cleanTrack(rawTitle: String, rawArtist: String): Pair<String, String> {
    var title = rawTitle.trim()
        .replace(EXT_RX, "")
        .replace(YT_SUFFIX_RX, "")
        .replace(NOISE_TAG_RX, "")
        .trim()

    val rawArtistClean = rawArtist.trim()
    var artist = rawArtistClean.replace(ARTIST_SUFFIX_RX, "").trim()

    val sep = title.indexOf(" - ")
    if (sep > 0 && sep + 3 < title.length) {
        val left = title.substring(0, sep).trim()
        val right = title.substring(sep + 3).trim()
        val artistIsChannel = !rawArtistClean.equals(artist, ignoreCase = true)
        if (artist.isBlank() || left.equals(artist, ignoreCase = true) || artist.contains(left, ignoreCase = true) || artistIsChannel) {
            artist = left.replace(ARTIST_SUFFIX_RX, "").trim()
            title = right
        }
    }
    return title to artist
}

private fun encQuery(s: String): String = URLEncoder.encode(s, "UTF-8")
private fun encPath(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

private fun httpGet(url: String, userAgent: String? = null): String? = runCatching {
    val rb = Request.Builder().url(url)
    if (userAgent != null) rb.header("User-Agent", userAgent)
    lyricsHttp.newCall(rb.build()).execute().use { r ->
        if (r.isSuccessful) r.body?.string() else null
    }
}.getOrNull()

private fun parseSynced(raw: String): List<LyricLine> {
    val out = ArrayList<LyricLine>()
    for (line in raw.lines()) {
        val m = LRC_LINE_RX.matchEntire(line.trim()) ?: continue
        val tags = LRC_TAG_RX.findAll(m.groupValues[1]).toList()
        val text = m.groupValues[2].trim().ifEmpty { "♪" }
        for (t in tags) {
            val min = t.groupValues[1].toDoubleOrNull() ?: continue
            val sec = t.groupValues[2].toDoubleOrNull() ?: continue
            val fracStr = t.groupValues[3]
            val frac = when (fracStr.length) {
                0 -> 0.0
                1 -> (fracStr.toDoubleOrNull() ?: 0.0) / 10.0
                2 -> (fracStr.toDoubleOrNull() ?: 0.0) / 100.0
                else -> (fracStr.toDoubleOrNull() ?: 0.0) / 1000.0
            }
            out.add(LyricLine(min * 60.0 + sec + frac, text))
        }
    }
    out.sortBy { it.sec }
    return out
}

private fun parsePlain(raw: String): List<LyricLine> =
    raw.lines()
        .map { it.trim() }
        .dropWhile { it.isEmpty() || it.startsWith("Paroles de la chanson", ignoreCase = true) }
        .filter { it.isNotEmpty() }
        .map { LyricLine(0.0, it) }

private fun parseLrclibObject(o: JSONObject, source: String): LyricsState.Loaded? {
    val synced = o.optString("syncedLyrics").trim()
    if (synced.isNotEmpty()) {
        val lines = parseSynced(synced)
        if (lines.isNotEmpty()) return LyricsState.Loaded(lines, true, source)
    }
    val plain = o.optString("plainLyrics").trim()
    if (plain.isNotEmpty()) {
        val lines = parsePlain(plain)
        if (lines.isNotEmpty()) return LyricsState.Loaded(lines, false, source)
    }
    return null
}

private suspend fun fetchLyrics(rawTitle: String, rawArtist: String, dur: Double): LyricsState {
    val key = "${rawTitle.trim().lowercase()}|${rawArtist.trim().lowercase()}"
    synchronized(lyricsCache) { lyricsCache[key] }?.let { return it }

    val (track, artist) = cleanTrack(rawTitle, rawArtist)
    if (track.isBlank()) return LyricsState.Error("Lirik tidak ditemukan untuk lagu ini.")

    val ua = "PCRemote/17.1 (https://github.com/pcremote)"
    val loaded = withContext(Dispatchers.IO) {
        // 1. LRCLIB exact
        if (artist.isNotBlank()) {
            val durPart = if (dur > 1.0) "&duration=${dur.toInt()}" else ""
            val exactUrl = "https://lrclib.net/api/get?track_name=${encQuery(track)}&artist_name=${encQuery(artist)}$durPart"
            httpGet(exactUrl, ua)?.let { body ->
                runCatching { parseLrclibObject(JSONObject(body), "LRCLIB") }.getOrNull()
            }?.let { return@withContext it }
        }

        // 2. LRCLIB search (parameterized -> artist+track -> track/split title)
        val searchUrls = buildList {
            if (artist.isNotBlank()) {
                add("https://lrclib.net/api/search?track_name=${encQuery(track)}&artist_name=${encQuery(artist)}")
                add("https://lrclib.net/api/search?q=${encQuery("$artist $track")}")
            }
            val dash = track.indexOf(" - ")
            if (dash > 0 && dash + 3 < track.length) {
                val pArtist = track.substring(0, dash).trim()
                val pTrack = track.substring(dash + 3).trim()
                add("https://lrclib.net/api/search?track_name=${encQuery(pTrack)}&artist_name=${encQuery(pArtist)}")
            }
            add("https://lrclib.net/api/search?q=${encQuery(track)}")
        }.distinct()
        for (url in searchUrls) {
            val body = httpGet(url, ua) ?: continue
            val arr = runCatching { JSONArray(body) }.getOrNull() ?: continue
            val items = (0 until arr.length()).mapNotNull { runCatching { arr.getJSONObject(it) }.getOrNull() }
            val withSync = items.filter { it.optString("syncedLyrics").isNotBlank() }
            val bestSync = if (dur > 1.0) withSync.minByOrNull { abs(it.optDouble("duration", dur) - dur) } else withSync.firstOrNull()
            if (bestSync != null) {
                parseLrclibObject(bestSync, "LRCLIB")?.let { return@withContext it }
            }
            val withPlain = items.filter { it.optString("plainLyrics").isNotBlank() }
            val bestPlain = if (dur > 1.0) withPlain.minByOrNull { abs(it.optDouble("duration", dur) - dur) } else withPlain.firstOrNull()
            if (bestPlain != null) {
                parseLrclibObject(bestPlain, "LRCLIB")?.let { return@withContext it }
            }
        }

        // 3. Lyrist
        val lyristUrl = if (artist.isNotBlank()) {
            "https://lyrist.vercel.app/api/${encPath(track)}/${encPath(artist)}"
        } else {
            "https://lyrist.vercel.app/api/${encPath(track)}"
        }
        httpGet(lyristUrl)?.let { body ->
            runCatching {
                val raw = JSONObject(body).optString("lyrics").trim()
                val lines = parsePlain(raw)
                if (lines.isNotEmpty()) LyricsState.Loaded(lines, false, "Lyrist") else null
            }.getOrNull()
        }?.let { return@withContext it }

        // 4. Lyrics.ovh
        if (artist.isNotBlank()) {
            val ovhUrl = "https://api.lyrics.ovh/v1/${encPath(artist)}/${encPath(track)}"
            httpGet(ovhUrl)?.let { body ->
                runCatching {
                    val raw = JSONObject(body).optString("lyrics").trim()
                    val lines = parsePlain(raw)
                    if (lines.isNotEmpty()) LyricsState.Loaded(lines, false, "Lyrics.ovh") else null
                }.getOrNull()
            }?.let { return@withContext it }
        }

        null
    }

    return if (loaded != null) {
        synchronized(lyricsCache) { lyricsCache[key] = loaded }
        loaded
    } else {
        LyricsState.Error("Lirik tidak ditemukan untuk lagu ini.")
    }
}

@Composable
fun MusicPage() {
    val c = Core.conn
    val m by c.media.collectAsStateWithLifecycle()
    val a by c.audio.collectAsStateWithLifecycle()

    // Posisi lagu dihitung lokal setiap 0,25 dtk saat lirik tampil (atau 0,5 dtk biasa) -> hemat jaringan & lirik presisi.
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    var drag by remember { mutableStateOf<Float?>(null) }
    var vdrag by remember { mutableStateOf<Float?>(null) }
    var vHoldUntil by remember { mutableLongStateOf(0L) }
    var lastVol by remember { mutableLongStateOf(0L) }
    var showLyrics by rememberSaveable { mutableStateOf(false) }
    var showMixer by rememberSaveable { mutableStateOf(false) }
    var retryTick by remember { mutableIntStateOf(0) }
    var lyricsState by remember { mutableStateOf<LyricsState>(LyricsState.Idle) }
    val lyricsListState = rememberLazyListState()
    val hf = LocalHapticFeedback.current
    val wide = isWideLayout()
    val narrow = isNarrowPane()
    val compact = isCompactChrome()

    LaunchedEffect(m.playing, showLyrics) {
        if (m.playing) while (true) {
            delay(if (showLyrics) 250L else 500L)
            now = SystemClock.elapsedRealtime()
        }
    }
    val raw = if (m.playing) m.pos + (now - m.at).coerceAtLeast(0L) / 1000.0 else m.pos
    val pos = if (m.dur > 0) raw.coerceIn(0.0, m.dur) else raw.coerceAtLeast(0.0)

    LaunchedEffect(vHoldUntil) {
        if (vHoldUntil > 0L) {
            val wait = (vHoldUntil - SystemClock.elapsedRealtime()).coerceAtLeast(0L)
            if (wait > 0L) delay(wait)
            vdrag = null
            vHoldUntil = 0L
        }
    }
    val volShown = if (vdrag != null && (SystemClock.elapsedRealtime() < vHoldUntil || vHoldUntil == 0L)) vdrag!! else a.vol.toFloat()
    val durMax = maxOf(m.dur.toFloat(), 1f)
    val seekShown = (drag ?: pos.toFloat()).coerceIn(0f, durMax)

    LaunchedEffect(m.title, m.artist, m.active, showLyrics, retryTick) {
        if (!showLyrics || !m.active || m.title.isBlank()) {
            lyricsState = LyricsState.Idle
            return@LaunchedEffect
        }
        val key = "${m.title.trim().lowercase()}|${m.artist.trim().lowercase()}"
        val cached = synchronized(lyricsCache) { lyricsCache[key] }
        if (cached != null) {
            lyricsState = cached
            return@LaunchedEffect
        }
        lyricsState = LyricsState.Loading
        lyricsState = fetchLyrics(m.title, m.artist, m.dur)
    }

    val loadedLyrics = lyricsState as? LyricsState.Loaded
    val activeIdx = if (loadedLyrics != null && loadedLyrics.synced) {
        loadedLyrics.lines.indexOfLast { it.sec <= pos + 0.25 }
    } else {
        -1
    }

    LaunchedEffect(loadedLyrics) {
        if (loadedLyrics != null) lyricsListState.scrollToItem(0)
    }

    LaunchedEffect(activeIdx, loadedLyrics) {
        if (loadedLyrics != null && loadedLyrics.synced && activeIdx >= 0) {
            lyricsListState.animateScrollToItem((activeIdx - 2).coerceAtLeast(0))
        }
    }

    val lyricsBody: @Composable (Modifier) -> Unit = { listMod ->
        when (val st = lyricsState) {
            LyricsState.Idle, LyricsState.Loading -> {
                Box(listMod.fillMaxWidth(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = Ink, modifier = Modifier.size(if (narrow) 22.dp else 28.dp))
                }
            }
            is LyricsState.Error -> {
                Column(
                    listMod.fillMaxWidth().padding(vertical = if (narrow) 6.dp else 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    Text(st.msg, color = Muted, fontSize = if (narrow) 12.sp else 14.sp, textAlign = TextAlign.Center)
                    TextButton(onClick = { retryTick++ }) { Text("Coba lagi", color = Ink, fontSize = if (narrow) 12.sp else 14.sp) }
                }
            }
            is LyricsState.Loaded -> {
                if (!narrow) {
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            if (st.synced) "Lirik tersinkronisasi" else "Lirik",
                            color = Muted, fontSize = 11.5.sp, fontWeight = FontWeight.Medium,
                        )
                        Text(st.source, color = Muted, fontSize = 10.5.sp)
                    }
                }
                LazyColumn(
                    state = lyricsListState,
                    modifier = listMod.fillMaxWidth(),
                    contentPadding = PaddingValues(vertical = if (narrow) 2.dp else 6.dp),
                    verticalArrangement = Arrangement.spacedBy(if (narrow) 6.dp else 10.dp),
                ) {
                    itemsIndexed(st.lines) { i, line ->
                        val isCurrent = st.synced && i == activeIdx
                        val rowMod = if (st.synced && m.canSeek) {
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { c.seek(line.sec) }.padding(vertical = if (narrow) 1.dp else 2.dp, horizontal = 4.dp)
                        } else {
                            Modifier.fillMaxWidth().padding(vertical = if (narrow) 1.dp else 2.dp, horizontal = 4.dp)
                        }
                        Text(
                            line.text,
                            color = if (isCurrent || !st.synced) Ink else Muted,
                            fontSize = if (narrow) (if (isCurrent) 14.sp else 12.sp) else (if (isCurrent) 17.sp else 14.sp),
                            lineHeight = if (narrow) (if (isCurrent) 18.sp else 16.sp) else (if (isCurrent) 23.sp else 20.sp),
                            fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal,
                            modifier = rowMod,
                        )
                    }
                }
            }
        }
    }

    val screenControlsBlock: @Composable () -> Unit = {
        val barH = if (narrow) 32.dp else 36.dp
        val skipSz = if (narrow) 32.dp else 40.dp
        val playSz = if (narrow) 40.dp else 50.dp
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(if (narrow) 4.dp else 8.dp)) {
            // Bar durasi ramping 1 baris (waktu kiri - slider - waktu kanan) agar ruang lirik maksimal
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(fmtTime(drag?.toDouble() ?: pos), color = Muted, fontSize = if (narrow) 10.sp else 11.sp, maxLines = 1)
                SlimSlider(
                    value = seekShown,
                    onValueChange = { drag = it },
                    onValueChangeFinished = {
                        drag?.let { c.seek(it.toDouble()) }
                        drag = null
                    },
                    valueRange = 0f..durMax,
                    enabled = m.active && m.canSeek,
                    modifier = Modifier.weight(1f),
                )
                Text(fmtTime(m.dur), color = Muted, fontSize = if (narrow) 10.sp else 11.sp, maxLines = 1)
            }

            // Transport ringkas
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                CircleBtn(Icons.Default.SkipPrevious, size = skipSz) { c.mediaCmd("prev") }
                CircleBtn(if (m.playing) Icons.Default.Pause else Icons.Default.PlayArrow, size = playSz, filled = true) { c.mediaCmd("playpause") }
                CircleBtn(Icons.Default.SkipNext, size = skipSz) { c.mediaCmd("next") }
            }

            // Volume utama ramping + tombol ikon pop-up Volume Aplikasi
            Row(
                Modifier.fillMaxWidth().height(barH),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Row(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .surfaceCard(12.dp)
                        .padding(horizontal = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        if (a.muted || a.vol == 0) Icons.Default.VolumeOff else Icons.Default.VolumeUp,
                        contentDescription = "Mute",
                        tint = if (a.muted) Danger else Ink,
                        modifier = Modifier
                            .size(if (narrow) 17.dp else 19.dp)
                            .clickable { c.toggleMute() },
                    )
                    SlimSlider(
                        value = volShown,
                        onValueChange = {
                            vdrag = it
                            vHoldUntil = 0L
                            val t = SystemClock.elapsedRealtime()
                            if (t - lastVol > 50) { lastVol = t; c.setVol(it.toInt()) }
                        },
                        onValueChangeFinished = {
                            vdrag?.let { c.setVol(it.toInt()) }
                            vHoldUntil = SystemClock.elapsedRealtime() + 300L
                        },
                        valueRange = 0f..100f,
                        modifier = Modifier.weight(1f),
                    )
                    Text("${volShown.toInt()}%", color = Muted, fontSize = if (narrow) 10.5.sp else 11.5.sp, textAlign = TextAlign.End, modifier = Modifier.width(if (narrow) 28.dp else 34.dp))
                }
                Box(
                    Modifier
                        .fillMaxHeight()
                        .width(if (narrow) 34.dp else 40.dp)
                        .surfaceCard(12.dp, bg = if (showMixer) Ink else Surf, showBorder = !showMixer)
                        .clickable {
                            hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            showMixer = true
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Default.Tune,
                        contentDescription = "Volume aplikasi",
                        tint = if (showMixer) Bg else Ink,
                        modifier = Modifier.size(if (narrow) 16.dp else 18.dp),
                    )
                }
            }
        }
    }

    val controlsBlock: @Composable (Boolean) -> Unit = { isCompactCtrl ->
        // Durasi / seek (CleanSlider presisi & rapi)
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            CleanSlider(
                value = seekShown,
                onValueChange = { drag = it },
                onValueChangeFinished = {
                    drag?.let { c.seek(it.toDouble()) }
                    drag = null
                },
                valueRange = 0f..durMax,
                enabled = m.active && m.canSeek,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(Modifier.fillMaxWidth().padding(horizontal = 2.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(fmtTime(drag?.toDouble() ?: pos), color = Muted, fontSize = 12.sp)
                Text(fmtTime(m.dur), color = Muted, fontSize = 12.sp)
            }
        }

        // Transport
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            CircleBtn(Icons.Default.SkipPrevious, size = if (isCompactCtrl) 52.dp else 62.dp) { c.mediaCmd("prev") }
            CircleBtn(if (m.playing) Icons.Default.Pause else Icons.Default.PlayArrow, size = if (isCompactCtrl) 70.dp else 82.dp, filled = true) { c.mediaCmd("playpause") }
            CircleBtn(Icons.Default.SkipNext, size = if (isCompactCtrl) 52.dp else 62.dp) { c.mediaCmd("next") }
        }

        // Volume utama + tombol ikon-saja pop-up Volume Mixer aplikasi di sampingnya
        Row(
            Modifier.fillMaxWidth().height(if (isCompactCtrl) 48.dp else 54.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .surfaceCard(18.dp)
                    .padding(horizontal = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                IconButton(onClick = { c.toggleMute() }, modifier = Modifier.size(34.dp)) {
                    Icon(if (a.muted || a.vol == 0) Icons.Default.VolumeOff else Icons.Default.VolumeUp, null, tint = if (a.muted) Danger else Ink, modifier = Modifier.size(21.dp))
                }
                CleanSlider(
                    value = volShown,
                    onValueChange = {
                        vdrag = it
                        vHoldUntil = 0L
                        val t = SystemClock.elapsedRealtime()
                        if (t - lastVol > 50) { lastVol = t; c.setVol(it.toInt()) }
                    },
                    onValueChangeFinished = {
                        vdrag?.let { c.setVol(it.toInt()) }
                        vHoldUntil = SystemClock.elapsedRealtime() + 300L
                    },
                    valueRange = 0f..100f,
                    modifier = Modifier.weight(1f),
                )
                Text("${volShown.toInt()}%", color = Muted, fontSize = 12.5.sp, fontWeight = FontWeight.Medium, textAlign = TextAlign.End, modifier = Modifier.width(36.dp))
            }
            Box(
                Modifier
                    .fillMaxHeight()
                    .width(50.dp)
                    .surfaceCard(18.dp, bg = if (showMixer) Ink else Surf, showBorder = !showMixer)
                    .clickable {
                        hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        showMixer = true
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    Icons.Default.Tune,
                    contentDescription = "Volume aplikasi",
                    tint = if (showMixer) Bg else Ink,
                    modifier = Modifier.size(21.dp),
                )
            }
        }
    }

    val compactTrackHeader: @Composable (Boolean) -> Unit = { iconOnlyBtn ->
        Row(
            Modifier.fillMaxWidth().surfaceCard(if (narrow) 12.dp else 16.dp).padding(horizontal = if (narrow) 8.dp else 12.dp, vertical = if (narrow) 6.dp else 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (narrow) 7.dp else 10.dp),
        ) {
            Box(
                Modifier
                    .size(if (narrow) 28.dp else 38.dp)
                    .clip(CircleShape)
                    .background(Surf2)
                    .let { if (m.playing) it.border(1.dp, Ink.copy(alpha = 0.4f), CircleShape) else it },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Default.MusicNote, null, tint = Ink, modifier = Modifier.size(if (narrow) 15.dp else 19.dp))
            }
            Column(Modifier.weight(1f)) {
                Text(
                    if (m.active && m.title.isNotBlank()) m.title else "Tidak ada media",
                    color = Ink, fontWeight = FontWeight.SemiBold, fontSize = if (narrow) 12.sp else 13.5.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                val sub = buildString {
                    if (m.artist.isNotBlank()) append(m.artist)
                    if (m.app.isNotBlank()) {
                        if (isNotEmpty()) append(" · ")
                        append(m.app)
                    }
                }
                if (sub.isNotBlank() && !narrow) {
                    Text(sub, color = Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                }
            }
            if (m.active && m.title.isNotBlank()) {
                if (iconOnlyBtn) {
                    Box(
                        Modifier
                            .size(if (narrow) 28.dp else 32.dp)
                            .clip(RoundedCornerShape(9.dp))
                            .background(if (showLyrics) Ink else Surf2)
                            .clickable { showLyrics = !showLyrics },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(
                            if (showLyrics) Icons.Default.Close else Icons.Default.Subtitles,
                            contentDescription = if (showLyrics) "Tutup lirik" else "Lirik",
                            tint = if (showLyrics) Bg else Ink,
                            modifier = Modifier.size(if (narrow) 16.dp else 18.dp),
                        )
                    }
                } else {
                    Pill(if (showLyrics) "Tutup" else "Lirik", showLyrics, compact = true, unselectedBg = Surf2) { showLyrics = !showLyrics }
                }
            }
        }
    }

    if (wide) {
        Row(
            Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (showLyrics && m.active && m.title.isNotBlank()) {
                Column(
                    Modifier.weight(1f).fillMaxHeight().surfaceCard(22.dp).padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Column(Modifier.weight(1f)) {
                            Text(m.title, color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (m.artist.isNotBlank()) Text(m.artist, color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                        Pill("Tutup", true, compact = true) { showLyrics = false }
                    }
                    lyricsBody(Modifier.weight(1f))
                }
            } else {
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .surfaceCard(22.dp)
                        .padding(14.dp),
                ) {
                    if (m.active && m.app.isNotBlank()) {
                        Box(
                            Modifier
                                .align(Alignment.TopStart)
                                .clip(RoundedCornerShape(9.dp))
                                .background(Surf2)
                                .border(1.dp, CardBorder, RoundedCornerShape(9.dp))
                                .padding(horizontal = 8.dp, vertical = 3.dp),
                        ) {
                            Text(m.app, color = Muted, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (m.active && m.title.isNotBlank()) {
                        Box(Modifier.align(Alignment.TopEnd)) {
                            Pill("Lirik", false, compact = true, unselectedBg = Surf2) { showLyrics = true }
                        }
                    }
                    Column(
                        Modifier
                            .fillMaxSize()
                            .verticalScroll(rememberScrollState())
                            .padding(top = 30.dp, bottom = 6.dp, start = 6.dp, end = 6.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Box(
                            Modifier
                                .size(70.dp)
                                .clip(CircleShape)
                                .background(Surf2)
                                .border(1.dp, if (m.playing) Ink.copy(alpha = 0.45f) else CardBorder, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.Default.MusicNote, null, tint = Ink, modifier = Modifier.size(34.dp))
                        }
                        Spacer(Modifier.height(12.dp))
                        Text(
                            if (m.active && m.title.isNotBlank()) m.title else "Tidak ada media",
                            style = MaterialTheme.typography.titleMedium, color = Ink, fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                        if (m.artist.isNotBlank()) {
                            Spacer(Modifier.height(2.dp))
                            Text(m.artist, color = Muted, fontSize = 13.5.sp, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            Column(
                Modifier.weight(1.08f).fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
            ) {
                controlsBlock(true)
            }
        }
    } else if (compact) {
        // Mode tampil layar (Portrait maupun Landscape 40%): kontrol ekstra ramping agar Lirik tampil lega & tombol lirik ikon-saja
        Column(
            Modifier.fillMaxSize().padding(horizontal = if (narrow) 10.dp else 16.dp, vertical = if (narrow) 4.dp else 8.dp),
            verticalArrangement = Arrangement.spacedBy(if (narrow) 6.dp else 10.dp),
        ) {
            if (showLyrics && m.active && m.title.isNotBlank()) {
                compactTrackHeader(true)
                Column(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .surfaceCard(if (narrow) 14.dp else 18.dp)
                        .padding(horizontal = if (narrow) 10.dp else 14.dp, vertical = if (narrow) 6.dp else 10.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    lyricsBody(Modifier.weight(1f))
                }
            } else {
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .surfaceCard(if (narrow) 16.dp else 20.dp)
                        .padding(if (narrow) 10.dp else 14.dp),
                ) {
                    if (m.active && m.title.isNotBlank()) {
                        Box(
                            Modifier
                                .align(Alignment.TopEnd)
                                .size(if (narrow) 28.dp else 32.dp)
                                .clip(RoundedCornerShape(9.dp))
                                .background(Surf2)
                                .border(1.dp, CardBorder, RoundedCornerShape(9.dp))
                                .clickable { showLyrics = true },
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.Default.Subtitles, "Lirik", tint = Ink, modifier = Modifier.size(if (narrow) 16.dp else 18.dp))
                        }
                    }
                    Column(
                        Modifier.fillMaxSize().padding(horizontal = if (narrow) 4.dp else 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Box(
                            Modifier
                                .size(if (narrow) 40.dp else 52.dp)
                                .clip(CircleShape)
                                .background(Surf2)
                                .border(1.dp, if (m.playing) Ink.copy(alpha = 0.45f) else CardBorder, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.Default.MusicNote, null, tint = Ink, modifier = Modifier.size(if (narrow) 20.dp else 26.dp))
                        }
                        Spacer(Modifier.height(if (narrow) 6.dp else 10.dp))
                        Text(
                            if (m.active && m.title.isNotBlank()) m.title else "Tidak ada media",
                            color = Ink, fontSize = if (narrow) 13.5.sp else 16.sp, fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                        val sub = buildString {
                            if (m.artist.isNotBlank()) append(m.artist)
                            if (m.app.isNotBlank()) {
                                if (isNotEmpty()) append(" · ")
                                append(m.app)
                            }
                        }
                        if (sub.isNotBlank()) {
                            Spacer(Modifier.height(2.dp))
                            Text(sub, color = Muted, fontSize = if (narrow) 11.sp else 12.5.sp, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            screenControlsBlock()
        }
    } else {
        // Portrait penuh: kartu media simetris (tag app kiri atas, tombol Lirik kanan atas), kontrol rapi di zona jempol bawah
        Column(
            Modifier.fillMaxSize().padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            if (showLyrics && m.active && m.title.isNotBlank()) {
                compactTrackHeader(false)
                Column(
                    Modifier.weight(1f).fillMaxWidth().surfaceCard(22.dp).padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    lyricsBody(Modifier.weight(1f))
                }
            } else {
                Box(
                    Modifier
                        .weight(1f)
                        .fillMaxWidth()
                        .surfaceCard(24.dp)
                        .padding(16.dp),
                ) {
                    if (m.active && m.app.isNotBlank()) {
                        Box(
                            Modifier
                                .align(Alignment.TopStart)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Surf2)
                                .border(1.dp, CardBorder, RoundedCornerShape(10.dp))
                                .padding(horizontal = 10.dp, vertical = 5.dp),
                        ) {
                            Text(m.app, color = Muted, fontSize = 11.5.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                    if (m.active && m.title.isNotBlank()) {
                        Box(Modifier.align(Alignment.TopEnd)) {
                            Pill("Lirik", false, compact = true, unselectedBg = Surf2) { showLyrics = true }
                        }
                    }
                    Column(
                        Modifier.fillMaxSize().padding(horizontal = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center,
                    ) {
                        Box(
                            Modifier
                                .size(98.dp)
                                .clip(CircleShape)
                                .background(Surf2)
                                .border(1.5.dp, if (m.playing) Ink.copy(alpha = 0.45f) else CardBorder, CircleShape),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(Icons.Default.MusicNote, null, tint = Ink, modifier = Modifier.size(44.dp))
                        }
                        Spacer(Modifier.height(18.dp))
                        Text(
                            if (m.active && m.title.isNotBlank()) m.title else "Tidak ada media",
                            style = MaterialTheme.typography.titleLarge, color = Ink, fontWeight = FontWeight.SemiBold,
                            textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
                        )
                        if (m.active && m.artist.isNotBlank()) {
                            Spacer(Modifier.height(5.dp))
                            Text(m.artist, color = Muted, fontSize = 14.5.sp, textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }
            }
            controlsBlock(false)
        }
    }

    if (showMixer) {
        AppMixerDialog(onDismiss = { showMixer = false })
    }
}
