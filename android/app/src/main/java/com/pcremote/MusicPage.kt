package com.pcremote

import android.content.Context
import android.graphics.BitmapFactory
import android.os.SystemClock
import android.util.Base64
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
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
import androidx.compose.foundation.lazy.LazyListItemInfo
import androidx.compose.foundation.lazy.LazyListLayoutInfo
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.Callback
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume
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

private data class DiskLyricEntry(val loaded: LyricsState.Loaded, val offsetSec: Float)

private object LyricsDiskCache {
    private const val MAX_FILES = 150

    private fun dir(ctx: Context): File = File(ctx.filesDir, "lyrics_cache").apply { mkdirs() }
    private fun fileFor(ctx: Context, key: String): File = File(dir(ctx), sha256Hex(key.toByteArray(Charsets.UTF_8)).take(24) + ".json")

    fun read(ctx: Context, key: String): DiskLyricEntry? = runCatching {
        val f = fileFor(ctx, key)
        if (!f.exists() || f.length() == 0L || f.length() > 512 * 1024) return null
        val o = JSONObject(f.readText(Charsets.UTF_8))
        val arr = o.optJSONArray("lines") ?: return null
        val lines = ArrayList<LyricLine>(arr.length())
        for (i in 0 until arr.length()) {
            val row = arr.optJSONArray(i) ?: continue
            if (row.length() < 2) continue
            lines.add(LyricLine(row.optDouble(0, 0.0), row.optString(1)))
        }
        if (lines.isEmpty()) return null
        f.setLastModified(System.currentTimeMillis())
        val synced = o.optBoolean("synced", false)
        val source = o.optString("source", "Cache")
        val offset = o.optDouble("offset", 0.0).toFloat().coerceIn(-10f, 10f)
        DiskLyricEntry(LyricsState.Loaded(lines, synced, source), offset)
    }.getOrNull()

    fun write(ctx: Context, key: String, loaded: LyricsState.Loaded, offsetSec: Float = 0f) {
        runCatching {
            val d = dir(ctx)
            val arr = JSONArray()
            for (l in loaded.lines) {
                arr.put(JSONArray().put(l.sec).put(l.text))
            }
            val json = JSONObject()
                .put("synced", loaded.synced)
                .put("source", loaded.source)
                .put("offset", offsetSec.coerceIn(-10f, 10f).toDouble())
                .put("lines", arr)
                .toString()
            fileFor(ctx, key).writeText(json, Charsets.UTF_8)
            val files = d.listFiles()
            if (files != null && files.size > MAX_FILES) {
                files.sortedBy { it.lastModified() }.take(files.size - MAX_FILES).forEach { it.delete() }
            }
        }
    }
}

private val lyricsHttp = OkHttpClient.Builder()
    .connectTimeout(4, TimeUnit.SECONDS)
    .readTimeout(5, TimeUnit.SECONDS)
    .build()

private const val LYRICS_APP_UA = "AllDeck/25.0 (https://github.com/pangeraniqbal/pcremote)"
private const val LYRICS_WEB_UA = "Mozilla/5.0 (Linux; Android 16) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

private val EXT_RX = Regex("(?i)\\.(mp3|flac|wav|m4a|ogg|aac|mp4|mkv|webm)$")
private val YT_SUFFIX_RX = Regex("(?i)\\s*[-–|]\\s*(youtube music|youtube|spotify)\\s*$")
private val PIPE_TAIL_RX = Regex("\\s*\\|.*$")
private val NOISE_TAG_RX = Regex("(?i)\\s*[(\\[][^)\\]]*(official|lyric|lirik|video|audio|visualizer|live|hd|4k|mv|remaster|karaoke|slowed|sped up|reverb|acoustic|terjemahan|sub|version|edit|explicit|clean|prod\\.)[^)\\]]*[)\\]]")
private val FEAT_RX = Regex("(?i)\\s*(?:[(\\[]\\s*(?:feat\\.?|ft\\.?|featuring|with|prod\\.?)\\s+[^)\\]]+[)\\]]|\\s+(?:feat\\.?|ft\\.?|featuring|with)\\s+.+)$")
private val PAREN_TAIL_RX = Regex("\\s*[(\\[][^)\\]]*[)\\]]\\s*$")
private val ARTIST_SUFFIX_RX = Regex("(?i)\\s*(-\\s*topic|vevo|official)\\s*$")
private val ARTIST_SPLIT_RX = Regex("(?i)\\s*(?:,|&|;|/|×|\\bx\\b|\\bfeat\\.?\\b|\\bft\\.?\\b|\\bfeaturing\\b|\\bwith\\b)\\s*")
private val NON_WORD_RX = Regex("[^\\p{L}\\p{N}]+")
private val LRC_LINE_RX = Regex("^((?:\\[\\d{1,3}:\\d{2}(?:[.:]\\d{1,3})?])+)(.*)$")
private val LRC_TAG_RX = Regex("\\[(\\d{1,3}):(\\d{2})(?:[.:](\\d{1,3}))?]")
private val LRC_OFFSET_RX = Regex("(?i)^\\[offset:([+-]?\\d+)]$")

private data class TrackQuery(
    val track: String,
    val simpleTrack: String,
    val artist: String,
    val primaryArtist: String,
)

private fun cleanTrack(rawTitle: String, rawArtist: String): TrackQuery {
    var title = rawTitle.trim()
        .replace(EXT_RX, "")
        .replace(YT_SUFFIX_RX, "")
        .replace(PIPE_TAIL_RX, "")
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

    val simpleTrack = title
        .replace(FEAT_RX, "")
        .replace(PAREN_TAIL_RX, "")
        .trim()
        .ifBlank { title }
    val primaryArtist = artist
        .split(ARTIST_SPLIT_RX)
        .firstOrNull { it.isNotBlank() }
        ?.trim()
        .orEmpty()
        .ifBlank { artist }

    return TrackQuery(title, simpleTrack, artist, primaryArtist)
}

private fun normStr(s: String): String =
    NON_WORD_RX.replace(s.lowercase(), " ").trim()

private fun normTokens(s: String): Set<String> =
    normStr(s).split(' ').filter { it.isNotEmpty() }.toSet()

private fun tokenOverlap(expected: String, candidate: String): Double {
    val expNorm = normStr(expected)
    val candNorm = normStr(candidate)
    if (expNorm.isEmpty() || candNorm.isEmpty()) return 0.0
    if (expNorm == candNorm) return 1.0
    val expTok = normTokens(expNorm)
    val candTok = normTokens(candNorm)
    if (expTok.isEmpty() || candTok.isEmpty()) return 0.0
    val hit = expTok.count { t -> t in candTok || (t.length >= 3 && candNorm.contains(t)) }
    val ratio = hit.toDouble() / expTok.size
    return if (candNorm.contains(expNorm) || expNorm.contains(candNorm)) maxOf(ratio, 0.85) else ratio
}

