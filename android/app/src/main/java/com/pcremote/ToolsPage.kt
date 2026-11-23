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
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Comment
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentCut
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Crop
import androidx.compose.material.icons.filled.DarkMode
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DesktopWindows
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.EmojiEmotions
import androidx.compose.material.icons.filled.FastForward
import androidx.compose.material.icons.filled.FastRewind
import androidx.compose.material.icons.filled.FiberManualRecord
import androidx.compose.material.icons.filled.FindReplace
import androidx.compose.material.icons.filled.FitScreen
import androidx.compose.material.icons.filled.FlipToFront
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FormatBold
import androidx.compose.material.icons.filled.FormatItalic
import androidx.compose.material.icons.filled.FormatUnderlined
import androidx.compose.material.icons.filled.Fullscreen
import androidx.compose.material.icons.filled.History
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.filled.KeyboardArrowLeft
import androidx.compose.material.icons.filled.KeyboardArrowRight
import androidx.compose.material.icons.filled.KeyboardArrowUp
import androidx.compose.material.icons.filled.KeyboardReturn
import androidx.compose.material.icons.filled.LightMode
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.Mic
import androidx.compose.material.icons.filled.MicOff
import androidx.compose.material.icons.filled.OpenInNew
import androidx.compose.material.icons.filled.PictureInPictureAlt
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.PlayCircle
import androidx.compose.material.icons.filled.Print
import androidx.compose.material.icons.filled.Redo
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Repeat
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.ScreenShare
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Shuffle
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Slideshow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Subtitles
import androidx.compose.material.icons.filled.SwapHoriz
import androidx.compose.material.icons.filled.Tab
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material.icons.filled.Undo
import androidx.compose.material.icons.filled.Videocam
import androidx.compose.material.icons.filled.VolumeDown
import androidx.compose.material.icons.filled.VolumeOff
import androidx.compose.material.icons.filled.VolumeUp
import androidx.compose.material.icons.filled.ZoomIn
import androidx.compose.material.icons.filled.ZoomOut
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

private data class Act(
    val label: String,
    val icon: ImageVector,
    val key: String,
    val mods: List<String> = emptyList(),
    val span: Int = 1,
    val tall: Boolean = false,
)

private data class DeckProfile(
    val id: String,
    val title: String,
    val desc: String,
    val acts: List<Act>,
)

private val workTop = listOf(
    Act("Copy", Icons.Default.ContentCopy, "C", listOf("ctrl")),
    Act("Paste", Icons.Default.ContentPaste, "V", listOf("ctrl")),
    Act("Switch window", Icons.Default.FlipToFront, "Tab", listOf("alt")),
    Act("Switch tab", Icons.Default.Tab, "Tab", listOf("ctrl")),
)

private val workBottom = listOf(
    Act("Undo", Icons.Default.Undo, "Z", listOf("ctrl")),
    Act("Redo", Icons.Default.Redo, "Y", listOf("ctrl")),
    Act("All windows", Icons.Default.Dashboard, "Tab", listOf("win")),
    Act("Desktop", Icons.Default.DesktopWindows, "D", listOf("win")),
    Act("Snip", Icons.Default.Crop, "S", listOf("win", "shift")),
    Act("Close window", Icons.Default.Close, "F4", listOf("alt")),
)

private val movieDeck = DeckProfile(
    id = "movie",
    title = "Movie",
    desc = "YouTube · Netflix · VLC · Media Player",
    acts = listOf(
        Act("Pause / Resume", Icons.Default.PlayCircle, "Space", span = 2),
        Act("Backward", Icons.Default.FastRewind, "Left"),
        Act("Forward", Icons.Default.FastForward, "Right"),
        Act("Volume Down", Icons.Default.VolumeDown, "Down"),
        Act("Volume Up", Icons.Default.VolumeUp, "Up"),
        Act("Full screen", Icons.Default.Fullscreen, "F"),
        Act("Minimize Video", Icons.Default.PictureInPictureAlt, "I"),
        Act("Subtitle / CC", Icons.Default.Subtitles, "C"),
        Act("Mute Video", Icons.Default.VolumeOff, "M"),
        Act("Next Video", Icons.Default.SkipNext, "N", listOf("shift"), span = 2),
    ),
)

