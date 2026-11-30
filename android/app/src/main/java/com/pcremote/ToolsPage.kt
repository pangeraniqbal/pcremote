package com.pcremote

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowForward
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.Comment
import androidx.compose.material.icons.filled.Computer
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
import androidx.compose.material.icons.filled.Keyboard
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
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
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
    val hint: String? = null,
    val primary: Boolean = false,
    val danger: Boolean = false,
)

private data class DeckProfile(
    val id: String,
    val title: String,
    val icon: ImageVector,
    val acts: List<Act>,
)

private val windowsDeck = DeckProfile(
    id = "windows",
    title = "Windows",
    icon = Icons.Default.Computer,
    acts = listOf(
        Act("File Explorer", Icons.Default.Folder, "E", listOf("win")),
        Act("Cari di PC", Icons.Default.Search, "S", listOf("win")),
        Act("Clipboard", Icons.Default.ContentPaste, "V", listOf("win")),
        Act("Emoji", Icons.Default.EmojiEmotions, ".", listOf("win")),
        Act("Task Manager", Icons.Default.Dashboard, "Esc", listOf("ctrl", "shift")),
        Act("Settings", Icons.Default.Settings, "I", listOf("win")),
        Act("Folder Baru", Icons.Default.CreateNewFolder, "N", listOf("ctrl", "shift")),
        Act("Kunci PC", Icons.Default.Lock, "L", listOf("win")),
    ),
)

private val mediaDeck = DeckProfile(
    id = "media",
    title = "Media",
    icon = Icons.Default.PlayCircle,
    acts = listOf(
        Act("Play / Pause", Icons.Default.PlayCircle, "Space", span = 2, primary = true),
        Act("Mundur", Icons.Default.FastRewind, "Left"),
        Act("Maju", Icons.Default.FastForward, "Right"),
        Act("Volume -", Icons.Default.VolumeDown, "Down"),
        Act("Volume +", Icons.Default.VolumeUp, "Up"),
        Act("Layar Penuh", Icons.Default.Fullscreen, "F"),
        Act("Mini Player", Icons.Default.PictureInPictureAlt, "I"),
        Act("Subtitle", Icons.Default.Subtitles, "C"),
        Act("Mute Video", Icons.Default.VolumeOff, "M"),
        Act("Video Berikut", Icons.Default.SkipNext, "N", listOf("shift"), span = 2),
    ),
)

private val browserDeck = DeckProfile(
    id = "browser",
    title = "Browser",
    icon = Icons.Default.OpenInNew,
    acts = listOf(
        Act("Tab Sebelum", Icons.Default.ArrowBack, "Tab", listOf("ctrl", "shift")),
        Act("Tab Berikut", Icons.Default.ArrowForward, "Tab", listOf("ctrl")),
        Act("Tab Baru", Icons.Default.OpenInNew, "T", listOf("ctrl"), primary = true),
        Act("Tutup Tab", Icons.Default.Close, "W", listOf("ctrl"), danger = true),
        Act("Refresh", Icons.Default.Refresh, "R", listOf("ctrl")),
        Act("Address Bar", Icons.Default.Search, "L", listOf("ctrl")),
        Act("Buka Kembali", Icons.Default.Restore, "T", listOf("ctrl", "shift")),
        Act("Cari Halaman", Icons.Default.FindReplace, "F", listOf("ctrl")),
        Act("Downloads", Icons.Default.Download, "J", listOf("ctrl")),
        Act("Riwayat", Icons.Default.History, "H", listOf("ctrl")),
    ),
)

private val presentDeck = DeckProfile(
    id = "present",
    title = "Present",
    icon = Icons.Default.Slideshow,
    acts = listOf(
        Act("Slide Sebelum", Icons.Default.ArrowBack, "Left", tall = true),
        Act("Slide Berikut", Icons.Default.ArrowForward, "Right", tall = true, primary = true),
        Act("Mulai Slide", Icons.Default.Slideshow, "F5"),
        Act("Dari Slide Ini", Icons.Default.PlayArrow, "F5", listOf("shift")),
        Act("Laser", Icons.Default.Edit, "L", listOf("ctrl")),
        Act("Akhiri Slide", Icons.Default.Stop, "Esc", danger = true),
        Act("Layar Hitam", Icons.Default.DarkMode, "B"),
        Act("Layar Putih", Icons.Default.LightMode, "W"),
    ),
)

