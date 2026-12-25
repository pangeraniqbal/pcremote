package com.pcremote

import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.ContentCopy
import androidx.compose.material.icons.filled.ContentPaste
import androidx.compose.material.icons.filled.DocumentScanner
import androidx.compose.material.icons.filled.FolderOpen
import androidx.compose.material.icons.filled.Image
import androidx.compose.material.icons.filled.InsertDriveFile
import androidx.compose.material.icons.filled.Link
import androidx.compose.material.icons.filled.OpenInBrowser
import androidx.compose.material.icons.filled.Save
import androidx.compose.material.icons.filled.TextFields
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private val SHARE_URL_RX = Regex("""https?://[^\s<>"']+""", RegexOption.IGNORE_CASE)

private sealed interface SharedPayload {
    data class Url(val url: String, val rawText: String) : SharedPayload
    data class PlainText(val text: String) : SharedPayload
    data class ImageUri(val uri: Uri, val name: String, val size: Long) : SharedPayload
    data class FileUri(val uri: Uri, val name: String, val size: Long) : SharedPayload
    data object Unsupported : SharedPayload
}

private fun formatFileSize(bytes: Long): String = when {
    bytes < 0L -> ""
    bytes < 1024L -> "$bytes B"
    bytes < 1024L * 1024L -> "${bytes / 1024L} KB"
    else -> "${"%.1f".format(bytes / (1024.0 * 1024.0))} MB"
}

/**
 * Activity transparan super ringan untuk menerima Share dari aplikasi Android manapun
 * (Chrome, YouTube, Gallery, WhatsApp, Files) langsung ke AllDeck Windows tanpa membuka halaman utama app.
 */
class ShareReceiveActivity : ComponentActivity() {
    private var scheduledColdCleanup = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Core.init(applicationContext)
        Core.conn.start()
        if (Core.conn.state.value is Conn.Lost) Core.conn.reconnectNow()

        val payload = parseIntent(intent)
        if (payload is SharedPayload.Unsupported) {
            Toast.makeText(this, "Unsupported shared content", Toast.LENGTH_SHORT).show()
            finishGracefully()
            return
        }