private val presentDeck = DeckProfile(
    id = "present",
    title = "Present",
    desc = "PowerPoint · Google Slides · Impress · Canva",
    acts = listOf(
        Act("Back", Icons.Default.ArrowBack, "Left", tall = true),
        Act("Next", Icons.Default.ArrowForward, "Right", tall = true),
        Act("Start Slide", Icons.Default.Slideshow, "F5"),
        Act("From Current", Icons.Default.PlayArrow, "F5", listOf("shift")),
        Act("Laser / Pen", Icons.Default.Edit, "P", listOf("ctrl")),
        Act("End Slide", Icons.Default.Stop, "Esc"),
        Act("Black screen", Icons.Default.DarkMode, "B"),
        Act("White screen", Icons.Default.LightMode, "W"),
    ),
)

private val codeDeck = DeckProfile(
    id = "code",
    title = "Coding",
    desc = "VS Code · Cursor · Android Studio · IntelliJ · Visual Studio",
    acts = listOf(
        Act("Run / Debug", Icons.Default.PlayArrow, "F5"),
        Act("Save File", Icons.Default.Save, "S", listOf("ctrl")),
        Act("Format Code", Icons.Default.AutoFixHigh, "F", listOf("shift", "alt")),
        Act("Toggle Terminal", Icons.Default.Terminal, "`", listOf("ctrl")),
        Act("Comment Line", Icons.Default.Comment, "/", listOf("ctrl")),
        Act("Quick Open File", Icons.Default.Search, "P", listOf("ctrl")),
        Act("Command Palette", Icons.Default.Build, "P", listOf("ctrl", "shift")),
        Act("Find in Files", Icons.Default.FindReplace, "F", listOf("ctrl", "shift")),
        Act("Duplicate Line", Icons.Default.ContentCopy, "Down", listOf("shift", "alt")),
        Act("Toggle Sidebar", Icons.Default.Dashboard, "B", listOf("ctrl")),
    ),
)

private val browserDeck = DeckProfile(
    id = "browser",
    title = "Browser",
    desc = "Chrome · Edge · Firefox · Brave · Opera",
    acts = listOf(
        Act("Prev Tab", Icons.Default.ArrowBack, "Tab", listOf("ctrl", "shift")),
        Act("Next Tab", Icons.Default.ArrowForward, "Tab", listOf("ctrl")),
        Act("New Tab", Icons.Default.OpenInNew, "T", listOf("ctrl")),
        Act("Close Tab", Icons.Default.Close, "W", listOf("ctrl")),
        Act("Refresh", Icons.Default.Refresh, "R", listOf("ctrl")),
        Act("Address Bar", Icons.Default.Search, "L", listOf("ctrl")),
        Act("Reopen Tab", Icons.Default.Restore, "T", listOf("ctrl", "shift")),
        Act("Find in Page", Icons.Default.FindReplace, "F", listOf("ctrl")),
        Act("Downloads", Icons.Default.Download, "J", listOf("ctrl")),
        Act("History", Icons.Default.History, "H", listOf("ctrl")),
    ),
)

private val spotifyDeck = DeckProfile(
    id = "spotify",
    title = "Musik",
    desc = "Spotify · YouTube Music · Apple Music · AIMP",
    acts = listOf(
        Act("Play / Pause", Icons.Default.PlayCircle, "Space", span = 2),
        Act("Prev Track", Icons.Default.SkipPrevious, "Left", listOf("ctrl")),
        Act("Next Track", Icons.Default.SkipNext, "Right", listOf("ctrl")),
        Act("Vol Down", Icons.Default.VolumeDown, "Down", listOf("ctrl")),
        Act("Vol Up", Icons.Default.VolumeUp, "Up", listOf("ctrl")),
        Act("Shuffle", Icons.Default.Shuffle, "S", listOf("ctrl")),
        Act("Repeat", Icons.Default.Repeat, "R", listOf("ctrl")),
        Act("Cari Lagu", Icons.Default.Search, "L", listOf("ctrl"), span = 2),
    ),
)

