package com.pcremote

import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowForward
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.Crop
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.PhotoCamera
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Redo
import androidx.compose.material.icons.filled.Slideshow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Tab
import androidx.compose.material.icons.filled.Undo
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private data class Act(val label: String, val icon: ImageVector, val key: String, val mods: List<String> = emptyList())

private val work = listOf(
    Act("Copy", Icons.Default.ContentCopy, "C", listOf("ctrl")),
    Act("Paste", Icons.Default.ContentPaste, "V", listOf("ctrl")),
    Act("Undo", Icons.Default.Undo, "Z", listOf("ctrl")),
    Act("Redo", Icons.Default.Redo, "Y", listOf("ctrl")),
    Act("Desktop", Icons.Default.DesktopWindows, "D", listOf("win")),
    Act("Switch tab", Icons.Default.Tab, "Tab", listOf("ctrl")),
    Act("All windows", Icons.Default.Dashboard, "Tab", listOf("win")),
    Act("Screenshot", Icons.Default.PhotoCamera, "PrintScreen", listOf("win")),
    Act("Close window", Icons.Default.Close, "F4", listOf("alt")),
)

private val movie = listOf(
    Act("Pause / Resume", Icons.Default.PlayCircle, "Space"),
    Act("Backward", Icons.Default.FastRewind, "Left"),
    Act("Forward", Icons.Default.FastForward, "Right"),
    Act("Mute", Icons.Default.VolumeOff, "VolumeMute"),
    Act("Full screen", Icons.Default.Fullscreen, "F"),
)

private val present = listOf(
    Act("Next", Icons.Default.ArrowForward, "Right"),
    Act("Back", Icons.Default.ArrowBack, "Left"),
    Act("Start", Icons.Default.Slideshow, "F5"),
    Act("Black screen", Icons.Default.DarkMode, "B"),
    Act("End", Icons.Default.Stop, "Esc"),
)

private val util = listOf(
    Act("Record", Icons.Default.FiberManualRecord, "R", listOf("win", "alt")),
    Act("Screenshot", Icons.Default.PhotoCamera, "PrintScreen", listOf("win")),
    Act("Snip", Icons.Default.Crop, "S", listOf("win", "shift")),
    Act("Switch tab", Icons.Default.SwapHoriz, "Tab", listOf("ctrl")),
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
            0 -> ActGrid(work)
            1 -> ActGrid(movie)
            2 -> ActGrid(present)
            3 -> UtilTab()
            else -> OtherTab()
        }
    }
}

@Composable
private fun ActGrid(acts: List<Act>) {
    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(top = 4.dp, bottom = 16.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        items(acts) { a ->
            Tile(a.label, a.icon, Modifier.height(96.dp)) { Core.conn.combo(a.key, *a.mods.toTypedArray()) }
        }
    }
}

@Composable
private fun UtilTab() {
    val audio by Core.conn.audio.collectAsStateWithLifecycle()
    val muted = audio.mic == "off"
    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(top = 4.dp, bottom = 16.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        item {
            Tile(
                label = "Mikrofon",
                icon = if (muted) Icons.Default.MicOff else Icons.Default.Mic,
                modifier = Modifier.height(96.dp),
                active = muted,
                sub = when (audio.mic) { "on" -> "Aktif (semua aplikasi)"; "off" -> "Dimatikan"; else -> "Tidak ada mic" },
            ) { Core.conn.send("mic.toggle") }
        }
        items(util) { a ->
            Tile(a.label, a.icon, Modifier.height(96.dp)) { Core.conn.combo(a.key, *a.mods.toTypedArray()) }
        }
    }
}