/** Menilai kecocokan kandidat lirik terhadap judul, artis, dan durasi agar tidak salah menampilkan lagu lain. */
private fun scoreCandidate(
    q: TrackQuery,
    candTitle: String,
    candArtist: String,
    candDurSec: Double,
    targetDurSec: Double,
): Double {
    val tScore = maxOf(tokenOverlap(q.track, candTitle), tokenOverlap(q.simpleTrack, candTitle))
    if (tScore < 0.45) return -1.0

    var score = tScore * 100.0
    if (q.artist.isNotBlank() && candArtist.isNotBlank()) {
        val aScore = maxOf(tokenOverlap(q.artist, candArtist), tokenOverlap(q.primaryArtist, candArtist))
        if (aScore == 0.0 && tScore < 0.95) return -1.0
        score += aScore * 60.0
    } else if (q.artist.isNotBlank() && candArtist.isBlank()) {
        val combinedArtist = maxOf(tokenOverlap(q.artist, candTitle), tokenOverlap(q.primaryArtist, candTitle))
        score += combinedArtist * 25.0
    }

    if (targetDurSec > 5.0 && !candDurSec.isNaN() && candDurSec > 5.0) {
        val diff = abs(candDurSec - targetDurSec)
        if (diff > 35.0 && tScore < 0.95) return -1.0
        score += when {
            diff <= 3.0 -> 35.0
            diff <= 8.0 -> 20.0
            diff <= 16.0 -> 8.0
            else -> -12.0
        }
    }
    return score
}

private fun encQuery(s: String): String = URLEncoder.encode(s, "UTF-8")
private fun encPath(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")

private suspend fun httpGet(url: String, userAgent: String? = null, referer: String? = null): String? =
    suspendCancellableCoroutine { cont ->
        val call = runCatching {
            val rb = Request.Builder().url(url).header("Accept", "application/json, text/plain, */*")
            if (userAgent != null) rb.header("User-Agent", userAgent)
            if (referer != null) rb.header("Referer", referer)
            lyricsHttp.newCall(rb.build())
        }.getOrNull()
        if (call == null) {
            if (cont.isActive) cont.resume(null)
            return@suspendCancellableCoroutine
        }
        cont.invokeOnCancellation { runCatching { call.cancel() } }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                if (cont.isActive) cont.resume(null)
            }

            override fun onResponse(call: Call, response: Response) {
                val body = runCatching { response.use { r -> if (r.isSuccessful) r.body?.string() else null } }.getOrNull()
                if (cont.isActive) cont.resume(body)
            }
        })
    }

private fun JSONObject.str(vararg keys: String): String {
    for (k in keys) {
        if (!isNull(k)) {
            val v = optString(k, "").trim()
            if (v.isNotEmpty()) return v
        }
    }
    return ""
}

private fun parseSynced(raw: String): List<LyricLine> {
    var offsetSec = 0.0
    val out = ArrayList<LyricLine>()
    for (rawLine in raw.lines()) {
        val trimmed = rawLine.trim()
        val om = LRC_OFFSET_RX.matchEntire(trimmed)
        if (om != null) {
            offsetSec = (om.groupValues[1].toDoubleOrNull() ?: 0.0) / 1000.0
            continue
        }
        val m = LRC_LINE_RX.matchEntire(trimmed) ?: continue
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
            out.add(LyricLine((min * 60.0 + sec + frac + offsetSec).coerceAtLeast(0.0), text))
        }
    }
    out.sortBy { it.sec }
    return out
}

private fun parsePlain(raw: String): List<LyricLine> {
    val lines = raw.lines()
        .map { it.trim() }
        .dropWhile { it.isEmpty() || it.startsWith("Paroles de la chanson", ignoreCase = true) }
        .filter { it.isNotEmpty() }
        .map { LyricLine(0.0, it) }
    return if (lines.size >= 2 || (lines.size == 1 && lines[0].text.length >= 24)) lines else emptyList()
}

private fun parseLrcOrPlain(raw: String, source: String): LyricsState.Loaded? {
    val trimmed = raw.trim()
    if (trimmed.isEmpty()) return null
    val synced = parseSynced(trimmed)
    if (synced.size >= 2) return LyricsState.Loaded(synced, true, source)
    val plain = parsePlain(trimmed)
    if (plain.isNotEmpty()) return LyricsState.Loaded(plain, false, source)
    return null
}

private fun parseLrclibObject(o: JSONObject, source: String): LyricsState.Loaded? {
    val synced = o.str("syncedLyrics")
    if (synced.isNotEmpty()) {
        val lines = parseSynced(synced)
        if (lines.isNotEmpty()) return LyricsState.Loaded(lines, true, source)
    }
    val plain = o.str("plainLyrics")
    if (plain.isNotEmpty()) {
        val lines = parsePlain(plain)
        if (lines.isNotEmpty()) return LyricsState.Loaded(lines, false, source)
    }
    return null
}

/** Sumber 1 & 5: API bergaya LRCLIB (lrclib.net & karalyr.com). */
private suspend fun fetchLrclibLike(baseUrl: String, source: String, q: TrackQuery, dur: Double): LyricsState.Loaded? {
    var bestPlain: LyricsState.Loaded? = null
    val durPart = if (dur > 1.0) "&duration=${dur.toInt()}" else ""

    if (q.artist.isNotBlank()) {
        val exactPairs = listOf(
            q.track to q.artist,
            q.simpleTrack to q.primaryArtist,
        ).distinct()
        for ((t, a) in exactPairs) {
            val exactUrl = "$baseUrl/api/get?track_name=${encQuery(t)}&artist_name=${encQuery(a)}$durPart"
            val res = httpGet(exactUrl, LYRICS_APP_UA)?.let { body ->
                runCatching { parseLrclibObject(JSONObject(body), source) }.getOrNull()
            }
            if (res != null) {
                if (res.synced) return res
                if (bestPlain == null) bestPlain = res
            }
        }
    }

    val searchUrls = buildList {
        if (q.artist.isNotBlank()) {
            add("$baseUrl/api/search?track_name=${encQuery(q.track)}&artist_name=${encQuery(q.artist)}")
            if (q.simpleTrack != q.track || q.primaryArtist != q.artist) {
                add("$baseUrl/api/search?track_name=${encQuery(q.simpleTrack)}&artist_name=${encQuery(q.primaryArtist)}")
            }
            add("$baseUrl/api/search?q=${encQuery("${q.primaryArtist} ${q.simpleTrack}")}")
        }
        add("$baseUrl/api/search?q=${encQuery(q.simpleTrack)}")
    }.distinct()

    for (url in searchUrls) {
        val body = httpGet(url, LYRICS_APP_UA) ?: continue
        val arr = runCatching { JSONArray(body) }.getOrNull() ?: continue
        val scored = (0 until arr.length()).mapNotNull { i ->
            val obj = runCatching { arr.getJSONObject(i) }.getOrNull() ?: return@mapNotNull null
            val sc = scoreCandidate(
                q,
                obj.str("trackName", "name"),
                obj.str("artistName"),
                obj.optDouble("duration", 0.0),
                dur,
            )
            if (sc >= 0.0) obj to sc else null
        }
        val bestSync = scored
            .filter { it.first.str("syncedLyrics").isNotEmpty() }
            .maxByOrNull { it.second }
            ?.first
        if (bestSync != null) {
            parseLrclibObject(bestSync, source)?.let { return it }
        }
        if (bestPlain == null) {
            val candPlain = scored
                .filter { it.first.str("plainLyrics").isNotEmpty() }
                .maxByOrNull { it.second }
                ?.first
            if (candPlain != null) {
                bestPlain = parseLrclibObject(candPlain, source)
            }
        }
    }
    return bestPlain
}

