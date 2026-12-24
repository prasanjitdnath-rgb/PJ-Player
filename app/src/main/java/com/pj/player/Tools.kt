package com.pj.player

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Environment
import android.os.StatFs
import android.provider.DocumentsContract
import android.util.LruCache
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.documentfile.provider.DocumentFile
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.security.SecureRandom
import kotlin.math.abs

// ------------------------------------------------------------------ shared bits
@Composable
fun ToolHeader(title: String, onBack: () -> Unit, trailing: @Composable RowScope.() -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 12.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
        Text(
            title, fontSize = 22.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).padding(start = 6.dp),
        )
        trailing()
    }
}

@Composable
private fun Note(text: String) {
    Box(Modifier.fillMaxSize().padding(32.dp), Alignment.Center) { Text(text, color = Pj.dim) }
}

@Composable
private fun SectionCard(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Pj.card).padding(16.dp), content = content)
}


// ------------------------------------------------------------------ Recycle Bin
@Composable
fun RecycleScreen(ops: MediaOps, refreshKey: Int, onBack: () -> Unit) {
    val ctx = LocalContext.current
    var trashed by remember { mutableStateOf<List<VideoItem>>(emptyList()) }
    var confirmEmpty by remember { mutableStateOf(false) }
    LaunchedEffect(refreshKey) { trashed = withContext(Dispatchers.IO) { VideoRepository.loadTrashed(ctx) } }

    Column(Modifier.fillMaxSize()) {
        ToolHeader("Recycle Bin", onBack) {
            if (trashed.isNotEmpty()) TextButton({ confirmEmpty = true }) { Text("Empty") }
        }
        when {
            android.os.Build.VERSION.SDK_INT < 30 ->
                Note("Recycle Bin needs Android 11 or newer. On this device deleted videos are removed permanently.")
            trashed.isEmpty() -> Note("Recycle Bin is empty. Deleted videos stay here for about 30 days.")
            else -> LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                items(trashed, key = { it.id }) { v ->
                    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                        VideoThumb(v, Modifier.width(120.dp).height(68.dp).clip(RoundedCornerShape(8.dp)))
                        Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                            Text(v.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                            Text(fmtSize(v.size), fontSize = 12.sp, color = Pj.dim)
                        }
                        IconButton({ ops.trash(listOf(v), false) }) { Icon(Icons.Default.Restore, "Restore") }
                        IconButton({ ops.deleteForever(listOf(v)) }) { Icon(Icons.Default.DeleteForever, "Delete forever", tint = Pj.red) }
                    }
                }
            }
        }
    }
    if (confirmEmpty) AlertDialog(
        onDismissRequest = { confirmEmpty = false },
        title = { Text("Empty Recycle Bin?") },
        text = { Text("${trashed.size} video(s) will be deleted permanently.") },
        confirmButton = { TextButton({ confirmEmpty = false; ops.deleteForever(trashed) }) { Text("Delete") } },
        dismissButton = { TextButton({ confirmEmpty = false }) { Text("Cancel") } },
    )
}

// ------------------------------------------------------------------ Private Folder
object PrivateStore {
    fun dir(ctx: Context): File = File(ctx.filesDir, "private").apply { mkdirs() }

    fun list(ctx: Context): List<VideoItem> =
        (dir(ctx).listFiles() ?: emptyArray()).filter { it.isFile }.sortedBy { it.name.lowercase() }.map { f ->
            val dur = runCatching {
                val r = MediaMetadataRetriever()
                try { r.setDataSource(f.absolutePath); r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L }
                finally { r.release() }
            }.getOrDefault(0L)
            VideoItem(
                id = -(abs(f.absolutePath.hashCode()).toLong()) - 2, uri = Uri.fromFile(f), name = f.name, durationMs = dur,
                size = f.length(), dateAdded = f.lastModified() / 1000, mime = mimeFor(f.name), path = f.absolutePath,
            )
        }

