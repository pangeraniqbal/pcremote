package com.pcremote

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Bedtime
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material.icons.filled.PowerSettingsNew
import androidx.compose.material.icons.filled.RestartAlt
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

@Composable
fun PcPage() {
    var confirm by remember { mutableStateOf<Triple<String, String, String>?>(null) }  // aksi, judul, pesan
    val h = Modifier.height(150.dp)

    Column(Modifier.fillMaxSize().padding(horizontal = 16.dp)) {
        Header("PC")
        Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Tile("Shutdown", Icons.Default.PowerSettingsNew, h.weight(1f), danger = true) {
                    confirm = Triple("shutdown", "Matikan PC?", "PC akan mati dalam beberapa detik.")
                }
                Tile("Restart", Icons.Default.RestartAlt, h.weight(1f)) {
                    confirm = Triple("restart", "Restart PC?", "PC akan dimulai ulang. Simpan pekerjaan lebih dulu.")
                }
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                Tile("Sleep", Icons.Default.Bedtime, h.weight(1f)) {
                    confirm = Triple("sleep", "Tidurkan PC?", "Koneksi akan terputus sampai PC dibangunkan.")
                }
                Tile("Lock", Icons.Default.Lock, h.weight(1f)) {
                    Core.conn.power("lock")
                    Core.toasts.tryEmit("PC dikunci")
                }
            }
        }
        Text(
            "Koneksi tersambung lagi otomatis setelah PC menyala dan PC Remote berjalan.",
            color = Muted, fontSize = 12.sp, modifier = Modifier.padding(top = 16.dp),
        )
    }

    confirm?.let { (action, title, msg) ->
        AlertDialog(
            onDismissRequest = { confirm = null },
            title = { Text(title) },
            text = { Text(msg) },
            confirmButton = {
                TextButton(onClick = {
                    Core.conn.power(action)
                    confirm = null
                }) { Text("Ya", color = if (action == "shutdown") Danger else Ink) }
            },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Batal") } },
        )
    }
}