/** Sumber 2: SimpMusic Lyrics API (basis komunitas YouTube Music, kaya lagu Indonesia & global). */
private suspend fun fetchSimpMusic(q: TrackQuery, dur: Double): LyricsState.Loaded? {
    val urls = buildList {
        if (q.primaryArtist.isNotBlank()) {
            add("https://api-lyrics.simpmusic.org/v1/search?title=${encQuery(q.simpleTrack)}&artist=${encQuery(q.primaryArtist)}&limit=8")
            add("https://api-lyrics.simpmusic.org/v1/search?q=${encQuery("${q.simpleTrack} ${q.primaryArtist}")}&limit=8")
        } else {
            add("https://api-lyrics.simpmusic.org/v1/search?q=${encQuery(q.simpleTrack)}&limit=8")
        }
    }
    var bestPlain: LyricsState.Loaded? = null
    for (url in urls) {
        val body = httpGet(url, LYRICS_APP_UA) ?: continue
        val arr = runCatching {
            val trimmed = body.trim()
            if (trimmed.startsWith("[")) JSONArray(trimmed)
            else JSONObject(trimmed).optJSONArray("data")
        }.getOrNull() ?: continue

        val scored = (0 until arr.length()).mapNotNull { i ->
            val obj = runCatching { arr.getJSONObject(i) }.getOrNull() ?: return@mapNotNull null
            val candTitle = obj.str("songTitle", "title")
            val candArtist = obj.str("artistName", "artist")
            val candDur = obj.optDouble("durationSeconds", obj.optDouble("duration", 0.0))
            val sc = scoreCandidate(q, candTitle, candArtist, candDur, dur)
            if (sc >= 0.0) obj to sc else null
        }.sortedByDescending { it.second }

        for ((obj, _) in scored) {
            val synced = obj.str("syncedLyrics", "syncedLyric")
            if (synced.isNotEmpty()) {
                val lines = parseSynced(synced)
                if (lines.isNotEmpty()) return LyricsState.Loaded(lines, true, "SimpMusic")
            }
            if (bestPlain == null) {
                val plain = obj.str("plainLyric", "plainLyrics")
                if (plain.isNotEmpty()) {
                    val lines = parsePlain(plain)
                    if (lines.isNotEmpty()) bestPlain = LyricsState.Loaded(lines, false, "SimpMusic")
                }
            }
        }
    }
    return bestPlain
}

/** Sumber 3: Megalobiz Public API (katalog LRC tersinkronisasi komunitas). */
private suspend fun fetchMegalobiz(q: TrackQuery, dur: Double): LyricsState.Loaded? {
    val durPart = if (dur > 1.0) "&duration=${dur.toInt()}" else ""
    val url = if (q.primaryArtist.isNotBlank()) {
        "https://api.megalobiz.com/api/public/v1/search?title=${encQuery(q.simpleTrack)}&artist=${encQuery(q.primaryArtist)}$durPart&limit=6"
    } else {
        "https://api.megalobiz.com/api/public/v1/search?q=${encQuery(q.simpleTrack)}$durPart&limit=6"
    }
    val body = httpGet(url, LYRICS_APP_UA) ?: return null
    val results = runCatching { JSONObject(body).optJSONArray("results") }.getOrNull() ?: return null
    val best = (0 until results.length()).mapNotNull { i ->
        val obj = runCatching { results.getJSONObject(i) }.getOrNull() ?: return@mapNotNull null
        val id = obj.optLong("id", 0L)
        if (id <= 0L) return@mapNotNull null
        val sc = scoreCandidate(
            q,
            obj.str("title"),
            obj.str("artist"),
            obj.optDouble("duration", 0.0),
            dur,
        )
        val apiScore = obj.optDouble("score", 0.0).let { if (it.isNaN()) 0.0 else it }
        if (sc >= 0.0) id to (sc + apiScore * 15.0) else null
    }.maxByOrNull { it.second }?.first ?: return null

    val lrcRaw = httpGet("https://api.megalobiz.com/api/public/v1/lrc/$best?format=lrc", LYRICS_APP_UA) ?: return null
    return parseLrcOrPlain(lrcRaw, "Megalobiz")
}

/** Sumber 4: NetEase Cloud Music (katalog sangat besar untuk lagu internasional, Indonesia, J-Pop, K-Pop). */
private suspend fun fetchNetEase(q: TrackQuery, dur: Double): LyricsState.Loaded? {
    val kw = if (q.primaryArtist.isNotBlank()) "${q.simpleTrack} ${q.primaryArtist}" else q.simpleTrack
    val searchUrl = "https://music.163.com/api/search/get/web?csrf_token=&hlpretag=&hlposttag=&s=${encQuery(kw)}&type=1&offset=0&total=true&limit=6"
    val searchBody = httpGet(searchUrl, LYRICS_WEB_UA, referer = "https://music.163.com/") ?: return null
    val songs = runCatching { JSONObject(searchBody).optJSONObject("result")?.optJSONArray("songs") }.getOrNull() ?: return null

    val ranked = (0 until songs.length()).mapNotNull { i ->
        val s = runCatching { songs.getJSONObject(i) }.getOrNull() ?: return@mapNotNull null
        val id = s.optLong("id", 0L)
        if (id <= 0L) return@mapNotNull null
        val name = s.optString("name")
        val artistsArr = s.optJSONArray("artists")
        val artistStr = if (artistsArr != null) {
            (0 until artistsArr.length()).mapNotNull { j ->
                runCatching { artistsArr.getJSONObject(j).optString("name") }.getOrNull()?.takeIf { it.isNotBlank() }
            }.joinToString(" ")
        } else {
            ""
        }
        val candDur = s.optDouble("duration", 0.0) / 1000.0
        val sc = scoreCandidate(q, name, artistStr, candDur, dur)
        if (sc >= 0.0) id to sc else null
    }.sortedByDescending { it.second }.take(2)

    for ((id, _) in ranked) {
        val lyrUrl = "https://music.163.com/api/song/lyric?id=$id&lv=-1&tv=-1"
        val lyrBody = httpGet(lyrUrl, LYRICS_WEB_UA, referer = "https://music.163.com/") ?: continue
        val lrcText = runCatching { JSONObject(lyrBody).optJSONObject("lrc")?.str("lyric") }.getOrNull().orEmpty()
        parseLrcOrPlain(lrcText, "NetEase")?.let { return it }
    }
    return null
}