    suspend fun copyIn(ctx: Context, v: VideoItem): File? = withContext(Dispatchers.IO) {
        runCatching {
            val base = v.name.substringBeforeLast('.')
            val ext = v.name.substringAfterLast('.', "mp4")
            var dest = File(dir(ctx), v.name)
            var n = 1
            while (dest.exists()) { dest = File(dir(ctx), "${base}_$n.$ext"); n++ }
            val ok = ctx.contentResolver.openInputStream(v.uri)?.use { i -> dest.outputStream().use { o -> i.copyTo(o) }; true } ?: false
            if (ok) dest else null
        }.getOrNull()
    }

    suspend fun restore(ctx: Context, f: File): Boolean = withContext(Dispatchers.IO) {
        val ok = saveToMediaStore(ctx, f.name, mimeFor(f.name), "PJ Player", true) { out -> f.inputStream().use { it.copyTo(out) } }
        if (ok) f.delete()
        ok
    }
}

@Composable
fun PinSetupDialog(onDismiss: () -> Unit, onDone: () -> Unit) {
    var pin by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    var err by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Create a PIN for Private Folder") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                PinField("PIN (4–8 digits)", pin) { pin = it }
                PinField("Repeat PIN", again) { again = it }
                err?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
            }
        },
        confirmButton = {
            TextButton({
                when {
                    pin.length < 4 -> err = "Use at least 4 digits"
                    pin != again -> err = "PINs don't match"
                    else -> { Prefs.savePin(pin); onDone() }
                }
            }) { Text("Save") }
        },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } },
    )
}

@Composable
private fun PinField(label: String, value: String, onChange: (String) -> Unit) {
    OutlinedTextField(
        value, { onChange(it.filter { c -> c.isDigit() }.take(8)) }, singleLine = true, label = { Text(label) },
        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword),
        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
fun PrivateScreen(onBack: () -> Unit) {
    var unlocked by remember { mutableStateOf(false) }
    if (unlocked) PrivateList(onBack) else PinGate(onBack) { unlocked = true }
}

@Composable
private fun PinGate(onBack: () -> Unit, onUnlocked: () -> Unit) {
    val creating = !Prefs.hasPin()
    var pin by remember { mutableStateOf("") }
    var again by remember { mutableStateOf("") }
    var err by remember { mutableStateOf<String?>(null) }
    Column(Modifier.fillMaxSize()) {
        ToolHeader("Private Folder", onBack)
        Column(Modifier.fillMaxSize().padding(32.dp), Arrangement.Center, Alignment.CenterHorizontally) {
            Icon(Icons.Default.Lock, null, tint = Pj.blue, modifier = Modifier.size(48.dp))
            Spacer(Modifier.height(12.dp))
            Text(if (creating) "Create a PIN" else "Enter your PIN", fontSize = 20.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.height(16.dp))
            PinField("PIN", pin) { pin = it }
            if (creating) { Spacer(Modifier.height(8.dp)); PinField("Repeat PIN", again) { again = it } }
            err?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 13.sp, modifier = Modifier.padding(top = 8.dp)) }
            Spacer(Modifier.height(16.dp))
            Button({
                if (creating) {
                    when {
                        pin.length < 4 -> err = "Use at least 4 digits"
                        pin != again -> err = "PINs don't match"
                        else -> { Prefs.savePin(pin); onUnlocked() }
                    }
                } else if (Prefs.checkPin(pin)) onUnlocked() else err = "Wrong PIN"
            }) { Text("Continue") }
            Text(
                "Videos moved here are removed from your gallery and stored inside PJ Player. They are lost if you uninstall the app or clear its data.",
                fontSize = 12.sp, color = Pj.dim, modifier = Modifier.padding(top = 24.dp),
            )
        }
    }
}