private val codeDeck = DeckProfile(
    id = "code",
    title = "Coding",
    icon = Icons.Default.Code,
    acts = listOf(
        Act("Run / Debug", Icons.Default.PlayArrow, "F5", primary = true),
        Act("Simpan", Icons.Default.Save, "S", listOf("ctrl")),
        Act("Format Kode", Icons.Default.AutoFixHigh, "F", listOf("shift", "alt")),
        Act("Terminal", Icons.Default.Terminal, "`", listOf("ctrl")),
        Act("Komentar", Icons.Default.Comment, "/", listOf("ctrl")),
        Act("Buka Cepat", Icons.Default.Search, "P", listOf("ctrl")),
        Act("Command", Icons.Default.Build, "P", listOf("ctrl", "shift")),
        Act("Cari di File", Icons.Default.FindReplace, "F", listOf("ctrl", "shift")),
        Act("Duplikat Baris", Icons.Default.ContentCopy, "Down", listOf("shift", "alt")),
        Act("Sidebar", Icons.Default.Dashboard, "B", listOf("ctrl")),
    ),
)

private val editingDeck = DeckProfile(
    id = "editing",
    title = "Editing",
    icon = Icons.Default.ContentCut,
    acts = listOf(
        Act("Play / Stop", Icons.Default.PlayCircle, "Space", span = 2, primary = true),
        Act("Frame -1", Icons.Default.ArrowBack, "Left"),
        Act("Frame +1", Icons.Default.ArrowForward, "Right"),
        Act("Split", Icons.Default.ContentCut, "B", listOf("ctrl"), hint = "CapCut / Resolve"),
        Act("Cut", Icons.Default.ContentCut, "K", listOf("ctrl"), hint = "Premiere"),
        Act("Undo", Icons.Default.Undo, "Z", listOf("ctrl")),
        Act("Redo", Icons.Default.Redo, "Z", listOf("ctrl", "shift")),
        Act("Zoom Out", Icons.Default.ZoomOut, "-"),
        Act("Zoom In", Icons.Default.ZoomIn, "="),
        Act("Hapus Klip", Icons.Default.Delete, "Delete", span = 2, danger = true),
    ),
)

private val designDeck = DeckProfile(
    id = "design",
    title = "Desain",
    icon = Icons.Default.Edit,
    acts = listOf(
        Act("Undo", Icons.Default.Undo, "Z", listOf("ctrl")),
        Act("Redo", Icons.Default.Redo, "Z", listOf("ctrl", "shift")),
        Act("Duplikat", Icons.Default.ContentCopy, "D", listOf("ctrl")),
        Act("Batal Pilih", Icons.Default.Close, "Esc"),
        Act("Zoom Out", Icons.Default.ZoomOut, "-", listOf("ctrl")),
        Act("Zoom In", Icons.Default.ZoomIn, "=", listOf("ctrl")),
        Act("Group", Icons.Default.Folder, "G", listOf("ctrl")),
        Act("Ungroup", Icons.Default.OpenInNew, "G", listOf("ctrl", "shift")),
        Act("Reset Zoom", Icons.Default.FitScreen, "0", listOf("ctrl")),
        Act("Simpan", Icons.Default.Save, "S", listOf("ctrl"), primary = true),
    ),
)

private val commsDeck = DeckProfile(
    id = "comms",
    title = "Meeting",
    icon = Icons.Default.Videocam,
    acts = listOf(
        Act("Mic PC", Icons.Default.MicOff, "", span = 2, cmd = "mic.toggle", primary = true),
        Act("Mic", Icons.Default.Mic, "A", listOf("alt"), hint = "Zoom"),
        Act("Kamera", Icons.Default.Videocam, "V", listOf("alt"), hint = "Zoom"),
        Act("Mic", Icons.Default.MicOff, "D", listOf("ctrl"), hint = "Meet"),
        Act("Kamera", Icons.Default.Videocam, "E", listOf("ctrl"), hint = "Meet"),
        Act("Mic", Icons.Default.MicOff, "M", listOf("ctrl", "shift"), hint = "Discord / Teams"),
        Act("Deafen", Icons.Default.VolumeOff, "D", listOf("ctrl", "shift"), hint = "Discord"),
        Act("Share Layar", Icons.Default.ScreenShare, "S", listOf("alt"), hint = "Zoom"),
        Act("Cari Chat", Icons.Default.Search, "K", listOf("ctrl")),
    ),
)

