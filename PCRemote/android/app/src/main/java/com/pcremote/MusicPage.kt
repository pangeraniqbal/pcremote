package com.pcremote

import android.os.SystemClock
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.delay

@Composable
fun MusicPage() {
    val c = Core.conn
    val m by c.media.collectAsStateWithLifecycle()
    val a by c.audio.collectAsStateWithLifecycle()

    // Posisi lagu dihitung lokal setiap 0,5 dtk (server hanya mengirim saat ada perubahan) -> hemat jaringan.
    var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
    LaunchedEffect(m.playing) {
        if (m.playing) while (true) {
            delay(500)
            now = SystemClock.elapsedRealtime()
        }
    }
    val raw = if (m.playing) m.pos + (now - m.at).coerceAtLeast(0L) / 1000.0 else m.pos
    val pos = if (m.dur > 0) raw.coerceIn(0.0, m.dur) else raw.coerceAtLeast(0.0)

    var drag by remember { mutableStateOf<Float?>(null) }
    var vdrag by remember { mutableStateOf<Float?>(null) }
    var lastVol by remember { mutableLongStateOf(0L) }

    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(22.dp),
    ) {
        // Info lagu
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(28.dp)).background(Surf).padding(24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.size(96.dp).clip(CircleShape).background(Surf2), contentAlignment = Alignment.Center) {
                Icon(Icons.Default.MusicNote, null, tint = Ink, modifier = Modifier.size(44.dp))
            }
            Spacer(Modifier.height(16.dp))
            Text(
                if (m.active && m.title.isNotBlank()) m.title else "Tidak ada media yang diputar",
                style = MaterialTheme.typography.titleLarge, color = Ink, fontWeight = FontWeight.SemiBold,
                textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            if (m.artist.isNotBlank()) Text(m.artist, color = Muted, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (m.app.isNotBlank()) Text(m.app, color = Muted, fontSize = 12.sp)
        }

        // Durasi / seek
        Column {
            Slider(
                value = drag ?: pos.toFloat(),
                onValueChange = { drag = it },
                onValueChangeFinished = {
                    drag?.let { c.seek(it.toDouble()) }
                    drag = null
                },
                valueRange = 0f..maxOf(m.dur.toFloat(), 1f),
                enabled = m.active && m.canSeek,
                colors = sliderColors(),
            )
            Row(Modifier.fillMaxWidth().padding(horizontal = 4.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(fmtTime(drag?.toDouble() ?: pos), color = Muted, fontSize = 13.sp)
                Text(fmtTime(m.dur), color = Muted, fontSize = 13.sp)
            }
        }

        // Transport
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            CircleBtn(Icons.Default.SkipPrevious) { c.mediaCmd("prev") }
            CircleBtn(if (m.playing) Icons.Default.Pause else Icons.Default.PlayArrow, size = 88.dp, filled = true) { c.mediaCmd("playpause") }
            CircleBtn(Icons.Default.SkipNext) { c.mediaCmd("next") }
        }

        // Volume
        Row(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(Surf).padding(horizontal = 8.dp, vertical = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            IconButton(onClick = { c.toggleMute() }) {
                Icon(if (a.muted || a.vol == 0) Icons.Default.VolumeOff else Icons.Default.VolumeUp, null, tint = if (a.muted) Danger else Ink)
            }
            Slider(
                value = vdrag ?: a.vol.toFloat(),
                onValueChange = {
                    vdrag = it
                    val t = SystemClock.elapsedRealtime()
                    if (t - lastVol > 60) { lastVol = t; c.setVol(it.toInt()) }
                },
                onValueChangeFinished = {
                    vdrag?.let { c.setVol(it.toInt()) }
                    vdrag = null
                },
                valueRange = 0f..100f,
                colors = sliderColors(),
                modifier = Modifier.weight(1f),
            )
            Text("${(vdrag ?: a.vol.toFloat()).toInt()}%", color = Muted, fontSize = 13.sp, textAlign = TextAlign.End, modifier = Modifier.width(44.dp))
        }
        Text("Tombol volume HP juga mengatur volume PC di halaman ini.", color = Muted, fontSize = 12.sp, modifier = Modifier.padding(horizontal = 4.dp))
    }
}
