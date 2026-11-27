package com.pcremote

import android.graphics.BitmapFactory
import android.util.Base64
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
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
import androidx.compose.foundation.layout.width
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
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.launch

private val iconBmpCache = java.util.concurrent.ConcurrentHashMap<String, ImageBitmap>()

private fun decodeAppIcon(b64: String): ImageBitmap? {
    if (b64.isBlank()) return null
    iconBmpCache[b64]?.let { return it }
    return runCatching {
        val bytes = Base64.decode(b64, Base64.DEFAULT)
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)?.asImageBitmap()
        if (bmp != null) {
            if (iconBmpCache.size > 240) iconBmpCache.clear()
            iconBmpCache[b64] = bmp
        }
        bmp
    }.getOrNull()
}

@Composable
private fun AppIconBadge(app: AppItem, size: Dp = 48.dp, fontSize: TextUnit = 20.sp) {
    val bmp = remember(app.icon) { decodeAppIcon(app.icon) }
    if (bmp != null) {
        Image(
            bitmap = bmp,
            contentDescription = app.name,
            modifier = Modifier.size(size).clip(RoundedCornerShape(12.dp)),
            contentScale = ContentScale.Fit,
        )
    } else {
        Box(Modifier.size(size).clip(CircleShape).background(Ink), contentAlignment = Alignment.Center) {
            Text(
                app.name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: "?",
                color = Bg, fontSize = fontSize, fontWeight = FontWeight.Bold,
            )
        }
    }
}

@Composable
fun AppsPage() {
    val apps by Core.store.apps.collectAsStateWithLifecycle(initialValue = emptyList())
    val pcApps by Core.conn.pcApps.collectAsStateWithLifecycle()
    val connState by Core.conn.state.collectAsStateWithLifecycle()
    var picker by remember { mutableStateOf(false) }
    var removing by remember { mutableStateOf<AppItem?>(null) }
    val scope = rememberCoroutineScope()

    LaunchedEffect(connState, apps.size) {
        if (connState == Conn.Online && apps.any { it.icon.isBlank() } && pcApps == null) {
            Core.conn.requestApps()
        }
    }
    LaunchedEffect(pcApps, apps) {
        val list = pcApps ?: return@LaunchedEffect
        if (apps.any { it.icon.isBlank() }) {
            val byId = list.associateBy { it.id }
            var changed = false
            val updated = apps.map { a ->
                val fresh = byId[a.id]
                if (a.icon.isBlank() && fresh != null && fresh.icon.isNotBlank()) {
                    changed = true
                    a.copy(icon = fresh.icon)
                } else a
            }
            if (changed) Core.store.setApps(updated)
        }
    }

    val compact = isCompactChrome()
    val narrow = isNarrowPane()
    Column(Modifier.fillMaxSize().padding(horizontal = if (narrow) 10.dp else 16.dp)) {
        if (!compact) {
            Header("Aplikasi")
        }
        if (apps.isEmpty()) {
            Text(
                "Belum ada aplikasi. Tekan + untuk menambahkan dari PC.",
                color = Muted, fontSize = 13.sp, modifier = Modifier.padding(top = if (compact) 6.dp else 0.dp, bottom = 12.dp),
            )
        }
        LazyVerticalGrid(
            columns = GridCells.Adaptive(if (narrow) 86.dp else if (compact) 96.dp else 104.dp),
            horizontalArrangement = Arrangement.spacedBy(if (narrow) 8.dp else if (compact) 10.dp else 12.dp),
            verticalArrangement = Arrangement.spacedBy(if (narrow) 8.dp else if (compact) 10.dp else 12.dp),
            contentPadding = PaddingValues(top = if (compact) 6.dp else 0.dp, bottom = 16.dp),
            modifier = Modifier.weight(1f).fillMaxWidth(),
        ) {
            items(apps, key = { it.id }) { a ->
                AppTile(
                    a,
                    compact = compact,
                    narrow = narrow,
                    onClick = {
                        Core.conn.launch(a.id)
                        Core.toasts.tryEmit("Membuka ${a.name} di PC…")
                    },
                    onLong = { removing = a },
                )
            }
            item {
                Box(
                    Modifier.height(if (narrow) 90.dp else if (compact) 98.dp else 112.dp).clip(RoundedCornerShape(20.dp)).background(Surf2).clickable { picker = true },
                    contentAlignment = Alignment.Center,
                ) { Icon(Icons.Default.Add, "Tambah aplikasi", tint = Ink, modifier = Modifier.size(30.dp)) }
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
private fun AppTile(app: AppItem, compact: Boolean = false, narrow: Boolean = false, onClick: () -> Unit, onLong: () -> Unit) {
    val hf = LocalHapticFeedback.current
    Column(
        Modifier
            .height(if (narrow) 90.dp else if (compact) 98.dp else 112.dp)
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
            .padding(if (narrow) 6.dp else if (compact) 8.dp else 10.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        AppIconBadge(app, size = if (narrow) 36.dp else if (compact) 40.dp else 46.dp, fontSize = if (narrow) 16.sp else if (compact) 18.sp else 20.sp)
        Spacer(Modifier.height(if (compact) 5.dp else 8.dp))
        Text(app.name, color = Ink, fontSize = if (narrow) 11.sp else 12.sp, lineHeight = 14.sp, textAlign = TextAlign.Center, maxLines = 2, overflow = TextOverflow.Ellipsis)
    }
}

/** Daftar aplikasi dari PC (menu Start). Dipakai di halaman Aplikasi dan editor Macro. */
@Composable
fun AppPickerDialog(selected: Set<String>, onPick: (AppItem) -> Unit, onDismiss: () -> Unit) {
    val list by Core.conn.pcApps.collectAsStateWithLifecycle()
    val st by Core.conn.state.collectAsStateWithLifecycle()
    val landscape = isLandscape()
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
                    else -> LazyColumn(Modifier.heightIn(max = if (landscape) 180.dp else 380.dp)) {
                        items(l.filter { it.name.contains(q, ignoreCase = true) }, key = { it.id }) { a ->
                            Row(
                                Modifier.fillMaxWidth().clickable { onPick(a) }.padding(vertical = 8.dp, horizontal = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                AppIconBadge(a, size = 34.dp, fontSize = 15.sp)
                                Spacer(Modifier.width(12.dp))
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