@Composable
private fun PrivateList(onBack: () -> Unit) {
    val ctx = LocalContext.current
    var tick by remember { mutableIntStateOf(0) }
    var list by remember { mutableStateOf<List<VideoItem>>(emptyList()) }
    var busy by remember { mutableStateOf(false) }
    var deleteTarget by remember { mutableStateOf<VideoItem?>(null) }
    val scope = rememberCoroutineScope()
    LaunchedEffect(tick) { list = withContext(Dispatchers.IO) { PrivateStore.list(ctx) } }

    Column(Modifier.fillMaxSize()) {
        ToolHeader("Private Folder", onBack)
        if (busy) LinearProgressIndicator(Modifier.fillMaxWidth())
        if (list.isEmpty()) Note("No private videos yet. Use ⋮ → Move to Private Folder on any video.")
        else LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
            items(list, key = { it.id }) { v ->
                var menu by remember { mutableStateOf(false) }
                Row(
                    Modifier.fillMaxWidth().clickable { playVideo(ctx, list, v) }.padding(start = 16.dp, top = 8.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    VideoThumb(v, Modifier.width(140.dp).height(80.dp).clip(RoundedCornerShape(10.dp)))
                    Column(Modifier.weight(1f).padding(horizontal = 14.dp)) {
                        Text(v.name, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(fmtSize(v.size), fontSize = 12.sp, color = Pj.dim)
                    }
                    Box {
                        IconButton({ menu = true }) { Icon(Icons.Default.MoreVert, "More") }
                        DropdownMenu(menu, { menu = false }) {
                            DropdownMenuItem(text = { Text("Play") }, onClick = { menu = false; playVideo(ctx, list, v) })
                            DropdownMenuItem(text = { Text("Move back to gallery") }, onClick = {
                                menu = false; busy = true
                                scope.launch {
                                    val ok = PrivateStore.restore(ctx, File(v.path))
                                    busy = false; tick++
                                    Toast.makeText(ctx, if (ok) "Moved to Movies/PJ Player" else "Couldn't restore", Toast.LENGTH_SHORT).show()
                                }
                            })
                            DropdownMenuItem(text = { Text("Delete permanently") }, onClick = { menu = false; deleteTarget = v })
                        }
                    }
                }
            }
        }
    }
    deleteTarget?.let { v ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("Delete permanently?") }, text = { Text(v.name) },
            confirmButton = { TextButton({ File(v.path).delete(); deleteTarget = null; tick++ }) { Text("Delete") } },
            dismissButton = { TextButton({ deleteTarget = null }) { Text("Cancel") } },
        )
    }
}