private val editingDeck = DeckProfile(
    id = "editing",
    title = "Editing",
    desc = "Premiere Pro · CapCut · DaVinci Resolve · After Effects",
    acts = listOf(
        Act("Play / Stop", Icons.Default.PlayCircle, "Space", span = 2),
        Act("Frame Back", Icons.Default.ArrowBack, "Left"),
        Act("Frame Next", Icons.Default.ArrowForward, "Right"),
        Act("Split (CapCut/Resolve)", Icons.Default.ContentCut, "B", listOf("ctrl")),
        Act("Cut (Premiere)", Icons.Default.ContentCut, "K", listOf("ctrl")),
        Act("Undo", Icons.Default.Undo, "Z", listOf("ctrl")),
        Act("Redo", Icons.Default.Redo, "Z", listOf("ctrl", "shift")),
        Act("Zoom Out", Icons.Default.ZoomOut, "-"),
        Act("Zoom In", Icons.Default.ZoomIn, "="),
        Act("Delete Clip", Icons.Default.Delete, "Delete", span = 2),
    ),
)

private val designDeck = DeckProfile(
    id = "design",
    title = "Desain",
    desc = "Photoshop · Figma · Canva · Illustrator · CorelDRAW",
    acts = listOf(
        Act("Undo", Icons.Default.Undo, "Z", listOf("ctrl")),
        Act("Save", Icons.Default.Save, "S", listOf("ctrl")),
        Act("Zoom Out", Icons.Default.ZoomOut, "-", listOf("ctrl")),
        Act("Zoom In", Icons.Default.ZoomIn, "=", listOf("ctrl")),
        Act("Fit Screen", Icons.Default.FitScreen, "0", listOf("ctrl")),
        Act("Transform", Icons.Default.Crop, "T", listOf("ctrl")),
        Act("Duplicate", Icons.Default.ContentCopy, "J", listOf("ctrl")),
        Act("Deselect", Icons.Default.Close, "D", listOf("ctrl")),
        Act("Group", Icons.Default.Folder, "G", listOf("ctrl")),
        Act("Ungroup", Icons.Default.OpenInNew, "G", listOf("ctrl", "shift")),
    ),
)

private val obsDeck = DeckProfile(
    id = "obs",
    title = "OBS / Stream",
    desc = "OBS Studio · Streamlabs · Game Bar",
    acts = listOf(
        Act("Switch Scene", Icons.Default.KeyboardReturn, "Enter", span = 2),
        Act("Prev Scene / Item", Icons.Default.KeyboardArrowUp, "Up"),
        Act("Next Scene / Item", Icons.Default.KeyboardArrowDown, "Down"),
        Act("Record (Game Bar)", Icons.Default.FiberManualRecord, "R", listOf("win", "alt")),
        Act("Mute Mic (Win)", Icons.Default.MicOff, "M", listOf("win", "alt")),
        Act("Fullscreen Preview", Icons.Default.Fullscreen, "F11"),
        Act("Game Bar Overlay", Icons.Default.Dashboard, "G", listOf("win")),
        Act("Snip Screen", Icons.Default.Crop, "S", listOf("win", "shift"), span = 2),
    ),
)

private val commsDeck = DeckProfile(
    id = "comms",
    title = "Meeting",
    desc = "Discord · Zoom · Teams · Google Meet · WhatsApp",
    acts = listOf(
        Act("Mic (Zoom)", Icons.Default.Mic, "A", listOf("alt")),
        Act("Cam (Zoom)", Icons.Default.Videocam, "V", listOf("alt")),
        Act("Mic (Meet/Teams)", Icons.Default.MicOff, "D", listOf("ctrl")),
        Act("Cam (Meet/Teams)", Icons.Default.Videocam, "E", listOf("ctrl")),
        Act("Mic (Discord)", Icons.Default.MicOff, "M", listOf("ctrl", "shift")),
        Act("Deafen (Discord)", Icons.Default.VolumeOff, "D", listOf("ctrl", "shift")),
        Act("Share Screen (Zoom)", Icons.Default.ScreenShare, "S", listOf("alt")),
        Act("Cari Chat", Icons.Default.Search, "K", listOf("ctrl")),
    ),
)