private val officeDeck = DeckProfile(
    id = "office",
    title = "Office",
    icon = Icons.Default.Save,
    acts = listOf(
        Act("Simpan", Icons.Default.Save, "S", listOf("ctrl"), primary = true),
        Act("Cari", Icons.Default.Search, "F", listOf("ctrl")),
        Act("Bold", Icons.Default.FormatBold, "B", listOf("ctrl")),
        Act("Italic", Icons.Default.FormatItalic, "I", listOf("ctrl")),
        Act("Underline", Icons.Default.FormatUnderlined, "U", listOf("ctrl")),
        Act("Pilih Semua", Icons.Default.SelectAll, "A", listOf("ctrl")),
        Act("Ganti Teks", Icons.Default.FindReplace, "H", listOf("ctrl")),
        Act("Cetak", Icons.Default.Print, "P", listOf("ctrl")),
    ),
)

private val ALL_DECKS = listOf(
    windowsDeck, mediaDeck, browserDeck, presentDeck, codeDeck,
    editingDeck, designDeck, commsDeck, officeDeck,
)

private val BROWSER_PROCS = setOf(
    "chrome", "msedge", "firefox", "brave", "opera", "vivaldi", "arc", "zen", "waterfox", "thorium",
)

private fun hasAny(text: String, vararg keys: String): Boolean =
    keys.any { text.contains(it, ignoreCase = true) }