// ------------------------------------------------------------------ Media Manager
@Composable
fun MediaManagerScreen(folders: List<VideoFolder>, ops: MediaOps, onBack: () -> Unit, openRecycle: () -> Unit) {
    val ctx = LocalContext.current
    val sf = remember { StatFs(Environment.getExternalStorageDirectory().path) }
    val total = sf.totalBytes; val free = sf.availableBytes
    val all = remember(folders) { folders.flatMap { it.videos } }
    val videoBytes = all.sumOf { it.size }
    val byFolder = remember(folders) { folders.map { it to it.videos.sumOf { v -> v.size } }.sortedByDescending { it.second }.take(8) }
    val biggest = remember(all) { all.sortedByDescending { it.size }.take(15) }

    Column(Modifier.fillMaxSize()) {
        ToolHeader("Media Manager", onBack)
        LazyColumn(contentPadding = PaddingValues(16.dp, 0.dp, 16.dp, 24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            item {
                SectionCard {
                    Text("Storage", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                    Spacer(Modifier.height(8.dp))
                    LinearProgressIndicator(progress = { if (total > 0) (total - free).toFloat() / total else 0f }, modifier = Modifier.fillMaxWidth(), color = Pj.blue)
                    Text("${fmtSize(total - free)} used of ${fmtSize(total)}  •  ${fmtSize(free)} free", fontSize = 13.sp, color = Pj.dim, modifier = Modifier.padding(top = 6.dp))
                    Text("${all.size} videos use ${fmtSize(videoBytes)}", fontSize = 13.sp, color = Pj.dim)
                }
            }
            item {
                SectionCard {
                    Text("Biggest folders", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                    val max = byFolder.firstOrNull()?.second?.coerceAtLeast(1L) ?: 1L
                    byFolder.forEach { (f, bytes) ->
                        Column(Modifier.padding(top = 10.dp)) {
                            Row { Text(f.name, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis); Text(fmtSize(bytes), color = Pj.dim, fontSize = 13.sp) }
                            LinearProgressIndicator(progress = { bytes.toFloat() / max }, modifier = Modifier.fillMaxWidth().padding(top = 4.dp), color = Pj.blue)
                        }
                    }
                }
            }
            item { Text("Biggest videos", fontWeight = FontWeight.Bold, fontSize = 18.sp) }
            items(biggest, key = { it.id }) { v ->
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    VideoThumb(v, Modifier.width(110.dp).height(62.dp).clip(RoundedCornerShape(8.dp)))
                    Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                        Text(v.name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(fmtSize(v.size), fontSize = 12.sp, color = Pj.dim)
                    }
                    IconButton({ ops.trash(listOf(v), true) }) { Icon(Icons.Default.Delete, "Delete", tint = Pj.red) }
                }
            }
            item { SectionCard { TextButton(openRecycle) { Text("Open Recycle Bin") } } }
        }
    }
}

// ------------------------------------------------------------------ Local Network (stream from LAN / web)
@Composable
fun NetworkScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    var url by remember { mutableStateOf("") }
    val recents = remember { mutableStateListOf<String>().apply { addAll(Prefs.recentUrls()) } }
    val scope = rememberCoroutineScope()
    var finding by remember { mutableStateOf(false) }
    fun go(u: String) {
        if (finding) return
        val t = u.trim()
        if (!Regex("^(https?|rtsp)://.+").matches(t)) {
            Toast.makeText(ctx, "Enter a full address starting with http://, https:// or rtsp://", Toast.LENGTH_SHORT).show(); return
        }
        Prefs.addRecentUrl(t)
        recents.clear(); recents.addAll(Prefs.recentUrls())
        finding = true
        scope.launch {
            try {
                val f = WebMedia.resolve(ctx, t)
                val item = VideoItem(-1, Uri.parse(f.stream), f.title, 0, 0, 0)
                playVideo(ctx, listOf(item), item)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Toast.makeText(ctx, "No playable video found on this page", Toast.LENGTH_LONG).show()
            } finally { finding = false }
        }
    }
    Column(Modifier.fillMaxSize()) {
        ToolHeader("Local Network", onBack)
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Text(
                "Play from any address on your network or the web: a media server on your Wi-Fi " +
                    "(e.g. http://192.168.1.10:8096/video.mkv), HLS, DASH or RTSP. Web page links (including YouTube) work on many sites; DRM-protected services don't.",
                fontSize = 13.sp, color = Pj.dim,
            )
            OutlinedTextField(url, { url = it }, singleLine = true, label = { Text("Stream address") }, modifier = Modifier.fillMaxWidth())
            Button({ go(url) }, Modifier.fillMaxWidth()) { Icon(Icons.Default.PlayArrow, null); Spacer(Modifier.width(8.dp)); Text(if (finding) "Finding video…" else "Play") }
            if (finding) LinearProgressIndicator(Modifier.fillMaxWidth())
            if (recents.isNotEmpty()) Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("Recent", fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                TextButton({ Prefs.removeRecentUrl(null); recents.clear() }) { Text("Clear all") }
            }
            recents.toList().forEach { r ->
                Row(Modifier.fillMaxWidth().clickable { go(r) }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Icon(Icons.Default.History, null, tint = Pj.dim)
                    Text(r, Modifier.weight(1f).padding(start = 12.dp), maxLines = 1, overflow = TextOverflow.Ellipsis)
                    IconButton({ Prefs.removeRecentUrl(r); recents.remove(r) }) { Icon(Icons.Default.Delete, "Delete", tint = Pj.dim) }
                }
            }
        }
    }
}

// ------------------------------------------------------------------ File Transfer (Wi-Fi web server)
class TransferServer(private val ctx: Context, port: Int, private val code: String) : NanoHTTPD(port) {
    private fun text(status: NanoHTTPD.Response.IStatus, s: String): NanoHTTPD.Response =
        NanoHTTPD.newFixedLengthResponse(status, "text/plain", s)

    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("'", "&#39;")

