package com.pcremote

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
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material.icons.filled.ArrowForward
import androidx.compose.material.icons.filled.AutoFixHigh
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Close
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
import androidx.compose.material.icons.filled.OpenWith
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
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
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
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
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
    val cmd: String? = null,
    val hint: String? = null,
    val primary: Boolean = false,
    val danger: Boolean = false,
)

private data class DeckProfile(
    val id: String,
    val title: String,
    val acts: List<Act>,
)

private val windowsDeck = DeckProfile(
    id = "windows",
    title = "Windows",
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
    title = "Presentasi",
    acts = listOf(
        Act("Slide Sebelum", Icons.Default.ArrowBack, "Left"),
        Act("Slide Berikut", Icons.Default.ArrowForward, "Right", primary = true),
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
    title = "VS Code",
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
    title = "Komunikasi",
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
    title = "Dokumen",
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

    if (isBrowser) {
        if (hasAny(t, "youtube", "netflix", "twitch", "disney+", "prime video", "vidio", "bstation", "bilibili", "iqiyi", "viu", "crunchyroll", "plex", "spotify", "soundcloud")) return mediaDeck
        if (hasAny(t, "google slides", "powerpoint", "prezi", "pitch.com") || (t.contains("canva") && t.contains("present"))) return presentDeck
        if (hasAny(t, "figma", "canva", "photopea", "pixlr", "excalidraw")) return designDeck
        if (hasAny(t, "google meet", "meet.google", "discord", "zoom", "microsoft teams", "whatsapp", "telegram", "slack")) return commsDeck
        if (hasAny(t, "google docs", "google sheets", "notion", "overleaf", "office 365")) return officeDeck
        if (hasAny(t, "github.dev", "vscode.dev", "codesandbox", "stackblitz", "replit", "colab")) return codeDeck
    }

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

/**
 * Halaman Shortcut V2: Segmented Control atas ("Tools | Deck") + D-Pad toggle pil + Deck otomatis.
 */
@Composable
fun ToolsPage() {
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val safeTab = tab.coerceIn(0, 1)
    val compact = isCompactChrome()
    val narrow = isNarrowPane()

    Column(
        Modifier
            .fillMaxSize()
            .padding(
                start = if (narrow) 12.dp else 16.dp,
                end = if (narrow) 12.dp else 16.dp,
                top = if (narrow) 8.dp else 6.dp,
                bottom = if (compact) 8.dp else 12.dp,
            ),
        verticalArrangement = Arrangement.spacedBy(if (narrow) 8.dp else if (compact) 10.dp else 12.dp),
    ) {
        V2SegmentedControl(
            options = listOf("Tools", "Deck"),
            selectedIndex = safeTab,
            onSelect = { tab = it },
            height = if (narrow) 40.dp else if (compact) 42.dp else 46.dp,
            fontSize = if (narrow) 13.sp else 14.5.sp,
            modifier = Modifier.fillMaxWidth(),
        )
        Box(Modifier.weight(1f).fillMaxWidth()) {
            when (safeTab) {
                0 -> ShortcutsTab()
                else -> AppsDeckTab()
            }
        }
    }
}

@Composable
private fun DeckKeycap(
    label: String,
    icon: ImageVector,
    sub: String?,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    primary: Boolean = false,
    danger: Boolean = false,
    compact: Boolean = false,
    onClick: () -> Unit,
) {
    val hf = LocalHapticFeedback.current
    val shape = RoundedCornerShape(if (compact) 16.dp else 20.dp)
    val bg = if (active) Accent else Surf
    val fg = when {
        active -> Ink
        danger -> Danger
        primary -> AccentTint
        else -> Ink
    }
    Column(
        modifier
            .clip(shape)
            .background(bg)
            .clickable {
                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            }
            .padding(horizontal = if (compact) 10.dp else 14.dp, vertical = if (compact) 8.dp else 12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, tint = fg, modifier = Modifier.size(if (compact) 21.dp else 25.dp))
        Spacer(Modifier.height(if (compact) 4.dp else 6.dp))
        Text(
            label,
            color = if (danger && !active) Danger else Ink,
            fontSize = if (compact) 13.sp else 15.sp,
            fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        if (!sub.isNullOrBlank()) {
            Spacer(Modifier.height(2.dp))
            Text(
                sub,
                color = if (active) Ink.copy(alpha = 0.8f) else Muted,
                fontSize = if (compact) 11.sp else 12.5.sp,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun AppsDeckTab() {
    val activeApp by Core.conn.activeApp.collectAsStateWithLifecycle()
    val audio by Core.conn.audio.collectAsStateWithLifecycle()
    val wide = isWideLayout()
    val narrow = isNarrowPane()
    val compact = isCompactChrome()

    // Deteksi aplikasi 100% otomatis di belakang layar (banner informatif read-only tanpa tombol ganti manual)
    val curDeck = detectDeck(activeApp)
    val micOff = audio.mic == "off"
    val cols = if (wide) 4 else 2
    val gap = if (narrow) 7.dp else if (compact) 8.dp else 10.dp

    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.spacedBy(if (narrow) 8.dp else 10.dp)) {
        // Banner konteks Deck V2 (#141A24 + border biru halus, read-only)
        Row(
            Modifier
                .fillMaxWidth()
                .height(if (narrow) 34.dp else 38.dp)
                .clip(RoundedCornerShape(12.dp))
                .background(DeckBannerBg)
                .border(1.dp, DeckBannerBorder, RoundedCornerShape(12.dp))
                .padding(horizontal = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Box(Modifier.size(8.dp).clip(CircleShape).background(Good))
            Text(
                "Otomatis · ${curDeck.title}",
                color = Ink,
                fontSize = if (narrow) 12.sp else 13.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                "${curDeck.acts.size} aksi",
                color = Muted,
                fontSize = if (narrow) 11.sp else 12.sp,
                maxLines = 1,
            )
        }

        LazyVerticalGrid(
            columns = GridCells.Fixed(cols),
            horizontalArrangement = Arrangement.spacedBy(gap),
            verticalArrangement = Arrangement.spacedBy(gap),
            contentPadding = PaddingValues(bottom = 4.dp),
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            items(
                items = curDeck.acts,
                key = { "${curDeck.id}_${it.label}_${it.hint.orEmpty()}_${it.key}" },
                span = { GridItemSpan(it.span.coerceAtMost(cols)) },
            ) { a ->
                val isMic = a.cmd == "mic.toggle"
                val shortcutSub = when {
                    isMic -> if (micOff) "Mati" else "Aktif"
                    !a.hint.isNullOrBlank() -> "${a.hint} · ${comboText(a.mods, a.key)}"
                    a.key.isNotBlank() -> comboText(a.mods, a.key)
                    else -> null
                }
                val tileH = when {
                    narrow -> 68.dp
                    compact -> 78.dp
                    else -> 92.dp
                }
                DeckKeycap(
                    label = if (isMic && micOff) "Mic Mati" else a.label,
                    icon = if (isMic && !micOff) Icons.Default.Mic else a.icon,
                    sub = shortcutSub,
                    modifier = Modifier.height(tileH),
                    active = isMic && micOff,
                    primary = a.primary,
                    danger = a.danger,
                    compact = narrow || compact,
                ) {
                    if (a.cmd != null) Core.conn.send(a.cmd)
                    else Core.conn.combo(a.key, *a.mods.toTypedArray())
                }
            }
        }
    }
}

@Composable
private fun ShortcutsTab() {
    val audio by Core.conn.audio.collectAsStateWithLifecycle()
    val keys by Core.store.hotkeys.collectAsStateWithLifecycle(initialValue = emptyList())
    val wide = isWideLayout()
    val narrow = isNarrowPane()
    val compact = isCompactChrome()
    var showHotkeys by remember { mutableStateOf(false) }
    var showDpad by rememberSaveable { mutableStateOf(false) }
    var editing by remember { mutableStateOf<Hotkey?>(null) }
    var creating by remember { mutableStateOf(false) }
    val micOff = audio.mic == "off"
    val gap = if (narrow) 6.dp else if (compact) 8.dp else 10.dp
    val cardRad = if (narrow) 14.dp else 16.dp
    val hf = LocalHapticFeedback.current

    val dpadTogglePill: @Composable () -> Unit = {
        Row(
            Modifier
                .height(if (narrow) 28.dp else 32.dp)
                .clip(CircleShape)
                .background(if (showDpad) Accent else Surf)
                .let { if (!showDpad) it.border(1.dp, Line, CircleShape) else it }
                .clickable {
                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    showDpad = !showDpad
                }
                .padding(horizontal = if (narrow) 10.dp else 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp),
        ) {
            Icon(Icons.Default.OpenWith, null, tint = Ink, modifier = Modifier.size(14.dp))
            Text(
                if (showDpad) "D-Pad aktif" else "Tampil D-Pad",
                color = Ink,
                fontSize = if (narrow) 11.sp else 12.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
    }

    val captureRow: @Composable (Modifier) -> Unit = { rowMod ->
        Row(rowMod.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
            ShortcutMiniTile(
                label = if (micOff) "Mic Mati" else (if (narrow) "Mic" else "Mikrofon"),
                icon = if (micOff) Icons.Default.MicOff else Icons.Default.Mic,
                active = micOff,
                dotColor = if (audio.mic == "on") Good else if (micOff) Danger else null,
                compact = compact || narrow,
                radius = cardRad,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            ) { Core.conn.send("mic.toggle") }
            ShortcutMiniTile(
                label = "Snip",
                icon = Icons.Default.Crop,
                compact = compact || narrow,
                radius = cardRad,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            ) { Core.conn.combo("S", "win", "shift") }
            ShortcutMiniTile(
                label = "Rekam",
                icon = Icons.Default.FiberManualRecord,
                compact = compact || narrow,
                radius = cardRad,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            ) { Core.conn.combo("R", "win", "alt") }
            ShortcutMiniTile(
                label = if (keys.isNotEmpty() && !narrow) "Hotkey (${keys.size})" else "Hotkey",
                icon = Icons.Default.Keyboard,
                active = showHotkeys,
                compact = compact || narrow,
                radius = cardRad,
                modifier = Modifier.weight(1f).fillMaxHeight(),
            ) { showHotkeys = true }
        }
    }

    val editRow: @Composable (Modifier) -> Unit = { rowMod ->
        Row(rowMod.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
            ShortcutMiniTile("Undo", Icons.Default.Undo, compact = compact || narrow, radius = cardRad, modifier = Modifier.weight(1f).fillMaxHeight()) { Core.conn.combo("Z", "ctrl") }
            ShortcutMiniTile("Redo", Icons.Default.Redo, compact = compact || narrow, radius = cardRad, modifier = Modifier.weight(1f).fillMaxHeight()) { Core.conn.combo("Y", "ctrl") }
            ShortcutMiniTile("Copy", Icons.Default.ContentCopy, compact = compact || narrow, radius = cardRad, modifier = Modifier.weight(1f).fillMaxHeight()) { Core.conn.combo("C", "ctrl") }
            ShortcutMiniTile("Paste", Icons.Default.ContentPaste, compact = compact || narrow, radius = cardRad, modifier = Modifier.weight(1f).fillMaxHeight()) { Core.conn.combo("V", "ctrl") }
        }
    }

    val closeActiveBtn: @Composable () -> Unit = {
        Row(
            Modifier
                .fillMaxWidth()
                .height(if (narrow) 40.dp else if (compact) 44.dp else 50.dp)
                .clip(RoundedCornerShape(cardRad))
                .background(Surf)
                .clickable {
                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    Core.conn.combo("F4", "alt")
                }
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        ) {
            Icon(Icons.Default.Close, null, tint = Danger, modifier = Modifier.size(18.dp))
            Text(
                "Tutup aplikasi aktif",
                color = Danger,
                fontSize = if (narrow) 13.sp else 14.5.sp,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
            )
        }
    }

    val navGridBlock: @Composable (Modifier) -> Unit = { mod ->
        if (!showDpad) {
            // 2×2 WinGrid V2 (806:5914)
            Column(mod.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(gap)) {
                Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    NavWinCard("Ganti window", "Alt + Tab", Icons.Default.FlipToFront, narrow, cardRad, Modifier.weight(1f).fillMaxHeight()) {
                        Core.conn.combo("Tab", "alt")
                    }
                    NavWinCard("Ganti tab", "Ctrl + Tab", Icons.Default.Tab, narrow, cardRad, Modifier.weight(1f).fillMaxHeight()) {
                        Core.conn.combo("Tab", "ctrl")
                    }
                }
                Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    NavWinCard("Semua window", "Win + Tab", Icons.Default.Dashboard, narrow, cardRad, Modifier.weight(1f).fillMaxHeight()) {
                        Core.conn.combo("Tab", "win")
                    }
                    NavWinCard("Desktop", "Win + D", Icons.Default.DesktopWindows, narrow, cardRad, Modifier.weight(1f).fillMaxHeight()) {
                        Core.conn.combo("D", "win")
                    }
                }
            }
        } else {
            // 3×3 DPadGrid V2 (783:2973): Enter di tengah berwarna biru #0A6CDB
            Column(mod.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(gap)) {
                Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    DpadCell("Window", Icons.Default.FlipToFront, narrow, cardRad, modifier = Modifier.weight(1f).fillMaxHeight()) { Core.conn.combo("Tab", "alt") }
                    DpadArrowCell(Icons.Default.KeyboardArrowUp, "Atas", narrow, cardRad, modifier = Modifier.weight(1f).fillMaxHeight()) { Core.conn.combo("Up") }
                    DpadCell("Tab", Icons.Default.Tab, narrow, cardRad, modifier = Modifier.weight(1f).fillMaxHeight()) { Core.conn.combo("Tab", "ctrl") }
                }
                Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    DpadArrowCell(Icons.Default.KeyboardArrowLeft, "Kiri", narrow, cardRad, modifier = Modifier.weight(1f).fillMaxHeight()) { Core.conn.combo("Left") }
                    DpadCell("Enter", Icons.Default.KeyboardReturn, narrow, cardRad, primary = true, modifier = Modifier.weight(1f).fillMaxHeight()) { Core.conn.combo("Enter") }
                    DpadArrowCell(Icons.Default.KeyboardArrowRight, "Kanan", narrow, cardRad, modifier = Modifier.weight(1f).fillMaxHeight()) { Core.conn.combo("Right") }
                }
                Row(Modifier.weight(1f).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    DpadCell("Semua", Icons.Default.Dashboard, narrow, cardRad, modifier = Modifier.weight(1f).fillMaxHeight()) { Core.conn.combo("Tab", "win") }
                    DpadArrowCell(Icons.Default.KeyboardArrowDown, "Bawah", narrow, cardRad, modifier = Modifier.weight(1f).fillMaxHeight()) { Core.conn.combo("Down") }
                    DpadCell("Desktop", Icons.Default.DesktopWindows, narrow, cardRad, modifier = Modifier.weight(1f).fillMaxHeight()) { Core.conn.combo("D", "win") }
                }
            }
        }
    }

    if (wide) {
        // Landscape tanpa layar V2 (806:6337): 2 kolom seimbang
        Row(
            Modifier.fillMaxSize(),
            horizontalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            Column(
                Modifier.weight(1f).fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                V2SectionLabel("Tangkap & ketik")
                captureRow(Modifier.weight(1f))
                V2SectionLabel("Edit")
                editRow(Modifier.weight(1f))
                closeActiveBtn()
            }
            Column(
                Modifier.weight(1f).fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    V2SectionLabel("Navigasi", Modifier.weight(1f))
                    dpadTogglePill()
                }
                navGridBlock(Modifier.weight(1f))
            }
        }
    } else {
        // Portrait, Portrait + Layar, dan Landscape + Layar
        val miniRowH = when {
            narrow -> if (showDpad) 48.dp else 54.dp
            compact -> if (showDpad) 54.dp else 62.dp
            else -> if (showDpad) 66.dp else 76.dp
        }
        Column(
            Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(if (narrow) 6.dp else if (compact) 8.dp else 10.dp),
        ) {
            if (!narrow && !compact) V2SectionLabel("Tangkap & ketik")
            captureRow(Modifier.height(miniRowH))

            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                V2SectionLabel("Navigasi", Modifier.weight(1f))
                dpadTogglePill()
            }
            navGridBlock(Modifier.weight(1f))

            if (!narrow && !compact) V2SectionLabel("Edit")
            editRow(Modifier.height(miniRowH))

            closeActiveBtn()
        }
    }

    if (showHotkeys) {
        CustomHotkeysSheet(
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
private fun ShortcutMiniTile(
    label: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    active: Boolean = false,
    dotColor: Color? = null,
    compact: Boolean = false,
    radius: Dp = 16.dp,
    onClick: () -> Unit,
) {
    val hf = LocalHapticFeedback.current
    Box(
        modifier
            .clip(RoundedCornerShape(radius))
            .background(if (active) Accent else Surf)
            .clickable {
                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center,
        ) {
            Icon(icon, label, tint = Ink, modifier = Modifier.size(if (compact) 18.dp else 21.dp))
            Spacer(Modifier.height(if (compact) 3.dp else 5.dp))
            Text(
                label,
                color = Ink,
                fontSize = if (compact) 10.5.sp else 12.sp,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        if (dotColor != null) {
            Box(
                Modifier
                    .align(Alignment.TopEnd)
                    .padding(if (compact) 6.dp else 8.dp)
                    .size(if (compact) 6.dp else 8.dp)
                    .clip(CircleShape)
                    .background(dotColor),
            )
        }
    }
}

@Composable
private fun NavWinCard(
    label: String,
    shortcut: String,
    icon: ImageVector,
    compact: Boolean,
    radius: Dp,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val hf = LocalHapticFeedback.current
    Column(
        modifier
            .clip(RoundedCornerShape(radius))
            .background(Surf)
            .clickable {
                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            }
            .padding(horizontal = if (compact) 8.dp else 12.dp, vertical = if (compact) 6.dp else 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, null, tint = Ink, modifier = Modifier.size(if (compact) 19.dp else 23.dp))
        Spacer(Modifier.height(if (compact) 3.dp else 5.dp))
        Text(label, color = Ink, fontSize = if (compact) 12.sp else 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (!compact) {
            Text(shortcut, color = Muted, fontSize = 11.5.sp, maxLines = 1)
        }
    }
}

@Composable
private fun DpadCell(
    label: String,
    icon: ImageVector,
    compact: Boolean,
    radius: Dp,
    primary: Boolean = false,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val hf = LocalHapticFeedback.current
    Column(
        modifier
            .clip(RoundedCornerShape(radius))
            .background(if (primary) Accent else Surf)
            .clickable {
                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            }
            .padding(4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Icon(icon, label, tint = Ink, modifier = Modifier.size(if (compact) 17.dp else 21.dp))
        if (!compact || primary) {
            Spacer(Modifier.height(2.dp))
            Text(
                label,
                color = Ink,
                fontSize = if (compact) 10.5.sp else 12.sp,
                fontWeight = if (primary) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun DpadArrowCell(
    icon: ImageVector,
    desc: String,
    compact: Boolean,
    radius: Dp,
    modifier: Modifier,
    onClick: () -> Unit,
) {
    val hf = LocalHapticFeedback.current
    Box(
        modifier
            .clip(RoundedCornerShape(radius))
            .background(Surf2)
            .clickable {
                hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                onClick()
            },
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, desc, tint = Ink, modifier = Modifier.size(if (compact) 22.dp else 28.dp))
    }
}

/** Bottom Sheet Hotkey Kustom V2 (Figma V2 788:5686). */
@Composable
private fun CustomHotkeysSheet(
    keys: List<Hotkey>,
    onTrigger: (Hotkey) -> Unit,
    onEdit: (Hotkey) -> Unit,
    onAdd: () -> Unit,
    onDismiss: () -> Unit,
) {
    val hf = LocalHapticFeedback.current
    val landscape = isLandscape()
    V2BottomSheet(onDismiss = onDismiss) {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("Hotkey kustom", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            if (keys.isEmpty()) {
                Box(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Surf)
                        .padding(vertical = 22.dp, horizontal = 14.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("Belum ada hotkey kustom tersimpan.", color = Muted, fontSize = 13.5.sp)
                }
            } else {
                LazyColumn(
                    Modifier
                        .fillMaxWidth()
                        .heightIn(max = if (landscape) 180.dp else 320.dp)
                        .clip(RoundedCornerShape(16.dp))
                        .background(Surf),
                ) {
                    itemsIndexed(keys) { idx, h ->
                        if (idx > 0) InsetDivider(startInset = 50.dp)
                        Row(
                            Modifier
                                .fillMaxWidth()
                                .clickable {
                                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                                    onTrigger(h)
                                }
                                .padding(start = 14.dp, end = 6.dp, top = 10.dp, bottom = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Icon(Icons.Default.Keyboard, null, tint = AccentTint, modifier = Modifier.size(20.dp))
                            Column(Modifier.weight(1f)) {
                                Text(h.label, color = Ink, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(comboText(h.mods, h.key), color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            IconButton(onClick = { onEdit(h) }, modifier = Modifier.size(36.dp)) {
                                Icon(Icons.Default.Edit, "Ubah hotkey", tint = Muted, modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
            Row(
                Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Accent)
                    .clickable(onClick = onAdd),
                horizontalArrangement = Arrangement.spacedBy(6.dp, Alignment.CenterHorizontally),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(Icons.Default.Add, null, tint = Ink, modifier = Modifier.size(18.dp))
                Text("Hotkey baru", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
            Box(
                Modifier
                    .fillMaxWidth()
                    .height(48.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .background(Surf2)
                    .clickable(onClick = onDismiss),
                contentAlignment = Alignment.Center,
            ) {
                Text("Tutup", color = Ink, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
            }
        }
    }
}
