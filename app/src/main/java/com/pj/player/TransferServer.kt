package com.pj.player

import android.Manifest
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.Settings
import android.util.Size
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import fi.iki.elonen.NanoHTTPD
import java.io.ByteArrayOutputStream
import java.io.File

/** Buttons for the two optional permissions the web page needs. */
@Composable
fun TransferAccess() {
    val ctx = LocalContext.current
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { }
    if (Build.VERSION.SDK_INT >= 33 && ctx.checkSelfPermission(Manifest.permission.READ_MEDIA_IMAGES) != PackageManager.PERMISSION_GRANTED)
        TextButton({ ask.launch(Manifest.permission.READ_MEDIA_IMAGES) }) { Text("Allow photos") }
    if (Build.VERSION.SDK_INT >= 30 && !Environment.isExternalStorageManager())
        TextButton({
            runCatching { ctx.startActivity(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, Uri.parse("package:" + ctx.packageName))) }
        }) { Text("Allow documents (All files access)") }
}

private class Item(val key: String, val name: String, val size: Long, val date: Long, val mime: String, val uri: Uri? = null, val file: File? = null)

class TransferServer(private val ctx: Context, port: Int, private val code: String) : NanoHTTPD(port) {
    private val docTypes = setOf("pdf", "doc", "docx", "xls", "xlsx", "ppt", "pptx", "txt", "csv", "zip", "rar", "apk", "epub")
    @Volatile private var items = mapOf<String, Item>()

    private fun text(s: String, status: Response.Status = Response.Status.OK) = newFixedLengthResponse(status, "text/plain", s)
    private fun esc(s: String) = s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("'", "&#39;").replace("\"", "&quot;")

    override fun serve(session: IHTTPSession): Response {
        if (session.parameters["k"]?.firstOrNull() != code)
            return text("Open the exact address shown in PJ Player (it contains the access code).", Response.Status.FORBIDDEN)
        val path = session.uri
        return try {
            when {
                path.startsWith("/dl/") -> items[path.removePrefix("/dl/")]?.let(::download) ?: text("Not found", Response.Status.NOT_FOUND)
                path.startsWith("/th/") -> items[path.removePrefix("/th/")]?.let(::thumb) ?: text("No preview", Response.Status.NOT_FOUND)
                path == "/upload" && session.method == Method.POST -> upload(session)
                else -> page()
            }
        } catch (t: Throwable) {
            text("Error: ${t.message}", Response.Status.INTERNAL_ERROR)
        }
    }

    private fun videos() = VideoRepository.load(ctx).flatMap { it.videos }
        .map { Item("v${it.id}", it.name, it.size, it.dateAdded, it.mime, uri = it.uri) }.sortedByDescending { it.date }

    private fun photos(): List<Item> = runCatching {
        val base = MediaStore.Images.Media.EXTERNAL_CONTENT_URI
        val cols = arrayOf("_id", "_display_name", "_size", "date_added", "mime_type")
        ctx.contentResolver.query(base, cols, null, null, "date_added DESC")?.use { c ->
            buildList {
                while (c.moveToNext()) add(Item("p${c.getLong(0)}", c.getString(1) ?: "photo.jpg", c.getLong(2), c.getLong(3),
                    c.getString(4) ?: "image/jpeg", uri = ContentUris.withAppendedId(base, c.getLong(0))))
            }
        }.orEmpty()
    }.getOrDefault(emptyList())

    private fun documents(): List<Item> = runCatching {
        Environment.getExternalStorageDirectory().walkTopDown()
            .onEnter { !it.name.startsWith(".") && it.name != "Android" }
            .filter { it.isFile && it.extension.lowercase() in docTypes }
            .map { Item("d${it.path.hashCode()}", it.name, it.length(), it.lastModified() / 1000, "application/octet-stream", file = it) }
            .toList().sortedByDescending { it.date }
    }.getOrDefault(emptyList())