private val officeDeck = DeckProfile(
    id = "office",
    title = "Office",
    desc = "Word · Excel · Google Docs · Notion · Acrobat",
    acts = listOf(
        Act("Save", Icons.Default.Save, "S", listOf("ctrl")),
        Act("Find", Icons.Default.Search, "F", listOf("ctrl")),
        Act("Bold", Icons.Default.FormatBold, "B", listOf("ctrl")),
        Act("Italic", Icons.Default.FormatItalic, "I", listOf("ctrl")),
        Act("Underline", Icons.Default.FormatUnderlined, "U", listOf("ctrl")),
        Act("Select All", Icons.Default.SelectAll, "A", listOf("ctrl")),
        Act("Replace", Icons.Default.FindReplace, "H", listOf("ctrl")),
        Act("Print", Icons.Default.Print, "P", listOf("ctrl")),
    ),
)

private val explorerDeck = DeckProfile(
    id = "explorer",
    title = "Explorer",
    desc = "Windows File Explorer",
    acts = listOf(
        Act("Back", Icons.Default.ArrowBack, "Left", listOf("alt")),
        Act("Forward", Icons.Default.ArrowForward, "Right", listOf("alt")),
        Act("Up Folder", Icons.Default.KeyboardArrowUp, "Up", listOf("alt")),
        Act("New Tab", Icons.Default.OpenInNew, "T", listOf("ctrl")),
        Act("New Folder", Icons.Default.CreateNewFolder, "N", listOf("ctrl", "shift")),
        Act("Rename", Icons.Default.Edit, "F2"),
        Act("Properties", Icons.Default.Info, "Enter", listOf("alt")),
        Act("Delete", Icons.Default.Delete, "Delete"),
    ),
)

private val defaultDeck = DeckProfile(
    id = "default",
    title = "Umum",
    desc = "Pintasan Cepat Windows & Desktop",
    acts = listOf(
        Act("File Explorer", Icons.Default.Folder, "E", listOf("win")),
        Act("Search PC", Icons.Default.Search, "S", listOf("win")),
        Act("Task Manager", Icons.Default.Dashboard, "Esc", listOf("ctrl", "shift")),
        Act("Settings", Icons.Default.Settings, "I", listOf("win")),
        Act("Clipboard", Icons.Default.ContentPaste, "V", listOf("win")),
        Act("Emoji", Icons.Default.EmojiEmotions, ".", listOf("win")),
        Act("Run Dialog", Icons.Default.Code, "R", listOf("win")),
        Act("Lock PC", Icons.Default.Lock, "L", listOf("win")),
    ),
)

private val ALL_DECKS = listOf(
    movieDeck, presentDeck, codeDeck, browserDeck, spotifyDeck,
    editingDeck, designDeck, obsDeck, commsDeck, officeDeck, explorerDeck, defaultDeck,
)

private val BROWSER_PROCS = setOf(
    "chrome", "msedge", "firefox", "brave", "opera", "vivaldi", "arc", "zen", "waterfox", "thorium",
)

private fun hasAny(text: String, vararg keys: String): Boolean =
    keys.any { text.contains(it, ignoreCase = true) }