        setContent {
            AppTheme {
                ShareSheetScreen(
                    payload = payload,
                    onDone = { toastMsg ->
                        if (!toastMsg.isNullOrBlank()) {
                            Toast.makeText(applicationContext, toastMsg, Toast.LENGTH_SHORT).show()
                        }
                        finishGracefully()
                    },
                    onCancel = { finishGracefully() },
                )
            }
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) scheduleColdCleanup()
    }

    private fun finishGracefully() {
        scheduleColdCleanup()
        finish()
    }

    private fun scheduleColdCleanup() {
        if (scheduledColdCleanup) return
        scheduledColdCleanup = true
        // Bila aplikasi utama tidak terbuka & Speaker HP mati, hentikan koneksi dingin 400ms setelah pesan terkirim
        Core.scope.launch {
            delay(400L)
            if (!Core.mainActivityVisible && !Core.conn.audioStream.value && !Core.conn.phoneMicActive.value) {
                Core.conn.stop()
            }
        }
    }

    private fun parseIntent(i: Intent?): SharedPayload {
        if (i == null || i.action != Intent.ACTION_SEND) return SharedPayload.Unsupported
        val mime = (i.type ?: "").lowercase()

        val streamUri: Uri? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            i.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
        } else {
            @Suppress("DEPRECATION")
            i.getParcelableExtra(Intent.EXTRA_STREAM)
        }

        if (streamUri != null) {
            val (name, size) = queryMeta(streamUri, fallbackExt = if (mime.startsWith("image/")) ".jpg" else ".bin")
            return if (mime.startsWith("image/")) {
                SharedPayload.ImageUri(streamUri, name, size)
            } else {
                SharedPayload.FileUri(streamUri, name, size)
            }
        }

        val text = i.getStringExtra(Intent.EXTRA_TEXT)?.trim().orEmpty()
        if (text.isNotEmpty()) {
            val urlMatch = SHARE_URL_RX.find(text)?.value?.trimEnd('.', ',', ')', ']')
            return if (urlMatch != null) {
                SharedPayload.Url(urlMatch, text)
            } else {
                SharedPayload.PlainText(text)
            }
        }
        return SharedPayload.Unsupported
    }

    private fun queryMeta(uri: Uri, fallbackExt: String): Pair<String, Long> {
        var name = ""
        var size = -1L
        runCatching {
            contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    val si = c.getColumnIndex(OpenableColumns.SIZE)
                    if (ni >= 0) name = c.getString(ni).orEmpty()
                    if (si >= 0 && !c.isNull(si)) size = c.getLong(si)
                }
            }
        }
        if (name.isBlank()) name = uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() } ?: "Shared$fallbackExt"
        return name to size
    }

    @Composable
    private fun ShareSheetScreen(
        payload: SharedPayload,
        onDone: (String?) -> Unit,
        onCancel: () -> Unit,
    ) {
        val connState by Core.conn.state.collectAsStateWithLifecycle()
        val pcName by Core.conn.serverName.collectAsStateWithLifecycle()
        val scope = rememberCoroutineScope()

        val online = connState is Conn.Online
        val unpaired = connState is Conn.Unpaired

        var busy by remember { mutableStateOf(false) }
        var busyText by remember { mutableStateOf("") }
        var progress by remember { mutableFloatStateOf(0f) }
        var autoPaste by remember { mutableStateOf(true) }
        var err by remember { mutableStateOf<String?>(null) }
        var thumb by remember { mutableStateOf<ImageBitmap?>(null) }

        LaunchedEffect(payload) {
            if (payload is SharedPayload.ImageUri) {
                thumb = withContext(Dispatchers.IO) {
                    prepareUriToSnapJpeg(applicationContext, payload.uri, maxSide = 640)?.let {
                        decodePreviewImageBitmap(it, maxSide = 640)
                    }
                }
            }
        }

        fun runSendText(kind: String, value: String, action: String) {
            if (!online || busy) return
            scope.launch {
                busy = true
                busyText = "Sending to PC…"
                err = null
                val res = withContext(Dispatchers.IO) { Core.conn.sendHandoffText(kind, value, action) }
                busy = false
                if (res.ok) onDone(res.msg.ifBlank { "Sent to PC" })
                else err = res.err.ifBlank { "Failed to send to PC" }
            }
        }

        fun runSendImage(img: SharedPayload.ImageUri, action: String) {
            if (!online || busy) return
            scope.launch {
                busy = true
                busyText = when (action) {
                    "ocr" -> "Extracting text on PC…"
                    "paste_image" -> if (autoPaste) "Pasting image on PC…" else "Copying image to PC…"
                    else -> "Sending image to PC…"
                }
                progress = 0f
                err = null
                val res = withContext(Dispatchers.IO) {
                    if (action == "paste_image" || action == "ocr") {
                        val bytes = prepareUriToSnapJpeg(applicationContext, img.uri)
                            ?: return@withContext HandoffFileResponse(ok = false, err = "Cannot read image")
                        val sr = Core.conn.sendSnap(bytes, action, autoPaste)
                        HandoffFileResponse(
                            ok = sr.ok,
                            path = sr.path,
                            text = sr.text,
                            msg = if (action == "ocr") {
                                if (autoPaste) "OCR text pasted on PC" else "OCR text copied to PC"
                            } else {
                                if (autoPaste) "Image pasted on PC" else "Image copied to PC"
                            },
                            err = sr.err,
                        )
                    } else {
                        val ins = contentResolver.openInputStream(img.uri)
                            ?: return@withContext HandoffFileResponse(ok = false, err = "Cannot read image file")
                        ins.use {
                            Core.conn.sendHandoffFile(img.name, img.size, action, autoPaste, it) { p -> progress = p }
                        }
                    }
                }
                busy = false
                if (res.ok) onDone(res.msg.ifBlank { "Sent to PC" })
                else err = res.err.ifBlank { "Transfer failed" }
            }
        }

        fun runSendFile(file: SharedPayload.FileUri, action: String) {
            if (!online || busy) return
            scope.launch {
                busy = true
                busyText = "Sending ${file.name}…"
                progress = 0f
                err = null
                val res = withContext(Dispatchers.IO) {
                    val ins = contentResolver.openInputStream(file.uri)
                        ?: return@withContext HandoffFileResponse(ok = false, err = "Cannot read file")
                    ins.use {
                        Core.conn.sendHandoffFile(file.name, file.size, action, autoPaste = false, it) { p -> progress = p }
                    }
                }
                busy = false
                if (res.ok) onDone(res.msg.ifBlank { "Saved to PC" })
                else err = res.err.ifBlank { "Transfer failed" }
            }
        }

        Box(
            Modifier
                .fillMaxSize()
                .clickable(enabled = !busy, onClick = onCancel),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Column(
                Modifier
                    .fillMaxWidth()
                    .widthIn(max = 520.dp)
                    .clip(RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp))
                    .background(SurfClick)
                    .clickable(enabled = false) {}
                    .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom))
                    .padding(horizontal = 18.dp, vertical = 14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    Modifier
                        .align(Alignment.CenterHorizontally)
                        .size(width = 38.dp, height = 4.dp)
                        .clip(CircleShape)
                        .background(Line),
                )

                // Header + live connection indicator
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text("Send to PC", color = Ink, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    Box(
                        Modifier
                            .size(8.dp)
                            .clip(CircleShape)
                            .background(when {
                                online -> Good
                                connState is Conn.Connecting -> Muted
                                else -> Danger
                            }),
                    )
                    Text(
                        when {
                            online -> pcName.ifBlank { "PC" }
                            unpaired -> "Not paired"
                            connState is Conn.Connecting -> "Connecting…"
                            else -> "Offline"
                        },
                        color = if (online) Good else Muted,
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }

                // Content preview card
                Row(
                    Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(16.dp))
                        .background(Surf)
                        .padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    if (payload is SharedPayload.ImageUri && thumb != null) {
                        Image(
                            bitmap = thumb!!,
                            contentDescription = null,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.size(54.dp).clip(RoundedCornerShape(10.dp)),
                        )
                    } else {
                        val icon = when (payload) {
                            is SharedPayload.Url -> Icons.Default.Link
                            is SharedPayload.PlainText -> Icons.Default.TextFields
                            is SharedPayload.ImageUri -> Icons.Default.Image
                            else -> Icons.Default.InsertDriveFile
                        }
                        Box(
                            Modifier.size(44.dp).clip(RoundedCornerShape(12.dp)).background(Surf2),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(icon, null, tint = AccentTint, modifier = Modifier.size(22.dp))
                        }
                    }
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                        val (title, sub) = when (payload) {
                            is SharedPayload.Url -> payload.url to "Web Link"
                            is SharedPayload.PlainText -> payload.text to "${payload.text.length} chars"
                            is SharedPayload.ImageUri -> payload.name to formatFileSize(payload.size).ifBlank { "Image" }
                            is SharedPayload.FileUri -> payload.name to formatFileSize(payload.size).ifBlank { "File" }
                            SharedPayload.Unsupported -> "" to ""
                        }
                        Text(title, color = Ink, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        if (sub.isNotBlank()) {
                            Text(sub, color = Muted, fontSize = 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        }
                    }
                }

                if (busy) {
                    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            CircularProgressIndicator(color = Accent, strokeWidth = 2.dp, modifier = Modifier.size(18.dp))
                            Text(busyText, color = Ink, fontSize = 13.5.sp, fontWeight = FontWeight.Medium)
                        }
                        if (progress > 0f) {
                            LinearProgressIndicator(
                                progress = { progress },
                                modifier = Modifier.fillMaxWidth().height(4.dp).clip(CircleShape),
                                color = Accent,
                                trackColor = Line,
                            )
                        }
                    }
                } else {
                    if (!err.isNullOrBlank()) {
                        Text(err!!, color = Danger, fontSize = 12.5.sp)
                    } else if (unpaired) {
                        Text("Pair AllDeck with your PC first.", color = Danger, fontSize = 13.sp)
                    }

                    when (payload) {
                        is SharedPayload.Url -> {
                            ShareBtn("Open in PC Browser", Icons.Default.OpenInBrowser, primary = true, enabled = online) {
                                runSendText("url", payload.url, "open")
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                ShareBtn("Paste on PC", Icons.Default.ContentPaste, primary = false, enabled = online, Modifier.weight(1f)) {
                                    runSendText("url", payload.url, "paste")
                                }
                                ShareBtn("Copy to PC", Icons.Default.ContentCopy, primary = false, enabled = online, Modifier.weight(1f)) {
                                    runSendText("url", payload.url, "copy")
                                }
                            }
                        }
                        is SharedPayload.PlainText -> {
                            ShareBtn("Paste on PC (Ctrl+V)", Icons.Default.ContentPaste, primary = true, enabled = online) {
                                runSendText("text", payload.text, "paste")
                            }
                            ShareBtn("Copy to PC", Icons.Default.ContentCopy, primary = false, enabled = online) {
                                runSendText("text", payload.text, "copy")
                            }
                        }
                        is SharedPayload.ImageUri -> {
                            Row(
                                Modifier
                                    .height(32.dp)
                                    .clip(CircleShape)
                                    .background(if (autoPaste) AccentBg else Surf)
                                    .border(1.dp, if (autoPaste) AccentTint.copy(alpha = 0.6f) else Line, CircleShape)
                                    .clickable { autoPaste = !autoPaste }
                                    .padding(horizontal = 12.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                if (autoPaste) Icon(Icons.Default.Check, null, tint = AccentTint, modifier = Modifier.size(14.dp))
                                Text("Auto-Paste (Ctrl+V)", color = if (autoPaste) AccentTint else Muted, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                            }
                            ShareBtn(if (autoPaste) "Paste Image on PC" else "Copy Image to PC", Icons.Default.ContentPaste, primary = true, enabled = online) {
                                runSendImage(payload, "paste_image")
                            }
                            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                ShareBtn("OCR Text", Icons.Default.DocumentScanner, primary = false, enabled = online, Modifier.weight(1f)) {
                                    runSendImage(payload, "ocr")
                                }
                                ShareBtn("Save & Open", Icons.Default.FolderOpen, primary = false, enabled = online, Modifier.weight(1f)) {
                                    runSendImage(payload, "save_open")
                                }
                            }
                        }
                        is SharedPayload.FileUri -> {
                            ShareBtn("Save & Open on PC", Icons.Default.FolderOpen, primary = true, enabled = online) {
                                runSendFile(payload, "save_open")
                            }
                            ShareBtn("Save to Downloads", Icons.Default.Save, primary = false, enabled = online) {
                                runSendFile(payload, "save")
                            }
                        }
                        SharedPayload.Unsupported -> {}
                    }

                    Box(
                        Modifier
                            .fillMaxWidth()
                            .height(44.dp)
                            .clip(RoundedCornerShape(14.dp))
                            .background(Surf)
                            .clickable(onClick = onCancel),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text("Cancel", color = Muted, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }

    @Composable
    private fun ShareBtn(
        label: String,
        icon: ImageVector,
        primary: Boolean,
        enabled: Boolean,
        modifier: Modifier = Modifier.fillMaxWidth(),
        onClick: () -> Unit,
    ) {
        val bg = when {
            !enabled -> Surf2.copy(alpha = 0.55f)
            primary -> Accent
            else -> Surf2
        }
        Row(
            modifier
                .height(48.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(bg)
                .clickable(enabled = enabled, onClick = onClick)
                .padding(horizontal = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterHorizontally),
        ) {
            Icon(icon, null, tint = if (enabled) Ink else Muted, modifier = Modifier.size(18.dp))
            Text(label, color = if (enabled) Ink else Muted, fontSize = 14.5.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}