/** Sumber 6: KuGou Lyrics API (LRC Base64, sangat kuat untuk lagu Asia & global). */
private suspend fun fetchKuGou(q: TrackQuery, dur: Double): LyricsState.Loaded? {
    val kw = if (q.primaryArtist.isNotBlank()) "${q.primaryArtist} - ${q.simpleTrack}" else q.simpleTrack
    val durMs = if (dur > 1.0) "&duration=${(dur * 1000.0).toLong()}" else ""
    val searchUrl = "https://lyrics.kugou.com/search?ver=1&man=yes&client=pc&keyword=${encQuery(kw)}$durMs&hash="
    val searchBody = httpGet(searchUrl, LYRICS_WEB_UA) ?: return null
    val cands = runCatching { JSONObject(searchBody).optJSONArray("candidates") }.getOrNull() ?: return null

    val ranked = (0 until cands.length()).mapNotNull { i ->
        val c = runCatching { cands.getJSONObject(i) }.getOrNull() ?: return@mapNotNull null
        val id = c.str("id")
        val key = c.str("accesskey")
        if (id.isBlank() || key.isBlank()) return@mapNotNull null
        val candTitle = c.str("song", "soundname")
        val candArtist = c.str("singer")
        val candDur = c.optDouble("duration", 0.0) / 1000.0
        val sc = scoreCandidate(q, candTitle, candArtist, candDur, dur)
        if (sc >= 0.0) Triple(id, key, sc) else null
    }.sortedByDescending { it.third }.take(2)

    for ((id, key, _) in ranked) {
        val dlUrl = "https://lyrics.kugou.com/download?ver=1&client=pc&id=${encQuery(id)}&accesskey=${encQuery(key)}&fmt=lrc&charset=utf8"
        val dlBody = httpGet(dlUrl, LYRICS_WEB_UA) ?: continue
        val b64 = runCatching { JSONObject(dlBody).str("content") }.getOrNull().orEmpty()
        if (b64.isBlank()) continue
        val decoded = runCatching { String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8) }.getOrNull() ?: continue
        parseLrcOrPlain(decoded, "KuGou")?.let { return it }
    }
    return null
}

/** Sumber 7: Textyl API (JSON array tersinkronisasi per detik). */
private suspend fun fetchTextyl(q: TrackQuery): LyricsState.Loaded? {
    val kw = if (q.primaryArtist.isNotBlank()) "${q.primaryArtist} ${q.simpleTrack}" else q.simpleTrack
    val body = httpGet("https://api.textyl.co/api/lyrics?q=${encQuery(kw)}", LYRICS_APP_UA) ?: return null
    val arr = runCatching { JSONArray(body) }.getOrNull() ?: return null
    val lines = (0 until arr.length()).mapNotNull { i ->
        val obj = runCatching { arr.getJSONObject(i) }.getOrNull() ?: return@mapNotNull null
        val sec = obj.optDouble("seconds", -1.0)
        val txt = obj.str("lyrics")
        if (!sec.isNaN() && sec >= 0.0 && txt.isNotEmpty()) LyricLine(sec, txt) else null
    }.sortedBy { it.sec }
    return if (lines.size >= 2) LyricsState.Loaded(lines, true, "Textyl") else null
}

/** Sumber 8: Lyrist (agregator Musixmatch / Genius teks polos). */
private suspend fun fetchLyrist(q: TrackQuery): LyricsState.Loaded? {
    val urls = buildList {
        if (q.artist.isNotBlank()) {
            add("https://lyrist.vercel.app/api/${encPath(q.track)}/${encPath(q.artist)}")
            if (q.simpleTrack != q.track || q.primaryArtist != q.artist) {
                add("https://lyrist.vercel.app/api/${encPath(q.simpleTrack)}/${encPath(q.primaryArtist)}")
            }
        } else {
            add("https://lyrist.vercel.app/api/${encPath(q.simpleTrack)}")
        }
    }.distinct()
    for (url in urls) {
        val body = httpGet(url, LYRICS_APP_UA) ?: continue
        val res = runCatching {
            val raw = JSONObject(body).str("lyrics")
            val lines = parsePlain(raw)
            if (lines.isNotEmpty()) LyricsState.Loaded(lines, false, "Lyrist") else null
        }.getOrNull()
        if (res != null) return res
    }
    return null
}

/** Sumber 9: Lyrics.ovh (langsung + fallback pencarian suggest untuk normalisasi judul/artis). */
private suspend fun fetchLyricsOvh(q: TrackQuery): LyricsState.Loaded? {
    suspend fun getDirect(artist: String, track: String): LyricsState.Loaded? {
        if (artist.isBlank() || track.isBlank()) return null
        val url = "https://api.lyrics.ovh/v1/${encPath(artist)}/${encPath(track)}"
        return httpGet(url, LYRICS_APP_UA)?.let { body ->
            runCatching {
                val raw = JSONObject(body).str("lyrics")
                val lines = parsePlain(raw)
                if (lines.isNotEmpty()) LyricsState.Loaded(lines, false, "Lyrics.ovh") else null
            }.getOrNull()
        }
    }

    val pairs = listOf(q.artist to q.track, q.primaryArtist to q.simpleTrack).distinct()
    for ((a, t) in pairs) {
        getDirect(a, t)?.let { return it }
    }

    // Fallback suggest untuk menyamakan ejaan judul/artis dengan katalog Lyrics.ovh
    val suggestQuery = if (q.primaryArtist.isNotBlank()) "${q.primaryArtist} ${q.simpleTrack}" else q.simpleTrack
    val sBody = httpGet("https://api.lyrics.ovh/suggest/${encPath(suggestQuery)}", LYRICS_APP_UA) ?: return null
    val data = runCatching { JSONObject(sBody).optJSONArray("data") }.getOrNull() ?: return null
    val best = (0 until data.length()).mapNotNull { i ->
        val item = runCatching { data.getJSONObject(i) }.getOrNull() ?: return@mapNotNull null
        val title = item.optString("title")
        val artist = item.optJSONObject("artist")?.optString("name").orEmpty()
        val sc = scoreCandidate(q, title, artist, item.optDouble("duration", 0.0), 0.0)
        if (sc >= 0.0 && artist.isNotBlank() && title.isNotBlank()) Triple(artist, title, sc) else null
    }.maxByOrNull { it.third } ?: return null
    return getDirect(best.first, best.second)
}

/** Menjalankan banyak sumber cadangan secara paralel; begitu sumber tersinkronisasi valid ketemu langsung batalkan permintaan sisa agar super cepat. */
private suspend fun raceProviders(
    timeoutMs: Long,
    preferSynced: Boolean,
    providers: List<suspend () -> LyricsState.Loaded?>,
): LyricsState.Loaded? = coroutineScope {
    val ch = Channel<LyricsState.Loaded?>(providers.size)
    val jobs = providers.map { fn ->
        launch(Dispatchers.IO) {
            val res = try {
                fn()
            } catch (ce: CancellationException) {
                throw ce
            } catch (_: Throwable) {
                null
            }
            ch.trySend(res)
        }
    }
    var bestPlain: LyricsState.Loaded? = null
    val deadline = SystemClock.elapsedRealtime() + timeoutMs
    try {
        for (i in providers.indices) {
            val rem = deadline - SystemClock.elapsedRealtime()
            if (rem <= 0L) break
            val got = withTimeoutOrNull(rem) { ch.receive() } ?: break
            if (got != null) {
                if (got.synced || !preferSynced) {
                    return@coroutineScope got
                }
                if (bestPlain == null) bestPlain = got
            }
        }
        bestPlain
    } finally {
        jobs.forEach { it.cancel() }
        ch.close()
    }
}

