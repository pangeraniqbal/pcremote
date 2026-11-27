package com.pcremote

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.NavigationRailItemDefaults
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch

@Composable
fun App() {
    val st by Core.conn.state.collectAsStateWithLifecycle()
    Box(Modifier.fillMaxSize().background(Bg)) {
        when (val s = st) {
            is Conn.Boot -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator(color = Ink) }
            is Conn.Unpaired -> PairScreen(s.reason)
            else -> MainScreen()
        }
    }
}

private data class NavItem(val label: String, val icon: ImageVector)

private val NAV = listOf(
    NavItem("Musik", Icons.Default.MusicNote),
    NavItem("Aplikasi", Icons.Default.Apps),
    NavItem("Tools", Icons.Default.Build),
    NavItem("Pad", Icons.Default.TouchApp),
    NavItem("PC", Icons.Default.Computer),
)

@Composable
private fun PageContent() {
    when (Core.tab.intValue) {
        0 -> MusicPage()
        1 -> AppsPage()
        2 -> ToolsPage()
        3 -> PadPage()
        else -> PcPage()
    }
}

@Composable
private fun MainScreen() {
    val snack = remember { SnackbarHostState() }
    LaunchedEffect(Unit) {
        merge(Core.conn.errors, Core.toasts).collect { msg ->
            launch {
                snack.currentSnackbarData?.dismiss()
                snack.showSnackbar(msg)
            }
        }
    }

    val landscape = isLandscape()
    val hideNav = Core.tab.intValue == 3 && Core.padKb.value

    if (landscape) {
        Row(Modifier.fillMaxSize().background(Bg)) {
            if (!hideNav) {
                NavigationRail(
                    containerColor = Surf,
                    windowInsets = WindowInsets.safeDrawing.only(WindowInsetsSides.Vertical + WindowInsetsSides.Start),
                    modifier = Modifier.fillMaxHeight(),
                ) {
                    Column(
                        Modifier.fillMaxHeight().verticalScroll(rememberScrollState()).padding(vertical = 4.dp),
                        verticalArrangement = Arrangement.SpaceEvenly,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        NAV.forEachIndexed { i, n ->
                            NavigationRailItem(
                                selected = Core.tab.intValue == i,
                                onClick = { Core.tab.intValue = i },
                                icon = { Icon(n.icon, n.label, modifier = Modifier.size(21.dp)) },
                                label = { Text(n.label, fontSize = 10.sp, maxLines = 1) },
                                colors = NavigationRailItemDefaults.colors(
                                    selectedIconColor = Bg, selectedTextColor = Ink, indicatorColor = Ink,
                                    unselectedIconColor = Muted, unselectedTextColor = Muted,
                                ),
                            )
                        }
                    }
                }
            }
            val rightInsets = if (hideNav) {
                WindowInsets.ime.union(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
            } else {
                WindowInsets.ime.union(WindowInsets.safeDrawing.only(WindowInsetsSides.End + WindowInsetsSides.Bottom))
            }
            Scaffold(
                modifier = Modifier.weight(1f).fillMaxHeight(),
                containerColor = Bg,
                contentWindowInsets = WindowInsets(0, 0, 0, 0),
                topBar = { TopBar(compact = true, startSafeInset = hideNav) },
                snackbarHost = { SnackbarHost(snack) },
            ) { pad ->
                Box(Modifier.padding(pad).windowInsetsPadding(rightInsets).fillMaxSize()) {
                    PageContent()
                }
            }
        }
    } else {
        Scaffold(
            containerColor = Bg,
            contentWindowInsets = WindowInsets(0, 0, 0, 0),
            topBar = { TopBar(compact = false, startSafeInset = false) },
            snackbarHost = { SnackbarHost(snack) },
            bottomBar = {
                if (!hideNav) {
                    NavigationBar(containerColor = Surf) {
                        NAV.forEachIndexed { i, n ->
                            NavigationBarItem(
                                selected = Core.tab.intValue == i,
                                onClick = { Core.tab.intValue = i },
                                icon = { Icon(n.icon, n.label) },
                                label = { Text(n.label, fontSize = 11.sp) },
                                colors = NavigationBarItemDefaults.colors(
                                    selectedIconColor = Bg, selectedTextColor = Ink, indicatorColor = Ink,
                                    unselectedIconColor = Muted, unselectedTextColor = Muted,
                                ),
                            )
                        }
                    }
                }
            },
        ) { pad ->
            val mod = if (hideNav) {
                Modifier.padding(pad).windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)).fillMaxSize()
            } else {
                Modifier.padding(pad).consumeWindowInsets(pad).imePadding().fillMaxSize()
            }
            Box(mod) {
                PageContent()
            }
        }
    }

    if (Core.padSettings.value) {
        PadSettingsDialog(onDismiss = { Core.padSettings.value = false })
    }
}