/** Menentukan profil Apps Deck otomatis berdasarkan proses & judul jendela yang sedang aktif di PC. */
private fun detectDeck(act: ActiveAppInfo): DeckProfile {
    val p = act.proc.trim().lowercase()
    val t = act.title.trim().lowercase()
    if (p.isEmpty() && t.isEmpty()) return defaultDeck

    val isBrowser = p in BROWSER_PROCS

    // 1. Konteks spesifik di dalam Browser (YouTube, Slides, Figma, Meet, Docs, Web IDE, dll.)
    if (isBrowser) {
        if (hasAny(t, "youtube music", "music.youtube", "spotify", "soundcloud", "apple music", "deezer", "tidal")) return spotifyDeck
        if (hasAny(t, "youtube", "netflix", "twitch", "disney+", "prime video", "vidio", "bstation", "bilibili", "iqiyi", "viu", "crunchyroll", "plex")) return movieDeck
        if (hasAny(t, "google slides", "powerpoint", "prezi", "pitch.com") || (t.contains("canva") && t.contains("present"))) return presentDeck
        if (hasAny(t, "figma", "canva", "photopea", "pixlr", "excalidraw")) return designDeck
        if (hasAny(t, "google meet", "meet.google", "discord", "zoom", "microsoft teams", "whatsapp", "telegram", "slack")) return commsDeck
        if (hasAny(t, "google docs", "google sheets", "notion", "overleaf", "office 365")) return officeDeck
        if (hasAny(t, "github.dev", "vscode.dev", "codesandbox", "stackblitz", "replit", "colab")) return codeDeck
    }

    // 2. Aplikasi Desktop Native
    if (p in setOf("code", "cursor", "windsurf", "devenv", "studio64", "idea64", "pycharm64", "webstorm64", "goland64", "clion64", "rider64", "phpstorm64", "sublime_text", "notepad++", "zed", "fleet") ||
        hasAny(t, "visual studio code", "android studio", "intellij idea")) return codeDeck

    if (p in setOf("vlc", "mpc-hc", "mpc-hc64", "mpc-be", "mpc-be64", "potplayer", "potplayermini64", "potplayermini", "mpv", "kmplayer", "gom", "wmplayer", "zunevideo", "kodi", "plex") ||
        hasAny(t, "movies & tv", "film & tv", "media player", "vlc media player", "netflix")) return movieDeck

    if (p in setOf("powerpnt", "simpress", "wpp", "keynote") ||
        hasAny(t, "powerpoint", "libreoffice impress")) return presentDeck

    if (p in setOf("spotify", "itunes", "applemusic", "aimp", "foobar2000", "musicbee", "tidal", "deezer")) return spotifyDeck

    if (p in setOf("obs64", "obs32", "obs", "streamlabs", "streamlabs obs", "xsplit.core", "prismlivestudio")) return obsDeck

    if (p in setOf("adobe premiere pro", "premiere", "capcut", "resolve", "afterfx", "vegas190", "vegas200", "vegas210", "audacity", "filmora", "kdenlive", "shotcut", "blender") ||
        hasAny(p, "premiere", "capcut", "vegas", "filmora") ||
        hasAny(t, "premiere pro", "davinci resolve", "capcut", "after effects")) return editingDeck

    if (p in setOf("photoshop", "illustrator", "figma", "coreldrw", "gimp-2.10", "gimp", "lightroom", "mspaint", "paint", "affinityphoto", "affinitydesigner") ||
        hasAny(p, "photoshop", "illustrator", "gimp", "lightroom")) return designDeck

    if (p in setOf("discord", "zoom", "ms-teams", "teams", "whatsapp", "telegram", "slack", "skype") ||
        hasAny(t, "whatsapp", "telegram", "discord", "zoom meeting", "microsoft teams")) return commsDeck

    if (p in setOf("winword", "excel", "onenote", "notion", "obsidian", "acrobat", "acrord32", "notepad", "soffice.bin", "wps", "et") ||
        hasAny(t, "microsoft word", "microsoft excel", "obsidian", "notion")) return officeDeck

    if (isBrowser) return browserDeck

    if (p == "explorer" && t.isNotEmpty()) return explorerDeck

    return defaultDeck
}

private val util = listOf(
    Act("Snip", Icons.Default.Crop, "S", listOf("win", "shift")),
    Act("Record", Icons.Default.FiberManualRecord, "R", listOf("win", "alt")),
    Act("Switch window", Icons.Default.FlipToFront, "Tab", listOf("alt")),
    Act("Switch tab", Icons.Default.SwapHoriz, "Tab", listOf("ctrl")),
)

private val TABS = listOf("Work", "Apps Deck", "Util", "Other")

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
            1 -> AppsDeckTab()
            2 -> UtilTab()
            else -> OtherTab()
        }
    }
}