    override fun serve(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val k = session.parameters["k"]?.firstOrNull()
        if (k != code) return text(NanoHTTPD.Response.Status.FORBIDDEN, "Open the exact address shown in PJ Player (it contains the access code).")
        val path = session.uri
        return try {
            when {
                path.startsWith("/dl/") -> download(path.removePrefix("/dl/").toLongOrNull())
                path == "/upload" && session.method == NanoHTTPD.Method.POST -> upload(session)
                else -> page()
            }
        } catch (t: Throwable) {
            text(NanoHTTPD.Response.Status.INTERNAL_ERROR, "Error: ${t.message}")
        }
    }

    private fun page(msg: String = ""): NanoHTTPD.Response {
        val vids = VideoRepository.load(ctx).flatMap { it.videos }.take(1000)
        val sb = StringBuilder(
            "<!doctype html><meta name=viewport content='width=device-width,initial-scale=1'><title>PJ Player</title>" +
                "<body style='font-family:sans-serif;background:#111;color:#eee;max-width:720px;margin:auto;padding:16px'>" +
                "<h2>PJ Player — File Transfer</h2>"
        )
        if (msg.isNotEmpty()) sb.append("<p style='color:#6AA6FF'>${esc(msg)}</p>")
        sb.append(
            "<form method=post action='/upload?k=$code' enctype='multipart/form-data'><p>Send a video to the phone:</p>" +
                "<input type=file name=file accept='video/*,audio/*'> <button>Upload</button></form><h3>Videos on the phone</h3>"
        )
        vids.forEach {
            sb.append("<p><a style='color:#6AA6FF' href='/dl/${it.id}?k=$code'>${esc(it.name)}</a> <small>${fmtSize(it.size)}</small></p>")
        }
        return NanoHTTPD.newFixedLengthResponse(NanoHTTPD.Response.Status.OK, "text/html", sb.toString())
    }

    private fun download(id: Long?): NanoHTTPD.Response {
        if (id == null) return text(NanoHTTPD.Response.Status.NOT_FOUND, "Not found")
        val v = VideoRepository.load(ctx).flatMap { it.videos }.firstOrNull { it.id == id }
            ?: return text(NanoHTTPD.Response.Status.NOT_FOUND, "Not found")
        val stream = ctx.contentResolver.openInputStream(v.uri) ?: return text(NanoHTTPD.Response.Status.NOT_FOUND, "Not found")
        val r = NanoHTTPD.newFixedLengthResponse(
            NanoHTTPD.Response.Status.OK, v.mime.ifEmpty { "application/octet-stream" }, stream, v.size,
        )
        r.addHeader("Content-Disposition", "attachment; filename=\"${v.name.replace("\"", "")}\"")
        return r
    }

    private fun upload(session: NanoHTTPD.IHTTPSession): NanoHTTPD.Response {
        val tmp = HashMap<String, String>()
        session.parseBody(tmp)
        val src = tmp["file"] ?: return page("No file received")
        val name = (session.parameters["file"]?.firstOrNull() ?: "upload.mp4")
            .substringAfterLast('/').substringAfterLast('\\').replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val f = File(src)
        val isVideo = !mimeFor(name).startsWith("image")
        val ok = saveToMediaStore(ctx, name, mimeFor(name), "PJ Transfer", isVideo) { out -> f.inputStream().use { it.copyTo(out) } }
        f.delete()
        return page(if (ok) "Uploaded: $name  (saved in Movies/PJ Transfer)" else "Couldn't save $name")
    }
}

private fun localIp(): String? = runCatching {
    NetworkInterface.getNetworkInterfaces().toList().flatMap { it.inetAddresses.toList() }
        .firstOrNull { it is Inet4Address && !it.isLoopbackAddress && it.isSiteLocalAddress }?.hostAddress
}.getOrNull()

