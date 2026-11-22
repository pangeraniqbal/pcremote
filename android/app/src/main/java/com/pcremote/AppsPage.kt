package com.pcremote

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

@Composable
fun AppsPage() {
    val apps by Core.store.apps.collectAsStateWithLifecycle(initialValue = emptyList())
    var picker by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<AppItem?>(null) }
    val scope = rememberCoroutineScope()

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Header("Aplikasi")
        if (apps.isEmpty()) {
            Text(
                "Belum ada aplikasi. Tekan + untuk menambahkan aplikasi dari PC, lalu tekan tombolnya untuk membuka di PC. Tekan lama untuk menghapus.",
                color = Muted, fontSize = 13.sp, modifier = Modifier.padding(bottom = 12.dp),
            )
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(104.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
            contentPadding = PaddingValues(bottom = 16.dp),
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            items(apps, key = { it.id }) { a ->
                AppTile(
                    a,
                    onClick = {
                        Core.conn.launch(a.id)
                        Core.toasts.tryEmit("Membuka ${a.name} di PC…")
                    },
                    onLong = { removing = a },
                )
            }
            item {
                Box(
                    Modifier.height(112.dp).clip(RoundedCornerShape(20.dp)).background(Surf2).clickable { picker = true },
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Default.Add, "Tambah aplikasi", tint = Ink, modifier = Modifier.size(32.dp)) }
            }
        }
    }

    if (picker) {
        AppPickerDialog(
            selected = apps.map { it.id }.toSet(),
            onPick = { a ->
                scope.launch {
                    Core.store.setApps(if (apps.any { it.id == a.id }) apps.filter { it.id != a.id } else apps + a)
                }
            },
            onDismiss = { picker = false },
        )
    }

    removing?.let { a ->
        AlertDialog(
            onDismissRequest = { removing = null },
            title = { Text("Hapus ${a.name}?") },
            text = { Text("Hanya menghapus tombol di HP. Aplikasi di PC tidak terpengaruh.") },
            confirmButton = {
                TextButton(onClick = {
                    scope.launch { Core.store.setApps(apps.filter { it.id != a.id }) }
                    removing = null
                }) { Text("Hapus", color = Danger) }
            },
            dismissButton = { TextButton(onClick = { removing = null }) { Text("Batal") } },
        )
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun AppTile(app: AppItem, onClick: () -> Unit, onLong: () -> Unit) {
    val hf = LocalHapticFeedback.current
    Column(
        Modifier
            .height(112.dp)
            .clip(RoundedCornerShape(20.dp))
            .background(Surf)
            .combinedClickable(
                onClick = {
                    hf.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    onClick()
                },
                onLongClick = {
                    hf.performHapticFeedback(HapticFeedbackType.LongPress)
                    onLong()
                },
            )
            .padding(10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(Modifier.size(46.dp).clip(CircleShape).background(Ink), contentAlignment = Alignment.Center) {
            Text(app.name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?", color = Bg, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(8.dp))
        Text(app.name, color = Ink, fontSize = 12.sp, lineHeight = 15.sp, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** Daftar aplikasi dari PC (menu Start). Dipakai di halaman Aplikasi dan editor Macro. */
@Composable
fun AppPickerDialog(selected: Set<String>, onPick: (AppItem) -> Unit, onDismiss: () -> Unit) {
    val list by Core.conn.pcApps.collectAsStateWithLifecycle()
    val st by Core.conn.state.collectAsStateWithLifecycle()
    var q by remember { mutableStateOf("") }
    LaunchedEffect(Unit) { Core.conn.requestApps() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Aplikasi di PC") },
        text = {
            Column {
                OutlinedTextField(
                    value = q, onValueChange = { q = it }, singleLine = true,
                    placeholder = { Text("Cari aplikasi…") }, modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                val l = list
                when {
                    l == null && st != Conn.Online ->
                        Text("Tidak terhubung ke PC.", color = Muted, modifier = Modifier.padding(16.dp))
                    l == null ->
                        Box(Modifier.fillMaxWidth().padding(24.dp), contentAlignment = Alignment.Center) {
                            CircularProgressIndicator(color = Ink)
                        }
                    else -> LazyColumn(Modifier.heightIn(max = 380.dp)) {
                        items(l.filter { it.name.contains(q, ignoreCase = true) }, key = { it.id }) { a ->
                            Row(
                                Modifier.fillMaxWidth().clickable { onPick(a) }.padding(vertical = 12.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(a.name, color = Ink, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                                if (a.id in selected) Icon(Icons.Default.Check, null, tint = Good)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("Selesai") } },
    )
}