private suspend fun fetchLyrics(ctx: Context, rawTitle: String, rawArtist: String, dur: Double): Pair<LyricsState, Float> {
    val key = "${rawTitle.trim().lowercase()}|${rawArtist.trim().lowercase()}"
    val diskEntry = withContext(Dispatchers.IO) { LyricsDiskCache.read(ctx, key) }
    synchronized(lyricsCache) { lyricsCache[key] }?.let { cached ->
        return cached to (diskEntry?.offsetSec ?: 0f)
    }
    if (diskEntry != null) {
        synchronized(lyricsCache) { lyricsCache[key] = diskEntry.loaded }
        return diskEntry.loaded to diskEntry.offsetSec
    }

    val q = cleanTrack(rawTitle, rawArtist)
    if (q.track.isBlank()) return LyricsState.Error("Lirik tidak ditemukan untuk lagu ini.") to 0f

    val loaded = withContext(Dispatchers.IO) {
        // Tahap 1: LRCLIB (utama, cepat & presisi). Jika dapat lirik tersinkronisasi langsung tampilkan!
        val primary = fetchLrclibLike("https://lrclib.net", "LRCLIB", q, dur)
        if (primary != null && primary.synced) return@withContext primary
        var bestPlain: LyricsState.Loaded? = primary

        // Tahap 2: 6 sumber lirik tersinkronisasi cadangan paralel (langsung kembali begitu ada yang cocok tanpa terhambat server lambat)
        val alt = raceProviders(
            timeoutMs = 5500L,
            preferSynced = true,
            providers = listOf(
                { fetchSimpMusic(q, dur) },
                { fetchMegalobiz(q, dur) },
                { fetchNetEase(q, dur) },
                { fetchKuGou(q, dur) },
                { fetchLrclibLike("https://karalyr.com", "Karalyr", q, dur) },
                { fetchTextyl(q) },
            ),
        )
        if (alt != null && alt.synced) return@withContext alt
        if (bestPlain == null) bestPlain = alt
        if (bestPlain != null) return@withContext bestPlain

        // Tahap 3: Cadangan lirik polos paralel (Lyrist & Lyrics.ovh) bila seluruh sumber tersinkronisasi belum punya
        raceProviders(
            timeoutMs = 5000L,
            preferSynced = false,
            providers = listOf(
                { fetchLyrist(q) },
                { fetchLyricsOvh(q) },
            ),
        )
    }

    return if (loaded != null) {
        synchronized(lyricsCache) { lyricsCache[key] = loaded }
        withContext(Dispatchers.IO) { LyricsDiskCache.write(ctx, key, loaded, 0f) }
        loaded to 0f
    } else {
        LyricsState.Error("Lirik tidak ditemukan di semua sumber.") to 0f
    }
}