@Composable
private fun TopBar(compact: Boolean, startSafeInset: Boolean) {
    val st by Core.conn.state.collectAsStateWithLifecycle()
    val name by Core.conn.serverName.collectAsStateWithLifecycle()
    var menu by remember { mutableStateOf(false) }
    var editIp by remember { mutableStateOf(false) }
    var ipText by remember { mutableStateOf("") }
    LaunchedEffect(editIp) {
        if (editIp) ipText = Core.store.lastHost() ?: ""
    }
    val (label, color) = when (st) {
        is Conn.Online -> "Terhubung" to Good
        is Conn.Connecting -> "Menghubungkan…" to Muted
        else -> "Terputus — mencoba lagi…" to Danger
    }
    val topMod = if (compact) {
        val sides = if (startSafeInset) {
            WindowInsetsSides.Top + WindowInsetsSides.Horizontal
        } else {
            WindowInsetsSides.Top + WindowInsetsSides.End
        }
        Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.safeDrawing.only(sides)).height(42.dp).padding(start = 16.dp, end = 4.dp)
    } else {
        Modifier.fillMaxWidth().statusBarsPadding().padding(start = 20.dp, end = 4.dp, top = 6.dp, bottom = 2.dp)
    }
    Row(topMod, verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(if (compact) 8.dp else 10.dp).clip(CircleShape).background(color))
        if (compact) {
            Row(
                Modifier.weight(1f).padding(start = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text(name.ifBlank { "PC" }, color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text("·", color = Muted, fontSize = 13.sp)
                Text(label, color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        } else {
            Column(Modifier.weight(1f).padding(start = 12.dp)) {
                Text(name.ifBlank { "PC" }, color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Text(label, color = Muted, fontSize = 12.sp)
            }
        }
        if (st is Conn.Lost) {
            Row(
                Modifier
                    .padding(end = 2.dp)
                    .clip(RoundedCornerShape(12.dp))
                    .background(Surf2)
                    .clickable {
                        Core.conn.reconnectNow()
                        Core.toasts.tryEmit("Menghubungkan ulang…")
                    }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Icon(Icons.Default.Refresh, null, tint = Ink, modifier = Modifier.size(14.dp))
                Text("Sambungkan", color = Ink, fontSize = 12.sp, fontWeight = FontWeight.Medium, maxLines = 1)
            }
        }
        Box {
            IconButton(onClick = { menu = true }, modifier = if (compact) Modifier.size(36.dp) else Modifier) {
                Icon(Icons.Default.MoreVert, "Menu", tint = Ink, modifier = if (compact) Modifier.size(20.dp) else Modifier)
            }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(
                    text = { Text("Pengaturan trackpad") },
                    onClick = { menu = false; Core.padSettings.value = true },
                )
                DropdownMenuItem(
                    text = { Text("Hubungkan ulang") },
                    onClick = {
                        menu = false
                        Core.conn.reconnectNow()
                        Core.toasts.tryEmit("Menghubungkan ulang…")
                    },
                )
                if (st !is Conn.Online) {
                    DropdownMenuItem(
                        text = { Text("Ganti IP PC") },
                        onClick = { menu = false; editIp = true },
                    )
                }
                DropdownMenuItem(text = { Text("Lupakan PC ini", color = Danger) }, onClick = { menu = false; Core.conn.forget() })
                DropdownMenuItem(
                    text = { Text("PC Remote v12.2", color = Muted, fontSize = 12.sp) },
                    onClick = {},
                    enabled = false,
                )
            }
        }
    }
    if (editIp) {
        AlertDialog(
            onDismissRequest = { editIp = false },
            title = { Text("Ganti alamat IP PC") },
            text = {
                OutlinedTextField(
                    value = ipText,
                    onValueChange = { ipText = it.trim() },
                    label = { Text("Alamat IP baru (tanpa pairing ulang)") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
            },
            confirmButton = {
                TextButton(
                    enabled = ipText.isNotBlank(),
                    onClick = {
                        Core.conn.updateHost(ipText)
                        Core.toasts.tryEmit("Menyambungkan ke $ipText…")
                        editIp = false
                    },
                ) { Text("Sambungkan") }
            },
            dismissButton = { TextButton(onClick = { editIp = false }) { Text("Batal") } },
        )
    }
}