@Composable
private fun AppsDeckTab() {
    val activeApp by Core.conn.activeApp.collectAsStateWithLifecycle()
    var mode by rememberSaveable { mutableStateOf("auto") }

    val autoDeck = detectDeck(activeApp)
    val curDeck = if (mode == "auto") autoDeck else (ALL_DECKS.firstOrNull { it.id == mode } ?: autoDeck)
    val noAppOpen = activeApp.proc.isBlank() && activeApp.title.isBlank()

    Column(Modifier.fillMaxSize()) {
        // Banner konteks aktif
        Column(
            Modifier
                .fillMaxWidth()
                .padding(top = 4.dp, bottom = 8.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(Surf)
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Text(
                    when {
                        mode != "auto" -> "Mode Manual · ${curDeck.title}"
                        noAppOpen -> "Tidak ada aplikasi yang dibuka"
                        autoDeck.id == "default" -> "Otomatis · Umum (${activeApp.title.ifBlank { activeApp.proc }})"
                        else -> "Otomatis · ${curDeck.title}"
                    },
                    color = Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold,
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
                if (mode != "auto") {
                    Text(
                        "Reset Otomatis",
                        color = Good, fontSize = 12.sp, fontWeight = FontWeight.Medium,
                        modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { mode = "auto" }.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
            Text(
                when {
                    mode != "auto" -> curDeck.desc
                    noAppOpen -> curDeck.desc
                    else -> activeApp.title.ifBlank { curDeck.desc }
                },
                color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }

        // Pemilih profil (Otomatis + Manual override)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Pill("Otomatis", mode == "auto") { mode = "auto" }
            ALL_DECKS.forEach { d ->
                Pill(d.title, mode == d.id) { mode = d.id }
            }
        }

        // Tombol aksi sesuai aplikasi aktif
        LazyVerticalGrid(
            columns = GridCells.Fixed(2),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(top = 4.dp, bottom = 20.dp),
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            items(
                items = curDeck.acts,
                key = { "${curDeck.id}_${it.label}" },
                span = { GridItemSpan(it.span) },
            ) { a ->
                Tile(
                    label = a.label,
                    icon = a.icon,
                    modifier = Modifier.height(if (a.tall) 112.dp else 96.dp),
                ) { Core.conn.combo(a.key, *a.mods.toTypedArray()) }
            }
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
        items(workTop, key = { it.label }) { a ->
            Tile(a.label, a.icon, Modifier.height(96.dp)) { Core.conn.combo(a.key, *a.mods.toTypedArray()) }
        }
        item(key = "nav_pad", span = { GridItemSpan(2) }) {
            NavPad()
        }
        items(workBottom, key = { it.label }) { a ->
            Tile(a.label, a.icon, Modifier.height(96.dp)) { Core.conn.combo(a.key, *a.mods.toTypedArray()) }
        }
    }
}

@Composable
private fun NavPad() {
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Surf).padding(12.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Spacer(Modifier.weight(1f))
            NavKey(Icons.Default.KeyboardArrowUp, Modifier.weight(1.25f)) { Core.conn.combo("Up") }
            Spacer(Modifier.weight(1f))
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            NavKey(Icons.Default.KeyboardArrowLeft, Modifier.weight(1f)) { Core.conn.combo("Left") }
            NavKey(Icons.Default.KeyboardReturn, Modifier.weight(1.25f), primary = true) { Core.conn.combo("Enter") }
            NavKey(Icons.Default.KeyboardArrowRight, Modifier.weight(1f)) { Core.conn.combo("Right") }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Spacer(Modifier.weight(1f))
            NavKey(Icons.Default.KeyboardArrowDown, Modifier.weight(1.25f)) { Core.conn.combo("Down") }
            Spacer(Modifier.weight(1f))
        }
    }
}

@Composable
private fun NavKey(icon: ImageVector, modifier: Modifier, primary: Boolean = false, onClick: () -> Unit) {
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
        Icon(icon, null, tint = fg, modifier = Modifier.size(26.dp))
    }
}

@Composable
private fun UtilTab() {
    val audio by Core.conn.audio.collectAsStateWithLifecycle()
    val micOff = audio.mic == "off"
    LazyVerticalGrid(
        columns = GridCells.Fixed(2),
        horizontalArrangement = Arrangement.spacedBy(12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        contentPadding = PaddingValues(top = 4.dp, bottom = 20.dp),
        modifier = Modifier.fillMaxSize(),
    ) {
        item(key = "mic", span = { GridItemSpan(2) }) {
            Tile(
                label = "Mikrofon",
                icon = if (micOff) Icons.Default.MicOff else Icons.Default.Mic,
                modifier = Modifier.height(96.dp),
                active = micOff,
                sub = when (audio.mic) { "off" -> "Dimatikan"; "none" -> "Tidak ada mic"; else -> null },
            ) { Core.conn.send("mic.toggle") }
        }
        items(util, key = { it.label }) { a ->
            Tile(a.label, a.icon, Modifier.height(96.dp)) { Core.conn.combo(a.key, *a.mods.toTypedArray()) }
        }
    }
}