@Composable
fun MusicPage() {
    val c = Core.conn
    val ctx = LocalContext.current
    val m by c.media.collectAsStateWithLifecycle()
    val a by c.audio.collectAsStateWithLifecycle()

    // Indikator sesaat saat tombol volume fisik HP mengubah volume Windows di halaman Musik
    val volTick = Core.volHudTick.intValue
    val initialVolTick = remember { volTick }
    var showVolHud by remember { mutableStateOf(false) }
    LaunchedEffect(volTick) {
        if (volTick != initialVolTick) {
            showVolHud = true
            delay(1400L)
            showVolHud = false
        }
    }

    // Decode Cover Album (Album Art) off-main-thread hanya saat artId berganti
    var artBitmap by remember { mutableStateOf<ImageBitmap?>(null) }
    LaunchedEffect(m.artId, m.artB64) {
        if (m.artId.isBlank() || m.artB64.isBlank()) {
            artBitmap = null
        } else {
            artBitmap = withContext(Dispatchers.Default) {
                runCatching {
                    val bytes = Base64.decode(m.artB64, Base64.DEFAULT)
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
                }.getOrNull()
            }
        }
    }

    // Posisi lagu dihitung lokal setiap 0,25 dtk saat lirik tampil (atau 0,5 dtk biasa) -> hemat jaringan & lirik presisi.
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    var drag by remember { mutableStateOf<Float?>(null) }
    var showLyrics by rememberSaveable { mutableStateOf(false) }
    var showSessions by remember { mutableStateOf(false) }
    var retryTick by remember { mutableIntStateOf(0) }
    var lyricsState by remember { mutableStateOf<LyricsState>(LyricsState.Idle) }
    var lyricOffsetSec by remember { mutableFloatStateOf(0f) }
    val lyricsListState = rememberLazyListState()
    val hf = LocalHapticFeedback.current
    val density = LocalDensity.current
    val wide = isWideLayout()
    val narrow = isNarrowPane()
    val compact = isCompactChrome()
    var lyricsViewportH by remember { mutableIntStateOf(0) }
    var lyricsItemSpacingPx by remember { mutableFloatStateOf(with(density) { 12.dp.toPx() }) }
    var prevScrollLoaded by remember { mutableStateOf<LyricsState.Loaded?>(null) }
    var prevScrollIdx by remember { mutableIntStateOf(-1) }
    var prevScrollViewportH by remember { mutableIntStateOf(0) }
    var prevScrollOpen by remember { mutableStateOf(false) }

    LaunchedEffect(m.playing, showLyrics) {
        if (m.playing) while (true) {
            delay(if (showLyrics) 250L else 500L)
            now = SystemClock.elapsedRealtime()
        }
    }
    val raw = if (m.playing) m.pos + (now - m.at).coerceAtLeast(0L) / 1000.0 else m.pos
    val pos = if (m.dur > 0) raw.coerceIn(0.0, m.dur) else raw.coerceAtLeast(0.0)
    val durMax = maxOf(m.dur.toFloat(), 1f)
    val seekShown = (drag ?: pos.toFloat()).coerceIn(0f, durMax)

    val trackCacheKey = remember(m.title, m.artist) { "${m.title.trim().lowercase()}|${m.artist.trim().lowercase()}" }

    LaunchedEffect(m.title, m.artist, m.active, showLyrics, retryTick) {
        if (!showLyrics || !m.active || m.title.isBlank()) {
            lyricsState = LyricsState.Idle
            return@LaunchedEffect
        }
        lyricsState = LyricsState.Loading
        val (st, savedOff) = fetchLyrics(ctx, m.title, m.artist, m.dur)
        lyricsState = st
        lyricOffsetSec = savedOff
    }

    val loadedLyrics = lyricsState as? LyricsState.Loaded
    fun adjustLyricOffset(delta: Float?, reset: Boolean = false) {
        val next = if (reset) 0f else (lyricOffsetSec + (delta ?: 0f)).coerceIn(-10f, 10f)
        val rounded = kotlin.math.round(next * 2f) / 2f
        lyricOffsetSec = rounded
        val loaded = loadedLyrics ?: return
        Core.scope.launch(Dispatchers.IO) {
            LyricsDiskCache.write(ctx, trackCacheKey, loaded, rounded)
        }
    }

    val syncedPos = pos + lyricOffsetSec
    val activeIdx = if (loadedLyrics != null && loadedLyrics.synced) {
        loadedLyrics.lines.indexOfLast { it.sec <= syncedPos + 0.25 }
    } else {
        -1
    }

    val hasTrack = m.active && m.title.isNotBlank()
    val lyricsOpen = showLyrics && hasTrack

    fun desiredLyricTop(viewportH: Int, itemH: Int): Float {
        val free = (viewportH - itemH).coerceAtLeast(0)
        if (free <= 0) return 0f
        val ratio = when {
            viewportH <= itemH * 2.6f -> 0.50f // Card pendek (1-2 baris): tepat di tengah agar baris aktif tidak terpotong
            viewportH <= itemH * 4.5f -> 0.40f // Card sedang (Portrait + Layar): sedikit di atas tengah
            else -> 0.35f                      // Card tinggi (Portrait/Landscape penuh): posisi baca ideal
        }
        return free * ratio
    }

    fun calcLyricScrollDelta(layoutInfo: LazyListLayoutInfo, item: LazyListItemInfo): Float {
        val vpStart = layoutInfo.viewportStartOffset
        val vpH = (layoutInfo.viewportEndOffset - vpStart).coerceAtLeast(0)
        if (vpH <= 0) return 0f
        val itemTop = (item.offset - vpStart).toFloat()
        return itemTop - desiredLyricTop(vpH, item.size)
    }

    LaunchedEffect(loadedLyrics, activeIdx, lyricsOpen, lyricsViewportH) {
        if (!lyricsOpen || loadedLyrics == null) {
            prevScrollOpen = false
            return@LaunchedEffect
        }
        if (lyricsViewportH <= 0) return@LaunchedEffect
        val isNewLyrics = prevScrollLoaded !== loadedLyrics
        val isReopenOrResize = !prevScrollOpen || prevScrollViewportH != lyricsViewportH
        val prevIdx = prevScrollIdx

        if (!loadedLyrics.synced || activeIdx < 0 || loadedLyrics.lines.isEmpty()) {
            if (isNewLyrics || !prevScrollOpen) {
                lyricsListState.scrollToItem(0, 0)
            }
            prevScrollLoaded = loadedLyrics
            prevScrollIdx = activeIdx
            prevScrollViewportH = lyricsViewportH
            prevScrollOpen = true
            return@LaunchedEffect
        }

        // Hormati guliran manual pengguna jika hanya pergantian baris rutin
        if (!isNewLyrics && !isReopenOrResize && lyricsListState.isScrollInProgress) {
            prevScrollIdx = activeIdx
            return@LaunchedEffect
        }

        val shouldSnap = isNewLyrics || isReopenOrResize || prevIdx < 0 || abs(activeIdx - prevIdx) > 3
        prevScrollLoaded = loadedLyrics
        prevScrollIdx = activeIdx
        prevScrollViewportH = lyricsViewportH
        prevScrollOpen = true

        // Tunggu layout selesai agar ukuran teks aktif (bold/besar) & viewport terbaru sudah terukur presisi
        var tries = 0
        do {
            withFrameNanos { }
            tries++
        } while (lyricsListState.layoutInfo.totalItemsCount == 0 && tries < 6)
        val info0 = lyricsListState.layoutInfo
        val vpH0 = (info0.viewportEndOffset - info0.viewportStartOffset).coerceAtLeast(0)
        if (vpH0 <= 0 || info0.totalItemsCount == 0) return@LaunchedEffect

        val clampedIdx = activeIdx.coerceIn(0, loadedLyrics.lines.lastIndex)
        val curItem = info0.visibleItemsInfo.firstOrNull { it.index == clampedIdx }
        if (shouldSnap) {
            if (curItem == null) {
                lyricsListState.scrollToItem(clampedIdx, 0)
                withFrameNanos { }
            }
            val info1 = lyricsListState.layoutInfo
            val item1 = info1.visibleItemsInfo.firstOrNull { it.index == clampedIdx } ?: return@LaunchedEffect
            val delta = calcLyricScrollDelta(info1, item1)
            if (abs(delta) > 1.5f) {
                lyricsListState.scrollBy(delta)
            }
        } else if (curItem != null) {
            val delta = calcLyricScrollDelta(info0, curItem)
            if (abs(delta) > 2f) {
                lyricsListState.animateScrollBy(delta, tween(300, easing = FastOutSlowInEasing))
            }
        } else {
            // Card pendek (1 baris): baris berikutnya tepat di luar viewport -> gulir halus tanpa loncat
            val lastVis = info0.visibleItemsInfo.lastOrNull()
            val firstVis = info0.visibleItemsInfo.firstOrNull()
            when {
                lastVis != null && clampedIdx == lastVis.index + 1 -> {
                    val estTop = (lastVis.offset - info0.viewportStartOffset) + lastVis.size + lyricsItemSpacingPx
                    val estDelta = estTop - desiredLyricTop(vpH0, lastVis.size)
                    if (abs(estDelta) > 2f) {
                        lyricsListState.animateScrollBy(estDelta, tween(300, easing = FastOutSlowInEasing))
                    }
                }
                firstVis != null && clampedIdx == firstVis.index - 1 -> {
                    val estTop = (firstVis.offset - info0.viewportStartOffset) - firstVis.size - lyricsItemSpacingPx
                    val estDelta = estTop - desiredLyricTop(vpH0, firstVis.size)
                    if (abs(estDelta) > 2f) {
                        lyricsListState.animateScrollBy(estDelta, tween(300, easing = FastOutSlowInEasing))
                    }
                }
                else -> {
                    lyricsListState.animateScrollToItem(clampedIdx, 0)
                }
            }
            withFrameNanos { }
            val info2 = lyricsListState.layoutInfo
            val item2 = info2.visibleItemsInfo.firstOrNull { it.index == clampedIdx }
            if (item2 != null) {
                val refine = calcLyricScrollDelta(info2, item2)
                if (abs(refine) > 3f) {
                    lyricsListState.animateScrollBy(refine, tween(160, easing = FastOutSlowInEasing))
                }
            }
        }
    }

    val subtitle = buildString {
        if (m.artist.isNotBlank()) append(m.artist)
        if (m.app.isNotBlank()) {
            if (isNotEmpty()) append(" · ")
            append(m.app)
        }
    }

    val artworkOrLyricsCard: @Composable (Modifier) -> Unit = { cardMod ->
        val radius = if (narrow) 18.dp else if (compact) 20.dp else 24.dp
        Box(
            cardMod
                .fillMaxWidth()
                .clip(RoundedCornerShape(radius))
                .background(Surf),
            contentAlignment = Alignment.Center,
        ) {
            Crossfade(
                targetState = lyricsOpen,
                animationSpec = tween(200, easing = FastOutSlowInEasing),
                label = "musicArtLyrics",
            ) { showL ->
                if (showL) {
                    BoxWithConstraints(Modifier.fillMaxSize()) {
                        val cardH = maxHeight
                        val ultraShort = cardH < 135.dp
                        val shortCard = cardH < 210.dp
                        val padH = if (narrow) 10.dp else 18.dp
                        val padV = when {
                            ultraShort -> 6.dp
                            shortCard -> 8.dp
                            else -> 14.dp
                        }
                        val colGap = when {
                            ultraShort -> 3.dp
                            shortCard -> 5.dp
                            else -> 10.dp
                        }
                        val itemGap = when {
                            ultraShort -> 6.dp
                            shortCard -> 8.dp
                            else -> 14.dp
                        }
                        val chipH = if (ultraShort) 20.dp else 24.dp
                        val topPad = when {
                            ultraShort -> 2.dp
                            shortCard -> 4.dp
                            else -> 10.dp
                        }
                        val syncedBottomPad = (cardH * 0.42f).coerceIn(18.dp, 150.dp)
                        LaunchedEffect(itemGap, density) {
                            lyricsItemSpacingPx = with(density) { itemGap.toPx() }
                        }
                        Column(
                            Modifier
                                .fillMaxSize()
                                .padding(horizontal = padH, vertical = padV),
                            verticalArrangement = Arrangement.spacedBy(colGap),
                        ) {
                            when (val st = lyricsState) {
                                LyricsState.Idle, LyricsState.Loading -> {
                                    Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                                        CircularProgressIndicator(color = Accent, modifier = Modifier.size(if (narrow || ultraShort) 22.dp else 28.dp))
                                    }
                                }
                                is LyricsState.Error -> {
                                    Column(
                                        Modifier.weight(1f).fillMaxWidth(),
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        verticalArrangement = Arrangement.Center,
                                    ) {
                                        Text(st.msg, color = Muted, fontSize = if (narrow || ultraShort) 12.sp else 14.sp, textAlign = TextAlign.Center)
                                        TextButton(onClick = { retryTick++ }) {
                                            Text("Coba lagi", color = AccentTint, fontSize = if (narrow || ultraShort) 12.sp else 14.sp)
                                        }
                                    }
                                }
                                is LyricsState.Loaded -> {
                                    Row(
                                        Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text(
                                            if (narrow || ultraShort) st.source else if (st.synced) "${st.source} · Sinkron" else st.source,
                                            color = Muted,
                                            fontSize = if (narrow || ultraShort) 10.sp else 11.5.sp,
                                            fontWeight = FontWeight.Medium,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f).padding(end = 6.dp),
                                        )
                                        if (st.synced) {
                                            val offLabel = when {
                                                lyricOffsetSec > 0.05f -> "+${"%.1f".format(lyricOffsetSec)}s"
                                                lyricOffsetSec < -0.05f -> "${"%.1f".format(lyricOffsetSec)}s"
                                                else -> "0.0s"
                                            }
                                            Row(
                                                verticalAlignment = Alignment.CenterVertically,
                                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                                            ) {
                                                Box(
                                                    Modifier
                                                        .height(chipH)
                                                        .clip(RoundedCornerShape(7.dp))
                                                        .background(Surf2)
                                                        .clickable {
                                                            hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                            adjustLyricOffset(-0.5f)
                                                        }
                                                        .padding(horizontal = if (ultraShort) 6.dp else 7.dp),
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    Text("−", color = Ink, fontSize = if (ultraShort) 12.sp else 13.sp, fontWeight = FontWeight.Bold)
                                                }
                                                Box(
                                                    Modifier
                                                        .height(chipH)
                                                        .clip(RoundedCornerShape(7.dp))
                                                        .background(if (abs(lyricOffsetSec) > 0.05f) AccentBg else Surf2)
                                                        .clickable {
                                                            hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                            adjustLyricOffset(null, reset = true)
                                                        }
                                                        .padding(horizontal = 6.dp),
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    Text(
                                                        offLabel,
                                                        color = if (abs(lyricOffsetSec) > 0.05f) AccentTint else Muted,
                                                        fontSize = if (ultraShort) 10.sp else 11.sp,
                                                        fontWeight = FontWeight.SemiBold,
                                                        maxLines = 1,
                                                    )
                                                }
                                                Box(
                                                    Modifier
                                                        .height(chipH)
                                                        .clip(RoundedCornerShape(7.dp))
                                                        .background(Surf2)
                                                        .clickable {
                                                            hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                                            adjustLyricOffset(+0.5f)
                                                        }
                                                        .padding(horizontal = if (ultraShort) 6.dp else 7.dp),
                                                    contentAlignment = Alignment.Center,
                                                ) {
                                                    Text("+", color = Ink, fontSize = if (ultraShort) 12.sp else 13.sp, fontWeight = FontWeight.Bold)
                                                }
                                            }
                                        }
                                    }
                                    LazyColumn(
                                        state = lyricsListState,
                                        modifier = Modifier
                                            .weight(1f)
                                            .fillMaxWidth()
                                            .onSizeChanged { sz -> lyricsViewportH = sz.height },
                                        contentPadding = PaddingValues(
                                            top = topPad,
                                            bottom = if (st.synced) syncedBottomPad else topPad,
                                        ),
                                        verticalArrangement = Arrangement.spacedBy(itemGap),
                                    ) {
                                        itemsIndexed(st.lines) { i, line ->
                                            val isCurrent = st.synced && i == activeIdx
                                            val lineColor by animateColorAsState(
                                                targetValue = if (isCurrent || !st.synced) Ink else Muted,
                                                animationSpec = tween(220),
                                                label = "lyricLineColor",
                                            )
                                            val lineScale by animateFloatAsState(
                                                targetValue = if (isCurrent) 1.02f else 1f,
                                                animationSpec = spring(dampingRatio = 0.82f, stiffness = 460f),
                                                label = "lyricLineScale",
                                            )
                                            val rowMod = if (st.synced && m.canSeek) {
                                                Modifier
                                                    .fillMaxWidth()
                                                    .scaleLayer(lineScale)
                                                    .clip(RoundedCornerShape(8.dp))
                                                    .clickable { c.seek((line.sec - lyricOffsetSec).coerceAtLeast(0.0)) }
                                                    .padding(vertical = 2.dp, horizontal = 6.dp)
                                            } else {
                                                Modifier.fillMaxWidth().scaleLayer(lineScale).padding(vertical = 2.dp, horizontal = 6.dp)
                                            }
                                            Text(
                                                text = line.text,
                                                color = lineColor,
                                                fontSize = when {
                                                    ultraShort -> if (isCurrent) 14.5.sp else 12.sp
                                                    narrow -> if (isCurrent) 15.5.sp else 12.5.sp
                                                    compact -> if (isCurrent) 17.sp else 13.5.sp
                                                    else -> if (isCurrent) 20.sp else 15.sp
                                                },
                                                lineHeight = when {
                                                    ultraShort -> if (isCurrent) 19.sp else 16.sp
                                                    narrow -> if (isCurrent) 20.sp else 17.sp
                                                    compact -> if (isCurrent) 23.sp else 19.sp
                                                    else -> if (isCurrent) 27.sp else 21.sp
                                                },
                                                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                                                textAlign = TextAlign.Center,
                                                modifier = rowMod,
                                            )
                                        }
                                    }
                                }
                            }
                        }
                    }
                } else {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        val bmp = artBitmap
                        Crossfade(targetState = bmp, animationSpec = tween(240), label = "albumArtFade") { img ->
                            if (img != null && hasTrack) {
                                Image(
                                    bitmap = img,
                                    contentDescription = m.title,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier.fillMaxSize(),
                                )
                            } else {
                                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                    Icon(
                                        Icons.Default.MusicNote,
                                        contentDescription = null,
                                        tint = if (hasTrack) Ink.copy(alpha = 0.65f) else Muted.copy(alpha = 0.55f),
                                        modifier = Modifier.size(if (narrow) 46.dp else if (compact) 60.dp else 92.dp),
                                    )
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    val trackAndControls: @Composable (Boolean) -> Unit = { isTight ->
        val skipSz = if (narrow) 46.dp else if (isTight) 54.dp else 64.dp
        val playSz = if (narrow) 62.dp else if (isTight) 72.dp else 86.dp
        val btnGap = if (narrow) 18.dp else if (isTight) 22.dp else 30.dp

        // Baris info lagu + tombol Lirik V2
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = if (hasTrack) m.title else "Tidak ada media",
                    color = Ink,
                    fontSize = if (narrow) 16.sp else if (isTight) 19.sp else 23.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val canSwitchPlayer = m.sessions.size > 1
                val shownSubtitle = when {
                    subtitle.isNotBlank() -> subtitle
                    canSwitchPlayer -> "Pilih pemutar"
                    else -> ""
                }
                if (shownSubtitle.isNotBlank()) {
                    Row(
                        modifier = if (canSwitchPlayer) {
                            Modifier
                                .clip(RoundedCornerShape(6.dp))
                                .clickable {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    showSessions = true
                                }
                        } else {
                            Modifier
                        },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Text(
                            text = shownSubtitle,
                            color = if (canSwitchPlayer) AccentTint else Muted,
                            fontSize = if (narrow) 12.sp else if (isTight) 13.5.sp else 15.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        if (canSwitchPlayer) {
                            Icon(Icons.Default.KeyboardArrowDown, "Ganti pemutar", tint = AccentTint, modifier = Modifier.size(16.dp))
                        }
                    }
                } else if (!hasTrack) {
                    Text(
                        text = "Putar musik di PC",
                        color = Muted,
                        fontSize = if (narrow) 12.sp else 14.sp,
                        maxLines = 1,
                    )
                }
            }
            if (hasTrack) {
                val (lyrInt, lyrScale) = rememberPressInteraction(0.93f)
                val lyrBg by animateColorAsState(if (showLyrics) Accent else Surf, tween(170), label = "lyrBtnBg")
                if (narrow) {
                    Box(
                        Modifier
                            .scaleLayer(lyrScale)
                            .size(36.dp)
                            .clip(RoundedCornerShape(12.dp))
                            .background(lyrBg)
                            .clickable(interactionSource = lyrInt, indication = LocalIndication.current) {
                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                showLyrics = !showLyrics
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Default.Subtitles, "Lirik", tint = Ink, modifier = Modifier.size(18.dp))
                    }
                } else {
                    Row(
                        Modifier
                            .scaleLayer(lyrScale)
                            .height(if (isTight) 38.dp else 44.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(lyrBg)
                            .clickable(interactionSource = lyrInt, indication = LocalIndication.current) {
                                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                showLyrics = !showLyrics
                            }
                            .padding(horizontal = if (isTight) 12.dp else 15.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(Icons.Default.Subtitles, null, tint = Ink, modifier = Modifier.size(if (isTight) 18.dp else 20.dp))
                        Text("Lirik", color = Ink, fontSize = if (isTight) 14.sp else 15.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    }
                }
            }
        }

        // Bar durasi & seek V2 (biru #0A6CDB tanpa thumb)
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
                slim = isTight,
                modifier = Modifier.fillMaxWidth(),
            )
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(fmtTime(drag?.toDouble() ?: pos), color = Muted, fontSize = if (narrow) 11.5.sp else 13.sp, fontWeight = FontWeight.Medium)
                Text(fmtTime(m.dur), color = Muted, fontSize = if (narrow) 11.5.sp else 13.sp, fontWeight = FontWeight.Medium)
            }
        }

        // Transport (Prev / Play-Pause #0A6CDB / Next)
        Row(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(btnGap, Alignment.CenterHorizontally),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircleBtn(Icons.Default.SkipPrevious, size = skipSz) { c.mediaCmd("prev") }
            CircleBtn(if (m.playing) Icons.Default.Pause else Icons.Default.PlayArrow, size = playSz, filled = true) { c.mediaCmd("playpause") }
            CircleBtn(Icons.Default.SkipNext, size = skipSz) { c.mediaCmd("next") }
        }
    }

    Box(Modifier.fillMaxSize()) {
        if (wide) {
            // Landscape tanpa layar V2: 2 kolom seimbang (kiri Artwork/Lirik penuh, kanan info lagu + seek + transport)
            Row(
                Modifier.fillMaxSize().padding(horizontal = 16.dp, vertical = 10.dp),
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                artworkOrLyricsCard(Modifier.weight(1f).fillMaxHeight())
                Column(
                    Modifier.weight(1f).fillMaxHeight(),
                    verticalArrangement = Arrangement.spacedBy(14.dp, Alignment.CenterVertically),
                ) {
                    trackAndControls(true)
                }
            }
        } else if (compact) {
            // Portrait + Layar maupun Landscape + Layar (panel kanan)
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(horizontal = if (narrow) 12.dp else 16.dp, vertical = if (narrow) 8.dp else 6.dp),
                verticalArrangement = Arrangement.spacedBy(if (narrow) 10.dp else 12.dp),
            ) {
                artworkOrLyricsCard(Modifier.weight(1f))
                trackAndControls(true)
                Spacer(Modifier.height(2.dp))
            }
        } else {
            // Portrait penuh V2
            Column(
                Modifier
                    .fillMaxSize()
                    .padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 14.dp),
                verticalArrangement = Arrangement.spacedBy(16.dp),
            ) {
                artworkOrLyricsCard(Modifier.weight(1f))
                trackAndControls(false)
            }
        }

        // HUD Volume PC sesaat (hanya muncul 1.4 dtk saat tombol volume fisik HP ditekan di halaman Musik)
        AnimatedVisibility(
            visible = showVolHud,
            enter = fadeIn(),
            exit = fadeOut(),
            modifier = Modifier.align(Alignment.TopCenter).padding(top = 12.dp),
        ) {
            val pct = a.vol.coerceIn(0, 100)
            Row(
                Modifier
                    .clip(CircleShape)
                    .background(SurfClick.copy(alpha = 0.95f))
                    .border(1.dp, Surf2, CircleShape)
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Icon(
                    if (a.muted || pct == 0) Icons.Default.VolumeOff else Icons.Default.VolumeUp,
                    contentDescription = null,
                    tint = if (a.muted) Danger else AccentTint,
                    modifier = Modifier.size(18.dp),
                )
                Box(
                    Modifier
                        .width(if (narrow) 76.dp else 110.dp)
                        .height(6.dp)
                        .clip(CircleShape)
                        .background(Line),
                ) {
                    Box(
                        Modifier
                            .fillMaxWidth(pct / 100f)
                            .fillMaxHeight()
                            .clip(CircleShape)
                            .background(if (a.muted) Danger else Accent),
                    )
                }
                Text(
                    if (a.muted) "Bisu" else "$pct%",
                    color = Ink,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                )
            }
        }
    }

    if (showSessions && m.sessions.isNotEmpty()) {
        V2BottomSheet(onDismiss = { showSessions = false }) {
            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text("Sumber pemutar media", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                GroupedCard(radius = 16.dp, bg = Surf) {
                    m.sessions.forEachIndexed { idx, s ->
                        if (idx > 0) InsetDivider(startInset = 16.dp)
                        val selected = s.id == m.sessionId
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    c.selectMediaSession(s.id)
                                    showSessions = false
                                    Core.toasts.tryEmit("Pemutar: ${s.app}")
                                }
                                .padding(horizontal = 16.dp, vertical = 12.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Box(Modifier.size(8.dp).clip(CircleShape).background(if (s.playing) Good else Line))
                            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(s.app.ifBlank { "Pemutar" }, color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (s.title.isNotBlank()) {
                                    Text(s.title, color = Muted, fontSize = 12.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            if (selected) Icon(Icons.Default.Check, null, tint = AccentTint, modifier = Modifier.size(20.dp))
                        }
                    }
                    InsetDivider(startInset = 16.dp)
                    Row(
                        Modifier
                            .fillMaxWidth()
                            .clickable {
                                c.selectMediaSession("")
                                showSessions = false
                                Core.toasts.tryEmit("Pemutar: Otomatis")
                            }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text("Otomatis (ikuti Windows)", color = AccentTint, fontSize = 14.5.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }
        }
    }
}