/** Menentukan profil Deck otomatis di belakang layar berdasarkan aplikasi yang aktif di PC. */
private fun detectDeck(act: ActiveAppInfo): DeckProfile {
    val p = act.proc.trim().lowercase()
    val t = act.title.trim().lowercase()
    if (p.isEmpty() && t.isEmpty()) return windowsDeck

    val isBrowser = p in BROWSER_PROCS

    // 1. Konteks spesifik di dalam Browser (YouTube, Slides, Figma, Meet, Docs, Web IDE, dll.)
    if (isBrowser) {
        if (hasAny(t, "youtube", "netflix", "twitch", "disney+", "prime video", "vidio", "bstation", "bilibili", "iqiyi", "viu", "crunchyroll", "plex", "spotify", "soundcloud")) return mediaDeck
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

    if (p in setOf("vlc", "mpc-hc", "mpc-hc64", "mpc-be", "mpc-be64", "potplayer", "potplayermini64", "potplayermini", "mpv", "kmplayer", "gom", "wmplayer", "zunevideo", "kodi", "plex", "spotify", "itunes", "applemusic", "aimp", "foobar2000", "musicbee") ||
        hasAny(t, "movies & tv", "film & tv", "media player", "vlc media player", "netflix")) return mediaDeck

    if (p in setOf("powerpnt", "simpress", "wpp", "keynote") ||
        hasAny(t, "powerpoint", "libreoffice impress")) return presentDeck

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

    return windowsDeck
}

private val TABS = listOf("Tools", "Deck")

@Composable
fun ToolsPage() {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val safeTab = tab.coerceIn(0, TABS.lastIndex)
    val screenOn = isScreenActive()
    val compact = isCompactChrome()
    val narrow = isNarrowPane()
    val tabIcons = listOf(Icons.Default.Build, Icons.Default.Dashboard)
    Column(Modifier.fillMaxSize().padding(horizontal = if (narrow) 10.dp else 16.dp)) {
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (safeTab) {
                0 -> ShortcutsTab()
                else -> AppsDeckTab()
            }
        }
        // Navigasi tab di bawah agar mudah dijangkau satu tangan (Tools di kiri, Deck di kanan; ikon-saja saat tampil layar)
        Row(
            Modifier
                .fillMaxWidth()
                .padding(top = if (compact) 4.dp else 8.dp, bottom = if (compact) 6.dp else 10.dp)
                .surfaceCard(16.dp)
                .padding(if (narrow) 3.dp else 4.dp),
            horizontalArrangement = Arrangement.spacedBy(if (narrow) 3.dp else 4.dp),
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
                    if (screenOn) {
                        Icon(
                            tabIcons[i],
                            contentDescription = title,
                            tint = if (sel) Bg else Muted,
                            modifier = Modifier.size(if (narrow) 17.dp else 19.dp),
                        )
                    } else {
                        Text(
                            title,
                            color = if (sel) Bg else Muted,
                            fontSize = if (narrow) 12.sp else 13.5.sp,
                            fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Medium,
                            maxLines = 1,
                            softWrap = false,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun DeckChip(
    label: String,
    selected: Boolean,
    compact: Boolean,
    icon: ImageVector? = null,
    dotColor: Color? = null,
    onClick: () -> Unit,
) {
    val fg = if (selected) Bg else Ink
    Row(
        Modifier
            .height(if (compact) 32.dp else 36.dp)
            .surfaceCard(12.dp, bg = if (selected) Ink else Surf, showBorder = !selected)
            .clickable(onClick = onClick)
            .padding(horizontal = if (compact) 10.dp else 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        if (dotColor != null) {
            Box(Modifier.size(if (compact) 6.dp else 7.dp).clip(CircleShape).background(dotColor))
        }
        if (icon != null) {
            Icon(icon, null, tint = fg, modifier = Modifier.size(if (compact) 14.dp else 15.dp))
        }
        Text(
            label,
            color = fg,
            fontSize = if (compact) 11.5.sp else 12.5.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Medium,
            maxLines = 1,
            softWrap = false,
        )
    }
}

@Composable
private fun DeckKeycap(
    label: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    hint: String? = null,
    active: Boolean = false,
    primary: Boolean = false,
    danger: Boolean = false,
    compact: Boolean = false,
    onClick: () -> Unit,
) {
    val hf = LocalHapticFeedback.current
    val shape = RoundedCornerShape(if (compact) 16.dp else 18.dp)
    val bg = when {
        active -> Ink
        primary -> Surf2
        else -> Surf
    }
    val fg = when {
        active -> Bg
        danger -> Danger
        else -> Ink
    }
    val baseMod = modifier
        .clip(shape)
        .background(bg)
        .let { m ->
            when {
                active -> m
                primary -> m.border(1.dp, Line.copy(alpha = 0.7f), shape)
                else -> m.border(1.dp, CardBorder, shape)
            }
        }
        .clickable {
            hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            onClick()
        }
        .padding(horizontal = if (compact) 8.dp else 12.dp, vertical = if (compact) 6.dp else 10.dp)

    val inlineText = buildAnnotatedString {
        append(label)
        if (!hint.isNullOrBlank()) {
            withStyle(
                SpanStyle(
                    color = if (active) Bg.copy(alpha = 0.72f) else Muted,
                    fontSize = if (compact) 11.sp else 12.sp,
                    fontWeight = FontWeight.Normal,
                ),
            ) {
                append(" · ")
                append(hint)
            }
        }
    }

    Column(
        baseMod,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, tint = fg, modifier = Modifier.size(if (compact) 21.dp else 25.dp))
        Spacer(Modifier.height(if (compact) 4.dp else 6.dp))
        Text(
            inlineText,
            color = fg,
            fontSize = if (compact) 12.5.sp else 14.sp,
            lineHeight = if (compact) 15.sp else 17.sp,
            fontWeight = if (primary || active) FontWeight.SemiBold else FontWeight.Medium,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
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
    val micOff = audio.mic == "off"
    val chipH = if (narrow) 32.dp else 36.dp
    val cols = if (wide) 4 else 2
    val gap = if (narrow) 6.dp else if (compact) 8.dp else 10.dp

    Column(Modifier.fillMaxSize()) {
        // Grid tombol aksi mengisi penuh area atas secara proporsional tanpa ruang kosong di bawah
        BoxWithConstraints(Modifier.weight(1f).fillMaxWidth()) {
            val totalCells = curDeck.acts.sumOf { it.span.coerceAtMost(cols) }
            val rowCount = maxOf(1, (totalCells + cols - 1) / cols)
            val availH = (maxHeight - gap * (rowCount - 1) - 6.dp).coerceAtLeast(64.dp)
            val hasTallRow = !wide && curDeck.acts.any { it.tall } && rowCount > 1
            val minRowH = if (narrow) 64.dp else if (compact) 68.dp else 74.dp
            val maxRowH = if (wide) 140.dp else 148.dp
            val tallRowH = if (hasTallRow) (availH * 0.31f).coerceIn(minRowH + 16.dp, 168.dp) else 0.dp
            val normalRowH = if (hasTallRow) {
                ((availH - tallRowH) / (rowCount - 1)).coerceIn(minRowH, maxRowH)
            } else {
                (availH / rowCount).coerceIn(minRowH, maxRowH)
            }

            LazyVerticalGrid(
                columns = GridCells.Fixed(cols),
                horizontalArrangement = Arrangement.spacedBy(gap),
                verticalArrangement = Arrangement.spacedBy(gap),
                contentPadding = PaddingValues(top = 4.dp, bottom = 2.dp),
                modifier = Modifier.fillMaxSize(),
            ) {
                items(
                    items = curDeck.acts,
                    key = { "${curDeck.id}_${it.label}_${it.hint.orEmpty()}_${it.key}" },
                    span = { GridItemSpan(it.span.coerceAtMost(cols)) },
                ) { a ->
                    val isMic = a.cmd == "mic.toggle"
                    val h = if (hasTallRow && a.tall) tallRowH else normalRowH
                    DeckKeycap(
                        label = if (isMic && micOff) "Mic Mati" else a.label,
                        icon = if (isMic && !micOff) Icons.Default.Mic else a.icon,
                        hint = if (isMic) (if (micOff) "PC" else "Aktif") else a.hint,
                        modifier = Modifier.height(h),
                        active = isMic && micOff,
                        primary = a.primary,
                        danger = a.danger,
                        compact = narrow || h < 76.dp,
                    ) {
                        if (a.cmd != null) Core.conn.send(a.cmd)
                        else Core.conn.combo(a.key, *a.mods.toTypedArray())
                    }
                }
            }
        }

        // Pemilih profil + Switch Window di zona jempol bawah (tepat di atas tab Pintasan / Deck)
        Row(
            Modifier
                .fillMaxWidth()
                .padding(top = if (compact) 6.dp else 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(if (narrow) 6.dp else 8.dp),
        ) {
            Row(
                Modifier
                    .weight(1f)
                    .horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val isAuto = mode == "auto"
                DeckChip(
                    label = if (isAuto) "Auto · ${autoDeck.title}" else "Auto",
                    selected = isAuto,
                    compact = narrow,
                    dotColor = if (isAuto) Color(0xFF2E9E53) else Good,
                ) { mode = "auto" }
                ALL_DECKS.forEach { d ->
                    DeckChip(
                        label = d.title,
                        selected = mode == d.id,
                        compact = narrow,
                        icon = d.icon,
                    ) { mode = d.id }
                }
            }
            Box(
                Modifier
                    .height(chipH)
                    .width(if (narrow) 38.dp else 44.dp)
                    .surfaceCard(12.dp, bg = Surf2)
                    .clickable {
                        hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        Core.conn.combo("Tab", "alt")
                    },
                contentAlignment = Alignment.Center,
            ) {
                Icon(Icons.Default.FlipToFront, "Switch window", tint = Ink, modifier = Modifier.size(if (narrow) 17.dp else 19.dp))
            }
        }
    }
}

@Composable
private fun CompactActionBtn(
    label: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    danger: Boolean = false,
    compact: Boolean = false,
    iconOnly: Boolean = false,
    dotColor: Color? = null,
    onClick: () -> Unit,
) {
    val hf = LocalHapticFeedback.current
    val bg = if (active) Ink else Surf
    val fg = if (active) Bg else if (danger) Danger else Ink
    Box(
        modifier
            .surfaceCard(if (compact) 14.dp else 17.dp, bg = bg, showBorder = !active)
            .clickable {
                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.padding(horizontal = if (compact) 3.dp else 6.dp, vertical = if (compact) 4.dp else 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(icon, label, tint = fg, modifier = Modifier.size(if (iconOnly) (if (compact) 20.dp else 23.dp) else (if (compact) 17.dp else 21.dp)))
            if (!iconOnly) {
                Spacer(Modifier.height(if (compact) 2.dp else 4.dp))
                Text(
                    label,
                    color = fg,
                    fontSize = if (compact) 10.sp else 11.5.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        if (dotColor != null) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(if (compact) 5.dp else 7.dp)
                    .size(if (compact) 5.5.dp else 6.5.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
        }
    }
}

@Composable
private fun ShortcutsTab() {
    val audio by Core.conn.audio.collectAsStateWithLifecycle()
    val keys by Core.store.hotkeys.collectAsStateWithLifecycle(initialValue = emptyList())
    val wide = isWideLayout()
    val narrow = isNarrowPane()
    val screenOn = isScreenActive()
    val compact = isCompactChrome()
    var showHotkeys by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Hotkey?>(null) }
    var creating by remember { mutableStateOf(false) }
    val micOff = audio.mic == "off"
    val tight = narrow || compact

    val navCard: @Composable (Modifier) -> Unit = { cardMod ->
        val pad = if (narrow) 7.dp else if (compact) 9.dp else 12.dp
        val gap = if (narrow) 5.dp else if (compact) 7.dp else 10.dp
        Column(
            cardMod
                .fillMaxWidth()
                .surfaceCard(if (narrow) 16.dp else 20.dp)
                .padding(pad),
            verticalArrangement = Arrangement.spacedBy(gap),
        ) {
            Row(Modifier.weight(0.85f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                NavTextKey(if (narrow) "Window" else "Switch window", Icons.Default.FlipToFront, Modifier.weight(1f).fillMaxHeight(), compact = tight, iconOnly = screenOn) {
                    Core.conn.combo("Tab", "alt")
                }
                NavTextKey(if (narrow) "Tab" else "Switch tab", Icons.Default.Tab, Modifier.weight(1f).fillMaxHeight(), compact = tight, iconOnly = screenOn) {
                    Core.conn.combo("Tab", "ctrl")
                }
            }
            Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                Spacer(Modifier.weight(1f))
                NavKey(Icons.Default.KeyboardArrowUp, Modifier.weight(1.25f).fillMaxHeight(), compact = tight) { Core.conn.combo("Up") }
                Spacer(Modifier.weight(1f))
            }
            Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                NavKey(Icons.Default.KeyboardArrowLeft, Modifier.weight(1f).fillMaxHeight(), compact = tight) { Core.conn.combo("Left") }
                NavKey(Icons.Default.KeyboardReturn, Modifier.weight(1.25f).fillMaxHeight(), primary = true, compact = tight) { Core.conn.combo("Enter") }
                NavKey(Icons.Default.KeyboardArrowRight, Modifier.weight(1f).fillMaxHeight(), compact = tight) { Core.conn.combo("Right") }
            }
            Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                Spacer(Modifier.weight(1f))
                NavKey(Icons.Default.KeyboardArrowDown, Modifier.weight(1.25f).fillMaxHeight(), compact = tight) { Core.conn.combo("Down") }
                Spacer(Modifier.weight(1f))
            }
            Row(Modifier.weight(0.85f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(if (narrow) 4.dp else gap)) {
                NavTextKey(if (narrow) "Semua" else "All windows", Icons.Default.Dashboard, Modifier.weight(if (screenOn) 1f else 1.15f).fillMaxHeight(), compact = tight, iconOnly = screenOn) {
                    Core.conn.combo("Tab", "win")
                }
                NavTextKey("Desktop", Icons.Default.DesktopWindows, Modifier.weight(1f).fillMaxHeight(), compact = tight, iconOnly = screenOn) {
                    Core.conn.combo("D", "win")
                }
                NavTextKey("Tutup", Icons.Default.Close, Modifier.weight(if (screenOn) 1f else 0.85f).fillMaxHeight(), danger = true, compact = tight, iconOnly = screenOn) {
                    Core.conn.combo("F4", "alt")
                }
            }
        }
    }

    val hotkeyLabel = if (keys.isNotEmpty() && !narrow) "Hotkey (${keys.size})" else "Hotkey"

    if (wide) {
        Row(
            Modifier.fillMaxSize().padding(top = 4.dp, bottom = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            navCard(Modifier.weight(1.1f).fillMaxHeight())
            Column(
                Modifier.weight(0.95f).fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CompactActionBtn(
                        label = if (micOff) "Mic Mati" else "Mikrofon",
                        icon = if (micOff) Icons.Default.MicOff else Icons.Default.Mic,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        active = micOff,
                        compact = true,
                        dotColor = if (audio.mic == "on") Good else null,
                    ) { Core.conn.send("mic.toggle") }
                    CompactActionBtn(
                        label = "Snip",
                        icon = Icons.Default.Crop,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        compact = true,
                    ) { Core.conn.combo("S", "win", "shift") }
                }
                Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CompactActionBtn(
                        label = "Record",
                        icon = Icons.Default.FiberManualRecord,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        compact = true,
                    ) { Core.conn.combo("R", "win", "alt") }
                    CompactActionBtn(
                        label = hotkeyLabel,
                        icon = Icons.Default.Keyboard,
                        modifier = Modifier.weight(1f).fillMaxHeight(),
                        active = showHotkeys,
                        compact = true,
                    ) { showHotkeys = true }
                }
                Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CompactActionBtn("Copy", Icons.Default.ContentCopy, Modifier.weight(1f).fillMaxHeight(), compact = true) { Core.conn.combo("C", "ctrl") }
                    CompactActionBtn("Paste", Icons.Default.ContentPaste, Modifier.weight(1f).fillMaxHeight(), compact = true) { Core.conn.combo("V", "ctrl") }
                }
                Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    CompactActionBtn("Undo", Icons.Default.Undo, Modifier.weight(1f).fillMaxHeight(), compact = true) { Core.conn.combo("Z", "ctrl") }
                    CompactActionBtn("Redo", Icons.Default.Redo, Modifier.weight(1f).fillMaxHeight(), compact = true) { Core.conn.combo("Y", "ctrl") }
                }
            }
        }
    } else {
        // Portrait & Mode Tampil Layar (Portrait / Landscape 40%): semua tombol pas 1 layar, ikon-saja saat tampil layar
        val rowH = if (narrow) 40.dp else if (compact) 48.dp else 70.dp
        val vGap = if (narrow) 6.dp else if (compact) 8.dp else 12.dp
        val hGap = if (narrow) 5.dp else 8.dp
        Column(
            Modifier.fillMaxSize().padding(top = if (narrow) 2.dp else 4.dp, bottom = 2.dp),
            verticalArrangement = Arrangement.spacedBy(vGap),
        ) {
            Row(Modifier.fillMaxWidth().height(rowH), horizontalArrangement = Arrangement.spacedBy(hGap)) {
                CompactActionBtn(
                    label = if (micOff) "Mic Mati" else (if (narrow) "Mic" else "Mikrofon"),
                    icon = if (micOff) Icons.Default.MicOff else Icons.Default.Mic,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    active = micOff,
                    compact = tight,
                    iconOnly = screenOn,
                    dotColor = if (audio.mic == "on") Good else null,
                ) { Core.conn.send("mic.toggle") }
                CompactActionBtn(
                    label = "Snip",
                    icon = Icons.Default.Crop,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    compact = tight,
                    iconOnly = screenOn,
                ) { Core.conn.combo("S", "win", "shift") }
                CompactActionBtn(
                    label = if (narrow) "Rec" else "Record",
                    icon = Icons.Default.FiberManualRecord,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    compact = tight,
                    iconOnly = screenOn,
                ) { Core.conn.combo("R", "win", "alt") }
                CompactActionBtn(
                    label = hotkeyLabel,
                    icon = Icons.Default.Keyboard,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    active = showHotkeys,
                    compact = tight,
                    iconOnly = screenOn,
                ) { showHotkeys = true }
            }
            navCard(Modifier.weight(1f))
            Row(Modifier.fillMaxWidth().height(rowH), horizontalArrangement = Arrangement.spacedBy(hGap)) {
                CompactActionBtn("Copy", Icons.Default.ContentCopy, Modifier.weight(1f).fillMaxHeight(), compact = tight, iconOnly = screenOn) { Core.conn.combo("C", "ctrl") }
                CompactActionBtn("Paste", Icons.Default.ContentPaste, Modifier.weight(1f).fillMaxHeight(), compact = tight, iconOnly = screenOn) { Core.conn.combo("V", "ctrl") }
                CompactActionBtn("Undo", Icons.Default.Undo, Modifier.weight(1f).fillMaxHeight(), compact = tight, iconOnly = screenOn) { Core.conn.combo("Z", "ctrl") }
                CompactActionBtn("Redo", Icons.Default.Redo, Modifier.weight(1f).fillMaxHeight(), compact = tight, iconOnly = screenOn) { Core.conn.combo("Y", "ctrl") }
            }
        }
    }

    if (showHotkeys) {
        CustomHotkeysDialog(
            keys = keys,
            onTrigger = { h -> Core.conn.combo(h.key, *h.mods.toTypedArray()) },
            onEdit = { h -> editing = h },
            onAdd = { creating = true },
            onDismiss = { showHotkeys = false },
        )
    }

    if (creating || editing != null) {
        val cur = editing
        HotkeyDialog(
            initial = cur,
            onSave = { h ->
                Core.scope.launch { Core.store.setHotkeys(if (cur != null) keys.map { if (it == cur) h else it } else keys + h) }
                creating = false; editing = null
            },
            onDelete = if (cur != null) ({
                Core.scope.launch { Core.store.setHotkeys(keys.filter { it != cur }) }
                creating = false; editing = null
            }) else null,
            onDismiss = { creating = false; editing = null },
        )
    }
}

@Composable
private fun CustomHotkeysDialog(
    keys: List<Hotkey>,
    onTrigger: (Hotkey) -> Unit,
    onEdit: (Hotkey) -> Unit,
    onAdd: () -> Unit,
    onDismiss: () -> Unit,
) {
    val hf = LocalHapticFeedback.current
    val landscape = isLandscape()
    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Hotkey Kustom", modifier = Modifier.weight(1f))
                Row(
                    Modifier
                        .clip(RoundedCornerShape(10.dp))
                        .background(Ink)
                        .clickable(onClick = onAdd)
                        .padding(horizontal = 10.dp, vertical = 5.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(3.dp),
                ) {
                    Icon(Icons.Default.Add, null, tint = Bg, modifier = Modifier.size(15.dp))
                    Text("Baru", color = Bg, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                }
            }
        },
        text = {
            if (keys.isEmpty()) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Surf2)
                        .clickable(onClick = onAdd)
                        .padding(vertical = 22.dp, horizontal = 12.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        Icon(Icons.Default.Add, null, tint = Muted, modifier = Modifier.size(18.dp))
                        Text("Tambah hotkey kustom", color = Muted, fontSize = 13.sp)
                    }
                }
            } else {
                LazyColumn(
                    Modifier.fillMaxWidth().heightIn(max = if (landscape) 200.dp else 380.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    items(keys) { h ->
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(Surf2)
                                .clickable {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onTrigger(h)
                                }
                                .padding(start = 12.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(Icons.Default.Keyboard, null, tint = Ink, modifier = Modifier.size(19.dp))
                            Column(Modifier.weight(1f)) {
                                Text(h.label, color = Ink, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(comboText(h.mods, h.key), color = Muted, fontSize = 11.5.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            IconButton(onClick = { onEdit(h) }, modifier = Modifier.size(34.dp)) {
                                Icon(Icons.Default.Edit, "Ubah hotkey", tint = Muted, modifier = Modifier.size(17.dp))
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Tutup") } },
    )
}

@Composable
private fun NavTextKey(
    label: String,
    icon: ImageVector,
    modifier: Modifier,
    danger: Boolean = false,
    compact: Boolean = false,
    iconOnly: Boolean = false,
    onClick: () -> Unit,
) {
    val hf = LocalHapticFeedback.current
    val fg = if (danger) Danger else Ink
    Row(
        modifier
            .surfaceCard(if (compact) 11.dp else 14.dp, bg = Surf2)
            .clickable {
                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            }
            .padding(horizontal = if (iconOnly) 4.dp else if (compact) 5.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.Center,
    ) {
        Icon(icon, label, tint = fg, modifier = Modifier.size(if (iconOnly) (if (compact) 17.dp else 19.dp) else (if (compact) 14.dp else 17.dp)))
        if (!iconOnly) {
            Spacer(Modifier.width(if (compact) 4.dp else 6.dp))
            Text(label, color = fg, fontSize = if (compact) 10.5.sp else 12.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun NavKey(icon: ImageVector, modifier: Modifier, primary: Boolean = false, compact: Boolean = false, onClick: () -> Unit) {
    val hf = LocalHapticFeedback.current
    val bg = if (primary) Ink else Surf2
    val fg = if (primary) Bg else Ink
    Column(
        modifier
            .surfaceCard(if (compact) 12.dp else 15.dp, bg = bg, showBorder = !primary)
            .clickable {
                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, tint = fg, modifier = Modifier.size(if (compact) 19.dp else 26.dp))
    }
}
