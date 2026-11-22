package com.pcremote

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowForward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Crop
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.FlipToFront
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.KeyboardReturn
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Redo
import androidx.compose.material.icons.filled.Slideshow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Tab
import androidx.compose.material.icons.filled.Undo
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.VideocamOff
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private data class Act(val label: String, val icon: ImageVector, val key: String, val mods: List<String> = emptyList())

private val work = listOf(
    Act("Copy", Icons.Default.ContentCopy, "C", listOf("ctrl")),
    Act("Paste", Icons.Default.ContentPaste, "V", listOf("ctrl")),
    Act("Undo", Icons.Default.Undo, "Z", listOf("ctrl")),
    Act("Redo", Icons.Default.Redo, "Y", listOf("ctrl")),
    Act("Switch tab", Icons.Default.Tab, "Tab", listOf("ctrl")),
    Act("Switch window", Icons.Default.FlipToFront, "Tab", listOf("alt")),
    Act("All windows", Icons.Default.Dashboard, "Tab", listOf("win")),
    Act("Desktop", Icons.Default.DesktopWindows, "D", listOf("win")),
    Act("Snip", Icons.Default.Crop, "S", listOf("win", "shift")),
    Act("Close window", Icons.Default.Close, "F4", listOf("alt")),
)

private val movie = listOf(
    Act("Pause / Resume", Icons.Default.PlayCircle, "Space"),
    Act("Mute", Icons.Default.VolumeOff, "VolumeMute"),
    Act("Backward", Icons.Default.FastRewind, "Left"),
    Act("Forward", Icons.Default.FastForward, "Right"),
    Act("Full screen", Icons.Default.Fullscreen, "F"),
    Act("Minimize", Icons.Default.PictureInPictureAlt, "I"),
)

private val present = listOf(
    Act("Back", Icons.Default.ArrowBack, "Left"),
    Act("Next", Icons.Default.ArrowForward, "Right"),
    Act("Start", Icons.Default.Slideshow, "F5"),
    Act("End", Icons.Default.Stop, "Esc"),
    Act("Black screen", Icons.Default.DarkMode, "B"),
)

private val util = listOf(
    Act("Record", Icons.Default.FiberManualRecord, "R", listOf("win", "alt")),
    Act("Snip", Icons.Default.Crop, "S", listOf("win", "shift")),
    Act("Switch tab", Icons.Default.SwapHoriz, "Tab", listOf("ctrl")),
    Act("Switch window", Icons.Default.FlipToFront, "Tab", listOf("alt")),
)

private val TABS = listOf("Work", "Movie", "Present", "Util", "Other")

@Composable
fun ToolsPage() {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Header("Tools")
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            TABS.forEachIndexed { i, t -> Pill(t, tab == i) { tab = i } }
        }
        when (tab) {
            0 -> WorkTab()
            1 -> ActGrid(movie)
            2 -> ActGrid(present)
            3 -> UtilTab()
            else -> OtherTab()
        }
    }
}

@Composable
private fun WorkTab() {
    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(top = 4.dp, bottom = 20.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        items(work, key = { it.label }) { a ->
            Tile(a.label, a.icon, Modifier.height(96.dp)) { Core.conn.combo(a.key, *a.mods.toTypedArray()) }
        }
        item(key = "nav_pad", span = { GridItemSpan(2) }) {
            NavPad()
        }
    }
}

@Composable
private fun NavPad() {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Surf).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text("Navigasi", color = Muted, fontSize = 12.sp, fontWeight = FontWeight.Medium, modifier = Modifier.padding(start = 4.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Spacer(Modifier.weight(1f))
            NavKey("Atas", Icons.Default.KeyboardArrowUp, Modifier.weight(1f)) { Core.conn.combo("Up") }
            Spacer(Modifier.weight(1f))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NavKey("Kiri", Icons.Default.KeyboardArrowLeft, Modifier.weight(1f)) { Core.conn.combo("Left") }
            NavKey("Enter", Icons.Default.KeyboardReturn, Modifier.weight(1f), primary = true) { Core.conn.combo("Enter") }
            NavKey("Kanan", Icons.Default.KeyboardArrowRight, Modifier.weight(1f)) { Core.conn.combo("Right") }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Spacer(Modifier.weight(1f))
            NavKey("Bawah", Icons.Default.KeyboardArrowDown, Modifier.weight(1f)) { Core.conn.combo("Down") }
            Spacer(Modifier.weight(1f))
        }
    }
}

@Composable
private fun NavKey(label: String, icon: ImageVector, modifier: Modifier, primary: Boolean = false, onClick: () -> Unit) {
    val hf = LocalHapticFeedback.current
    val bg = if (primary) Ink else Surf2
    val fg = if (primary) Bg else Ink
    Column(
        modifier
            .height(56.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(bg)
            .clickable {
                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, label, tint = fg, modifier = Modifier.size(22.dp))
        Text(label, color = fg, fontSize = 11.sp, fontWeight = FontWeight.Medium, maxLines = 1)
    }
}

@Composable
private fun ActGrid(acts: List<Act>) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(top = 4.dp, bottom = 20.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        items(acts, key = { it.label }) { a ->
            Tile(a.label, a.icon, Modifier.height(96.dp)) { Core.conn.combo(a.key, *a.mods.toTypedArray()) }
        }
    }
}

@Composable
private fun UtilTab() {
    val audio by Core.conn.audio.collectAsStateWithLifecycle()
    val micOff = audio.mic == "off"
    val camOff = audio.cam == "off"
    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(top = 4.dp, bottom = 20.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        item(key = "mic") {
            Tile(
                label = "Mikrofon",
                icon = if (micOff) Icons.Default.MicOff else Icons.Default.Mic,
                modifier = Modifier.height(96.dp),
                active = micOff,
                sub = when (audio.mic) { "on" -> "Aktif (semua aplikasi)"; "off" -> "Dimatikan"; else -> "Tidak ada mic" },
            ) { Core.conn.send("mic.toggle") }
        }
        item(key = "cam") {
            Tile(
                label = "Kamera",
                icon = if (camOff) Icons.Default.VideocamOff else Icons.Default.Videocam,
                modifier = Modifier.height(96.dp),
                active = camOff,
                sub = if (camOff) "Dimatikan" else "Aktif (semua aplikasi)",
            ) { Core.conn.send("cam.toggle") }
        }
        items(util, key = { it.label }) { a ->
            Tile(a.label, a.icon, Modifier.height(96.dp)) { Core.conn.combo(a.key, *a.mods.toTypedArray()) }
        }
    }
}
