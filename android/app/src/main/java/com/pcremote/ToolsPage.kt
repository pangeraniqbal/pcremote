package com.pcremote

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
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
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Keyboard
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
import androidx.compose.material.icons.filled.Restore
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.ScreenShare
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.SkipNext
import androidx.compose.material.icons.filled.SkipPrevious
import androidx.compose.material.icons.filled.Slideshow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.Subtitles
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
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

private data class Act(
    val label: String,
    val icon: ImageVector,
    val key: String,
    val mods: List<String> = emptyList(),
    val span: Int = 1,
    val tall: Boolean = false,
    val cmd: String? = null,
)

private data class DeckProfile(
    val id: String,
    val title: String,
    val desc: String,
    val acts: List<Act>,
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
        Act("Laser", Icons.Default.Edit, "L", listOf("ctrl")),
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
        Act("Play / Pause", Icons.Default.PlayCircle, "MediaPlayPause", span = 2),
        Act("Prev Track", Icons.Default.SkipPrevious, "MediaPrev"),
        Act("Next Track", Icons.Default.SkipNext, "MediaNext"),
        Act("Vol Down", Icons.Default.VolumeDown, "VolumeDown"),
        Act("Vol Up", Icons.Default.VolumeUp, "VolumeUp"),
        Act("Mute Audio", Icons.Default.VolumeOff, "VolumeMute"),
        Act("Cari Lagu", Icons.Default.Search, "K", listOf("ctrl")),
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
    desc = "Figma · Canva · Photoshop · Illustrator · CorelDRAW",
    acts = listOf(
        Act("Undo", Icons.Default.Undo, "Z", listOf("ctrl")),
        Act("Redo", Icons.Default.Redo, "Z", listOf("ctrl", "shift")),
        Act("Duplicate", Icons.Default.ContentCopy, "D", listOf("ctrl")),
        Act("Deselect", Icons.Default.Close, "Esc"),
        Act("Zoom Out", Icons.Default.ZoomOut, "-", listOf("ctrl")),
        Act("Zoom In", Icons.Default.ZoomIn, "=", listOf("ctrl")),
        Act("Group", Icons.Default.Folder, "G", listOf("ctrl")),
        Act("Ungroup", Icons.Default.OpenInNew, "G", listOf("ctrl", "shift")),
        Act("Reset Zoom", Icons.Default.FitScreen, "0", listOf("ctrl")),
        Act("Save", Icons.Default.Save, "S", listOf("ctrl")),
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
        Act("Mute Mic (PC)", Icons.Default.MicOff, "", cmd = "mic.toggle"),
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
        Act("Mute Mic (PC)", Icons.Default.MicOff, "", span = 2, cmd = "mic.toggle"),
        Act("Mic (Zoom)", Icons.Default.Mic, "A", listOf("alt")),
        Act("Cam (Zoom)", Icons.Default.Videocam, "V", listOf("alt")),
        Act("Mic (Meet)", Icons.Default.MicOff, "D", listOf("ctrl")),
        Act("Cam (Meet)", Icons.Default.Videocam, "E", listOf("ctrl")),
        Act("Mic (Discord/Teams)", Icons.Default.MicOff, "M", listOf("ctrl", "shift")),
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
    if (p in setOf("code", "cursor", "windsurf", "antigravity", "trae", "devenv", "studio64", "idea64", "pycharm64", "webstorm64", "goland64", "clion64", "rider64", "phpstorm64", "sublime_text", "notepad++", "zed", "fleet", "windowsterminal", "wt", "powershell", "pwsh", "cmd", "alacritty", "wezterm") ||
        hasAny(p, "antigravity", "cursor", "windsurf", "vscode", "pycharm", "intellij", "webstorm", "goland") ||
        hasAny(t, "visual studio code", "android studio", "intellij idea", "antigravity", "cursor", "windsurf")) return codeDeck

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

private val TABS = listOf("Deck", "Pintasan", "Macro")

@Composable
fun ToolsPage() {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val safeTab = tab.coerceIn(0, TABS.lastIndex)
    val compact = isCompactChrome()
    val narrow = isNarrowPane()
    Column(Modifier.fillMaxSize().padding(horizontal = if (narrow) 10.dp else 16.dp)) {
        if (!compact) {
            Header("Tools")
        }
        // Segmented Tab Bar (3 kategori utama: Deck, Pintasan, Macro)
        Row(
            Modifier
                .fillMaxWidth()
                .padding(top = if (compact) 4.dp else 0.dp, bottom = if (compact) 6.dp else 10.dp)
                .clip(RoundedCornerShape(18.dp))
                .background(Surf)
                .padding(if (narrow) 3.dp else 4.dp),
            horizontalArrangement = Arrangement.spacedBy(if (narrow) 2.dp else 4.dp),
        ) {
            TABS.forEachIndexed { i, title ->
                val sel = safeTab == i
                Box(
                    Modifier
                        .weight(1f)
                        .height(if (compact) 32.dp else 38.dp)
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (sel) Ink else Surf)
                        .clickable { tab = i },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        title,
                        color = if (sel) Bg else Muted,
                        fontSize = if (narrow) 12.sp else 13.sp,
                        fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                        softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        when (safeTab) {
            0 -> AppsDeckTab()
            1 -> ShortcutsTab()
            else -> MacroSection()
        }
    }
}

@Composable
private fun AppsDeckTab() {
    val activeApp by Core.conn.activeApp.collectAsStateWithLifecycle()
    val audio by Core.conn.audio.collectAsStateWithLifecycle()
    val hf = LocalHapticFeedback.current
    val wide = isWideLayout()
    val narrow = isNarrowPane()
    val compact = isCompactChrome()
    var mode by rememberSaveable { mutableStateOf("auto") }

    val autoDeck = detectDeck(activeApp)
    val curDeck = if (mode == "auto") autoDeck else (ALL_DECKS.firstOrNull { it.id == mode } ?: autoDeck)
    val appTitle = activeApp.title.ifBlank { activeApp.proc }
    val micOff = audio.mic == "off"

    Column(Modifier.fillMaxSize()) {
        // Banner konteks aktif + tombol Switch Window (ikon saja, tinggi vertikal sama persis dengan kotak info)
        Row(
            Modifier
                .fillMaxWidth()
                .padding(bottom = if (compact) 6.dp else 8.dp)
                .height(IntrinsicSize.Min),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (narrow) 6.dp else 8.dp),
        ) {
            Row(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(18.dp))
                    .background(Surf)
                    .padding(horizontal = if (narrow) 10.dp else 14.dp, vertical = if (compact) 8.dp else 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (narrow) 8.dp else 10.dp),
            ) {
                Box(
                    Modifier
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(if (mode == "auto") Good else Ink),
                )
                Column(Modifier.weight(1f)) {
                    Text(
                        curDeck.title,
                        color = Ink, fontSize = if (narrow) 13.sp else 14.sp, fontWeight = FontWeight.SemiBold,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        if (mode == "auto" && appTitle.isNotBlank()) appTitle else curDeck.desc,
                        color = Muted, fontSize = if (narrow) 11.sp else 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                if (mode != "auto") {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(10.dp))
                            .background(Surf2)
                            .clickable { mode = "auto" }
                            .padding(horizontal = if (narrow) 8.dp else 10.dp, vertical = 5.dp),
                    ) {
                        Text("Otomatis", color = Good, fontSize = if (narrow) 11.sp else 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                } else {
                    Text("AUTO", color = Good, fontSize = 11.sp, fontWeight = FontWeight.Bold)
                }
            }
            Box(
                Modifier
                    .fillMaxHeight()
                    .width(if (narrow) 46.dp else 54.dp)
                    .clip(RoundedCornerShape(18.dp))
                    .background(Surf)
                    .clickable {
                        hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        Core.conn.combo("Tab", "alt")
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Default.FlipToFront, null, tint = Ink, modifier = Modifier.size(if (narrow) 20.dp else 22.dp))
            }
        }

        // Pemilih profil (Otomatis + Manual override)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(bottom = if (compact) 6.dp else 8.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Pill("Otomatis", mode == "auto", compact = narrow) { mode = "auto" }
            ALL_DECKS.forEach { d ->
                Pill(d.title, mode == d.id, compact = narrow) { mode = d.id }
            }
        }

        // Tombol aksi sesuai aplikasi aktif (2 kolom di portrait/split, 4 kolom di landscape penuh seperti Stream Deck)
        LazyVerticalGrid(
            columns = GridCells.Fixed(if (wide) 4 else 2),
            horizontalArrangement = Arrangement.spacedBy(if (narrow) 6.dp else if (compact) 8.dp else 10.dp),
            verticalArrangement = Arrangement.spacedBy(if (narrow) 6.dp else if (compact) 8.dp else 10.dp),
            contentPadding = PaddingValues(top = 2.dp, bottom = if (compact) 12.dp else 20.dp),
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            items(
                items = curDeck.acts,
                key = { "${curDeck.id}_${it.label}" },
                span = { GridItemSpan(it.span) },
            ) { a ->
                val isMic = a.cmd == "mic.toggle"
                Tile(
                    label = if (isMic && micOff) "Mic Mati (PC)" else a.label,
                    icon = if (isMic && !micOff) Icons.Default.Mic else a.icon,
                    modifier = Modifier.height(if (narrow) 70.dp else if (compact) 74.dp else if (a.tall) 110.dp else 90.dp),
                    active = isMic && micOff,
                ) {
                    if (a.cmd != null) Core.conn.send(a.cmd)
                    else Core.conn.combo(a.key, *a.mods.toTypedArray())
                }
            }
        }
    }
}

@Composable
private fun SectionTitle(title: String, actionLabel: String? = null, onAction: (() -> Unit)? = null) {
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Text(title, color = Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        if (actionLabel != null && onAction != null) {
            Row(
                Modifier
                    .clip(RoundedCornerShape(10.dp))
                    .background(Surf)
                    .clickable(onClick = onAction)
                    .padding(horizontal = 10.dp, vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(Icons.Default.Add, null, tint = Ink, modifier = Modifier.size(14.dp))
                Text(actionLabel, color = Ink, fontSize = 12.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun CompactActionBtn(
    label: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    danger: Boolean = false,
    compact: Boolean = false,
    sub: String? = null,
    onLong: (() -> Unit)? = null,
    onClick: () -> Unit,
) {
    val hf = LocalHapticFeedback.current
    val bg = if (active) Ink else Surf
    val fg = if (active) Bg else if (danger) Danger else Ink
    Column(
        modifier
            .height(if (compact) 66.dp else 74.dp)
            .clip(RoundedCornerShape(if (compact) 16.dp else 18.dp))
            .background(bg)
            .combinedClickable(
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
            .padding(horizontal = if (compact) 4.dp else 8.dp, vertical = if (compact) 6.dp else 8.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, tint = fg, modifier = Modifier.size(if (compact) 20.dp else 22.dp))
        Spacer(Modifier.height(4.dp))
        Text(
            label, color = fg, fontSize = if (compact) 11.sp else 12.sp, fontWeight = FontWeight.Medium,
            textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
        if (sub != null) {
            Text(
                sub, color = if (active) Bg.copy(alpha = 0.7f) else Muted, fontSize = 10.sp,
                textAlign = TextAlign.Center, maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ShortcutsTab() {
    val audio by Core.conn.audio.collectAsStateWithLifecycle()
    val keys by Core.store.hotkeys.collectAsStateWithLifecycle(initialValue = emptyList())
    val scope = rememberCoroutineScope()
    val wide = isWideLayout()
    val narrow = isNarrowPane()
    var editing by remember { mutableStateOf<Hotkey?>(null) }
    var creating by remember { mutableStateOf(false) }
    val micOff = audio.mic == "off"

    val navCard: @Composable () -> Unit = {
        SectionTitle("Navigasi & Jendela")
        Column(
            Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(22.dp))
                .background(Surf)
                .padding(if (narrow) 9.dp else 12.dp),
            verticalArrangement = Arrangement.spacedBy(if (narrow) 8.dp else 10.dp),
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(if (narrow) 6.dp else 8.dp)) {
                NavTextKey("Switch window", Icons.Default.FlipToFront, Modifier.weight(1f), compact = narrow) {
                    Core.conn.combo("Tab", "alt")
                }
                NavTextKey("Switch tab", Icons.Default.Tab, Modifier.weight(1f), compact = narrow) {
                    Core.conn.combo("Tab", "ctrl")
                }
            }
            Column(verticalArrangement = Arrangement.spacedBy(if (narrow) 6.dp else 8.dp)) {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(if (narrow) 6.dp else 8.dp)) {
                    Spacer(Modifier.weight(1f))
                    NavKey(Icons.Default.KeyboardArrowUp, Modifier.weight(1.25f), compact = narrow) { Core.conn.combo("Up") }
                    Spacer(Modifier.weight(1f))
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(if (narrow) 6.dp else 8.dp)) {
                    NavKey(Icons.Default.KeyboardArrowLeft, Modifier.weight(1f), compact = narrow) { Core.conn.combo("Left") }
                    NavKey(Icons.Default.KeyboardReturn, Modifier.weight(1.25f), primary = true, compact = narrow) { Core.conn.combo("Enter") }
                    NavKey(Icons.Default.KeyboardArrowRight, Modifier.weight(1f), compact = narrow) { Core.conn.combo("Right") }
                }
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(if (narrow) 6.dp else 8.dp)) {
                    Spacer(Modifier.weight(1f))
                    NavKey(Icons.Default.KeyboardArrowDown, Modifier.weight(1.25f), compact = narrow) { Core.conn.combo("Down") }
                    Spacer(Modifier.weight(1f))
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(if (narrow) 5.dp else 8.dp)) {
                NavTextKey("All windows", Icons.Default.Dashboard, Modifier.weight(1.18f), compact = narrow) {
                    Core.conn.combo("Tab", "win")
                }
                NavTextKey("Desktop", Icons.Default.DesktopWindows, Modifier.weight(1f), compact = narrow) {
                    Core.conn.combo("D", "win")
                }
                NavTextKey("Tutup", Icons.Default.Close, Modifier.weight(0.82f), danger = true, compact = narrow) {
                    Core.conn.combo("F4", "alt")
                }
            }
        }
    }

    val mediaMicSection: @Composable () -> Unit = {
        SectionTitle("Layar & Mikrofon")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(if (narrow) 6.dp else 8.dp)) {
            CompactActionBtn(
                label = if (micOff) "Mic Mati" else "Mikrofon",
                icon = if (micOff) Icons.Default.MicOff else Icons.Default.Mic,
                modifier = Modifier.weight(1f),
                active = micOff,
                compact = narrow,
            ) { Core.conn.send("mic.toggle") }
            CompactActionBtn(
                label = "Snip Layar",
                icon = Icons.Default.Crop,
                modifier = Modifier.weight(1f),
                compact = narrow,
            ) { Core.conn.combo("S", "win", "shift") }
            CompactActionBtn(
                label = "Record",
                icon = Icons.Default.FiberManualRecord,
                modifier = Modifier.weight(1f),
                compact = narrow,
            ) { Core.conn.combo("R", "win", "alt") }
        }
    }

    val editSection: @Composable () -> Unit = {
        SectionTitle("Edit Cepat")
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(if (narrow) 5.dp else 8.dp)) {
            CompactActionBtn("Copy", Icons.Default.ContentCopy, Modifier.weight(1f), compact = narrow) { Core.conn.combo("C", "ctrl") }
            CompactActionBtn("Paste", Icons.Default.ContentPaste, Modifier.weight(1f), compact = narrow) { Core.conn.combo("V", "ctrl") }
            CompactActionBtn("Undo", Icons.Default.Undo, Modifier.weight(1f), compact = narrow) { Core.conn.combo("Z", "ctrl") }
            CompactActionBtn("Redo", Icons.Default.Redo, Modifier.weight(1f), compact = narrow) { Core.conn.combo("Y", "ctrl") }
        }
    }

    val customHotkeysSection: @Composable () -> Unit = {
        SectionTitle("Hotkey Kustom", actionLabel = "Hotkey baru") { creating = true }
        if (keys.isEmpty()) {
            Box(
                Modifier
                    .fillMaxWidth()
                    .clip(RoundedCornerShape(18.dp))
                    .background(Surf)
                    .clickable { creating = true }
                    .padding(vertical = 18.dp),
                contentAlignment = Alignment.Center,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Icon(Icons.Default.Add, null, tint = Muted, modifier = Modifier.size(18.dp))
                    Text("Tambah tombol pintasan kustom", color = Muted, fontSize = 13.sp)
                }
            }
        } else {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                keys.chunked(2).forEach { rowItems ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        rowItems.forEach { h ->
                            CompactActionBtn(
                                label = h.label,
                                icon = Icons.Default.Keyboard,
                                modifier = Modifier.weight(1f),
                                compact = narrow,
                                sub = comboText(h.mods, h.key),
                                onLong = { editing = h },
                            ) {
                                Core.conn.combo(h.key, *h.mods.toTypedArray())
                            }
                        }
                        if (rowItems.size == 1) {
                            Spacer(Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }

    if (wide) {
        Row(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(top = 2.dp, bottom = 14.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalAlignment = Alignment.Top,
        ) {
            Column(Modifier.weight(1.05f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                navCard()
            }
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                mediaMicSection()
                editSection()
                customHotkeysSection()
            }
        }
    } else {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(rememberScrollState())
                .padding(top = 2.dp, bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            mediaMicSection()
            navCard()
            editSection()
            customHotkeysSection()
        }
    }

    if (creating || editing != null) {
        val cur = editing
        HotkeyDialog(
            initial = cur,
            onSave = { h ->
                scope.launch { Core.store.setHotkeys(if (cur != null) keys.map { if (it == cur) h else it } else keys + h) }
                creating = false; editing = null
            },
            onDelete = if (cur != null) ({
                scope.launch { Core.store.setHotkeys(keys.filter { it != cur }) }
                creating = false; editing = null
            }) else null,
            onDismiss = { creating = false; editing = null },
        )
    }
}

@Composable
private fun NavTextKey(label: String, icon: ImageVector, modifier: Modifier, danger: Boolean = false, compact: Boolean = false, onClick: () -> Unit) {
    val hf = LocalHapticFeedback.current
    val fg = if (danger) Danger else Ink
    Row(
        modifier
            .height(if (compact) 40.dp else 44.dp)
            .clip(RoundedCornerShape(if (compact) 12.dp else 14.dp))
            .background(Surf2)
            .clickable {
                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            }
            .padding(horizontal = if (compact) 5.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, tint = fg, modifier = Modifier.size(if (compact) 14.dp else 17.dp))
        Spacer(Modifier.width(if (compact) 4.dp else 6.dp))
        Text(label, color = fg, fontSize = if (compact) 10.5.sp else 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Composable
private fun NavKey(icon: ImageVector, modifier: Modifier, primary: Boolean = false, compact: Boolean = false, onClick: () -> Unit) {
    val hf = LocalHapticFeedback.current
    val bg = if (primary) Ink else Surf2
    val fg = if (primary) Bg else Ink
    Column(
        modifier
            .height(if (compact) 44.dp else 52.dp)
            .clip(RoundedCornerShape(if (compact) 14.dp else 16.dp))
            .background(bg)
            .clickable {
                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, tint = fg, modifier = Modifier.size(if (compact) 22.dp else 26.dp))
    }
}
