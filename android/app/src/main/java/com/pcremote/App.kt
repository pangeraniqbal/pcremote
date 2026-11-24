package com.pcremote

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.union
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Apps
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Computer
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material.icons.filled.TouchApp
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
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

    val hideBottomNav = Core.tab.intValue == 3 && Core.padKb.value

    Scaffold(
        containerColor = Bg,
        contentWindowInsets = WindowInsets(0, 0, 0, 0),
        topBar = { TopBar() },
        snackbarHost = { SnackbarHost(snack) },
        bottomBar = {
            if (!hideBottomNav) {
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
        val mod = if (hideBottomNav) {
            Modifier.padding(pad).windowInsetsPadding(WindowInsets.ime.union(WindowInsets.navigationBars)).fillMaxSize()
        } else {
            Modifier.padding(pad).consumeWindowInsets(pad).imePadding().fillMaxSize()
        }
        Box(mod) {
            when (Core.tab.intValue) {
                0 -> MusicPage()
                1 -> AppsPage()
                2 -> ToolsPage()
                3 -> PadPage()
                else -> PcPage()
            }
        }
    }

    if (Core.padSettings.value) {
        PadSettingsDialog(onDismiss = { Core.padSettings.value = false })
    }
}

@Composable
private fun TopBar() {
    val st by Core.conn.state.collectAsStateWithLifecycle()
    val name by Core.conn.serverName.collectAsStateWithLifecycle()
    var menu by remember { mutableStateOf(false) }
    val (label, color) = when (st) {
        is Conn.Online -> "Terhubung" to Good
        is Conn.Connecting -> "Menghubungkan…" to Muted
        else -> "Terputus — mencoba lagi…" to Danger
    }
    Row(
        Modifier.fillMaxWidth().statusBarsPadding().padding(start = 20.dp, end = 4.dp, top = 6.dp, bottom = 2.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(10.dp).clip(CircleShape).background(color))
        Column(Modifier.weight(1f).padding(start = 12.dp)) {
            Text(name.ifBlank { "PC" }, color = Ink, fontWeight = FontWeight.SemiBold, fontSize = 16.sp, maxLines = 1)
            Text(label, color = Muted, fontSize = 12.sp)
        }
        Box {
            IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, "Menu", tint = Ink) }
            DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                DropdownMenuItem(
                    text = { Text("Pengaturan trackpad") },
                    onClick = { menu = false; Core.padSettings.value = true },
                )
                DropdownMenuItem(text = { Text("Hubungkan ulang") }, onClick = { menu = false; Core.conn.reconnectNow() })
                DropdownMenuItem(text = { Text("Lupakan PC ini", color = Danger) }, onClick = { menu = false; Core.conn.forget() })
                DropdownMenuItem(
                    text = { Text("PC Remote v11.0", color = Muted, fontSize = 12.sp) },
                    onClick = {},
                    enabled = false,
                )
            }
        }
    }
}