@Composable
fun TransferScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val holder = remember { arrayOfNulls<TransferServer>(1) }
    val code = remember { (1000 + SecureRandom().nextInt(9000)).toString() }
    var address by remember { mutableStateOf<String?>(null) }
    DisposableEffect(Unit) { onDispose { holder[0]?.stop(); holder[0] = null } }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
        ToolHeader("File Transfer", onBack)
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
            Text(
                "Send videos between this phone and a computer or another phone on the same Wi-Fi. " +
                    "Start the server, then open the address in any browser. The transfer is not encrypted — use trusted networks only.",
                fontSize = 13.sp, color = Pj.dim,
            )
            if (address == null) {
                Button({
                    val ip = localIp()
                    if (ip == null) { Toast.makeText(ctx, "Connect to Wi-Fi first", Toast.LENGTH_SHORT).show() }
                    else runCatching {
                        val s = TransferServer(ctx.applicationContext, 8080, code)
                        s.start(NanoHTTPD.SOCKET_READ_TIMEOUT, false)
                        holder[0] = s
                        address = "http://$ip:8080/?k=$code"
                    }.onFailure { Toast.makeText(ctx, "Couldn't start: ${it.message}", Toast.LENGTH_LONG).show() }
                }, Modifier.fillMaxWidth()) { Icon(Icons.Default.Wifi, null); Spacer(Modifier.width(8.dp)); Text("Start server") }
            } else {
                SectionCard {
                    Text("Server running", fontWeight = FontWeight.Bold, color = Color(0xFF66BB6A))
                    Text(address!!, fontSize = 18.sp, color = Pj.blue, modifier = Modifier.padding(vertical = 10.dp))
                    Text("Access code: $code (already part of the address)", fontSize = 12.sp, color = Pj.dim)
                    Row {
                        TextButton({
                            (ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager).setPrimaryClip(ClipData.newPlainText("PJ Player", address))
                            Toast.makeText(ctx, "Copied", Toast.LENGTH_SHORT).show()
                        }) { Icon(Icons.Default.ContentCopy, null); Spacer(Modifier.width(6.dp)); Text("Copy") }
                        TextButton({ holder[0]?.stop(); holder[0] = null; address = null }) { Text("Stop") }
                    }
                }
                Text("Uploads are saved to Movies/PJ Transfer. The server stops when you leave this screen.", fontSize = 12.sp, color = Pj.dim)
            }
        }
    }
}

// ------------------------------------------------------------------ Status Saver (WhatsApp statuses via folder access)
private val StatusCache = LruCache<String, Bitmap>(60)

private fun isStatusVideo(f: DocumentFile) = f.name?.endsWith(".mp4", true) == true

@Composable
private fun StatusThumb(f: DocumentFile, modifier: Modifier) {
    val ctx = LocalContext.current
    val key = f.uri.toString()
    var bmp by remember(key) { mutableStateOf(StatusCache.get(key)) }
    val video = isStatusVideo(f)
    LaunchedEffect(key) {
        if (bmp == null) {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    if (video) {
                        val r = MediaMetadataRetriever()
                        try { r.setDataSource(ctx, f.uri); r.getFrameAtTime(500_000) } finally { r.release() }
                    } else {
                        val o = BitmapFactory.Options().apply { inSampleSize = 4 }
                        ctx.contentResolver.openInputStream(f.uri)?.use { BitmapFactory.decodeStream(it, null, o) }
                    }
                }.getOrNull()
            }
            if (loaded != null) { StatusCache.put(key, loaded); bmp = loaded }
        }
    }
    Box(modifier.background(Color(0xFF1E232B))) {
        bmp?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        if (video) Icon(Icons.Default.PlayCircle, null, tint = Color.White.copy(alpha = 0.85f), modifier = Modifier.align(Alignment.Center).size(36.dp))
    }
}