    private fun download(i: Item): Response {
        val stream = i.file?.inputStream() ?: ctx.contentResolver.openInputStream(i.uri!!) ?: return text("Not found", Response.Status.NOT_FOUND)
        val r = newFixedLengthResponse(Response.Status.OK, i.mime.ifEmpty { "application/octet-stream" }, stream, i.size)
        r.addHeader("Content-Disposition", "attachment; filename=\"${i.name.replace("\"", "")}\"")
        return r
    }

    private fun thumb(i: Item): Response {
        val bmp: Bitmap? = runCatching {
            when {
                i.file != null && i.file.extension.equals("pdf", true) ->
                    PdfRenderer(ParcelFileDescriptor.open(i.file, ParcelFileDescriptor.MODE_READ_ONLY)).use { pdf ->
                        pdf.openPage(0).use { page ->
                            val b = Bitmap.createBitmap(300, 300 * page.height / page.width, Bitmap.Config.ARGB_8888)
                            b.eraseColor(-1)
                            page.render(b, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            b
                        }
                    }
                i.uri == null -> null
                Build.VERSION.SDK_INT >= 29 -> ctx.contentResolver.loadThumbnail(i.uri, Size(320, 320), null)
                i.key.startsWith("v") -> @Suppress("DEPRECATION") MediaStore.Video.Thumbnails.getThumbnail(ctx.contentResolver, ContentUris.parseId(i.uri), MediaStore.Video.Thumbnails.MINI_KIND, null)
                else -> @Suppress("DEPRECATION") MediaStore.Images.Thumbnails.getThumbnail(ctx.contentResolver, ContentUris.parseId(i.uri), MediaStore.Images.Thumbnails.MINI_KIND, null)
            }
        }.getOrNull()
        if (bmp == null) return text("No preview", Response.Status.NOT_FOUND)
        val bytes = ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 80, it) }.toByteArray()
        return newFixedLengthResponse(Response.Status.OK, "image/jpeg", bytes.inputStream(), bytes.size.toLong())
            .apply { addHeader("Cache-Control", "max-age=3600") }
    }

    private fun icon(d: String) = "<svg viewBox='0 0 24 24'><path d='$d'/></svg>"

    private fun page(msg: String = ""): Response {
        val tabs = listOf(
            Triple("Videos", videos(), "M8 5v14l11-7z"),
            Triple("Photos", photos(), "M21 19V5a2 2 0 0 0-2-2H5a2 2 0 0 0-2 2v14a2 2 0 0 0 2 2h14a2 2 0 0 0 2-2zM8.5 13.5l2.5 3 3.5-4.5 4.5 6H5z"),
            Triple("Documents", documents(), "M6 2a2 2 0 0 0-2 2v16a2 2 0 0 0 2 2h12a2 2 0 0 0 2-2V8l-6-6zm7 7V3.5L18.5 9z"),
        )
        items = tabs.flatMap { it.second }.associateBy { it.key }
        val down = icon("M19 9h-4V3H9v6H5l7 7zM5 18v2h14v-2z")
        val s = StringBuilder("""<!doctype html><html><head><meta charset=utf-8><meta name=viewport content='width=device-width,initial-scale=1'><title>PJ Player · File Transfer</title><style>
*{box-sizing:border-box}body{margin:0;background:#0d0b1a;color:#eee;font-family:system-ui,sans-serif}
main{max-width:960px;margin:auto;padding:16px}svg{width:22px;height:22px;fill:currentColor}
h1{font-size:20px;margin:4px 0 16px}h1 span{color:#825ef7}
form{background:#171330;border:1px dashed #4b3f8a;border-radius:16px;padding:16px;display:flex;flex-wrap:wrap;gap:10px;align-items:center}
input{flex:1;min-width:0;color:#aaa}button{border:0;background:#825ef7;color:#fff;border-radius:999px;padding:10px 18px;font-weight:600;display:flex;gap:8px;align-items:center}
nav{display:flex;gap:8px;position:sticky;top:0;background:#0d0b1a;padding:12px 0}
nav button{flex:1;justify-content:center;background:#171330;color:#aaa;padding:10px 6px;font-size:13px}nav button.on{background:#825ef7;color:#fff}
section{display:none;grid-template-columns:repeat(auto-fill,minmax(150px,1fr));gap:12px}section.on{display:grid}
.c{background:#171330;border-radius:14px;overflow:hidden}.t{aspect-ratio:4/3;background:#231d45;position:relative;display:grid;place-items:center;color:#825ef7}
.t svg{width:44px;height:44px}.t img{position:absolute;inset:0;width:100%;height:100%;object-fit:cover}
.e{position:absolute;left:8px;top:8px;background:#000a;color:#fff;border-radius:6px;padding:2px 6px;font-size:10px;font-weight:700}
.i{display:flex;gap:8px;align-items:center;padding:10px}.n{flex:1;min-width:0;font-size:12px;white-space:nowrap;overflow:hidden;text-overflow:ellipsis}
.n small{display:block;color:#999;margin-top:2px}a{color:#a992ff}
</style></head><body><main><h1><span>PJ Player</span> File Transfer</h1>""")
        if (msg.isNotEmpty()) s.append("<p style='color:#7ee0a1'>${esc(msg)}</p>")
        s.append("<form method=post action='/upload?k=$code' enctype='multipart/form-data'><input type=file name=file required><button>${icon("M9 16h6v-6h4l-7-7-7 7h4zM5 18h14v2H5z")}Send to phone</button></form><nav>")
        tabs.forEachIndexed { n, t -> s.append("<button type=button class='${if (n == 0) "on" else ""}' onclick='show($n)'>${icon(t.third)}${t.first} ${t.second.size}</button>") }
        s.append("</nav>")
        tabs.forEachIndexed { n, t ->
            s.append("<section class='${if (n == 0) "on" else ""}'>")
            if (t.second.isEmpty()) s.append("<p>Nothing here. Check the permission buttons in PJ Player.</p>")
            t.second.forEach { i ->
                val ext = i.name.substringAfterLast('.', "").uppercase()
                s.append("<div class=c><div class=t>${icon(t.third)}")
                if (n < 2 || ext == "PDF") s.append("<img loading=lazy src='/th/${i.key}?k=$code' alt='' onerror='this.remove()'>")
                s.append("<b class=e>${esc(ext)}</b></div><div class=i><div class=n title='${esc(i.name)}'>${esc(i.name)}<small>${fmtSize(i.size)}</small></div>")
                s.append("<a href='/dl/${i.key}?k=$code' aria-label=Download>$down</a></div></div>")
            }
            s.append("</section>")
        }
        s.append("<script>function show(n){for(const q of ['nav button','section'])document.querySelectorAll(q).forEach((e,i)=>e.classList.toggle('on',i==n))}</script></main></body></html>")
        return newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", s.toString())
    }

    private fun upload(session: IHTTPSession): Response {
        val tmp = HashMap<String, String>()
        session.parseBody(tmp)
        val src = tmp["file"] ?: return page("No file received")
        val name = (session.parameters["file"]?.firstOrNull() ?: "upload.bin")
            .substringAfterLast('/').substringAfterLast('\\').replace(Regex("[\\\\/:*?\"<>|]"), "_")
        val f = File(src)
        val ext = name.substringAfterLast('.', "").lowercase()
        val ok = when {
            ext in setOf("jpg", "jpeg", "png", "gif", "webp", "heic") -> saveToMediaStore(ctx, name, android.webkit.MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext) ?: "image/jpeg", "PJ Transfer", false) { out -> f.inputStream().use { it.copyTo(out) } }
            ext in setOf("mp4", "mkv", "webm", "mov", "avi", "3gp", "ts") -> saveToMediaStore(ctx, name, mimeFor(name), "PJ Transfer", true) { out -> f.inputStream().use { it.copyTo(out) } }
            else -> saveDocument(name, f)
        }
        f.delete()
        return page(if (ok) "Uploaded: $name" else "Couldn't save $name")
    }

    private fun saveDocument(name: String, f: File): Boolean = runCatching {
        if (Build.VERSION.SDK_INT >= 29) {
            val v = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.RELATIVE_PATH, "Download/PJ Transfer")
            }
            val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v)!!
            ctx.contentResolver.openOutputStream(uri)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
        } else {
            f.copyTo(File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "PJ Transfer/$name"), overwrite = true)
        }
    }.isSuccess
}