@Composable
fun StatusScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    var tree by remember { mutableStateOf(Prefs.statusTree) }
    var files by remember { mutableStateOf<List<DocumentFile>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var viewer by remember { mutableStateOf<DocumentFile?>(null) }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if (uri != null) {
            runCatching { ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            Prefs.statusTree = uri.toString(); tree = uri.toString()
        }
    }
    val hint = remember {
        DocumentsContract.buildDocumentUri("com.android.externalstorage.documents", "primary:Android/media/com.whatsapp/WhatsApp/Media/.Statuses")
    }
    LaunchedEffect(tree) {
        if (tree.isEmpty()) return@LaunchedEffect
        loading = true
        files = withContext(Dispatchers.IO) {
            (DocumentFile.fromTreeUri(ctx, Uri.parse(tree))?.listFiles() ?: emptyArray()).filter { f ->
                val n = f.name?.lowercase() ?: ""
                n.endsWith(".mp4") || n.endsWith(".jpg") || n.endsWith(".jpeg") || n.endsWith(".png") || n.endsWith(".gif")
            }.sortedByDescending { it.lastModified() }
        }
        loading = false
    }

    Column(Modifier.fillMaxSize()) {
        ToolHeader("Status Saver", onBack) {
            if (tree.isNotEmpty()) IconButton({ picker.launch(hint) }) { Icon(Icons.Default.FolderOpen, "Change folder") }
        }
        when {
            tree.isEmpty() -> Column(Modifier.fillMaxSize().padding(32.dp), Arrangement.Center, Alignment.CenterHorizontally) {
                Text(
                    "Open a WhatsApp status first, then choose its “.Statuses” folder once so PJ Player can read it " +
                        "(WhatsApp: Android/media/com.whatsapp/WhatsApp/Media/.Statuses). Tap “Use this folder” in the picker.",
                    color = Pj.dim, fontSize = 14.sp,
                )
                Spacer(Modifier.height(16.dp))
                Button({ picker.launch(hint) }) { Text("Choose folder") }
            }
            loading -> Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator(color = Pj.blue) }
            files.isEmpty() -> Note("No statuses found. View some statuses in WhatsApp and come back.")
            else -> LazyVerticalGrid(GridCells.Fixed(3), contentPadding = PaddingValues(8.dp, 0.dp, 8.dp, 24.dp)) {
                gridItems(files, key = { it.uri.toString() }) { f ->
                    Box(Modifier.padding(4.dp).aspectRatio(1f).clip(RoundedCornerShape(10.dp)).clickable {
                        if (isStatusVideo(f)) {
                            val item = VideoItem(-1, f.uri, f.name ?: "status.mp4", 0, 0, 0)
                            playVideo(ctx, listOf(item), item)
                        } else viewer = f
                    }) {
                        StatusThumb(f, Modifier.fillMaxSize())
                        IconButton(
                            {
                                val name = f.name ?: "status"
                                val ok = saveToMediaStore(ctx, name, mimeFor(name), "PJ Status", isStatusVideo(f)) { out ->
                                    ctx.contentResolver.openInputStream(f.uri)?.use { it.copyTo(out) }
                                }
                                Toast.makeText(ctx, if (ok) "Saved to ${if (isStatusVideo(f)) "Movies" else "Pictures"}/PJ Status" else "Couldn't save", Toast.LENGTH_SHORT).show()
                            },
                            Modifier.align(Alignment.BottomEnd),
                        ) { Icon(Icons.Default.Download, "Save", tint = Color.White) }
                    }
                }
            }
        }
    }
    viewer?.let { f ->
        var bmp by remember(f.uri) { mutableStateOf<Bitmap?>(null) }
        LaunchedEffect(f.uri) {
            bmp = withContext(Dispatchers.IO) {
                runCatching {
                    val o = BitmapFactory.Options().apply { inSampleSize = 2 }
                    ctx.contentResolver.openInputStream(f.uri)?.use { BitmapFactory.decodeStream(it, null, o) }
                }.getOrNull()
            }
        }
        AlertDialog(
            onDismissRequest = { viewer = null },
            text = { bmp?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxWidth(), contentScale = ContentScale.Fit) } ?: CircularProgressIndicator() },
            confirmButton = { TextButton({ viewer = null }) { Text("Close") } },
        )
    }
}
