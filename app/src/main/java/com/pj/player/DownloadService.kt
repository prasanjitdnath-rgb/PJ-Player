package com.pj.player

import android.app.*
import android.content.*
import android.media.MediaScannerConnection
import android.os.*
import android.provider.MediaStore
import android.widget.Toast
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.*
import java.io.File

/** Downloads web videos in the background into Download/PJ Player. */
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val nm by lazy { getSystemService(NotificationManager::class.java) }
    @Volatile private var active = 0
    private val cancelled = HashSet<Int>()

    override fun onBind(i: Intent?): IBinder? = null

    private fun note(id: Int, title: String, text: String, progress: Int? = null): Notification {
        val b = Notification.Builder(this, "dl").setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title).setContentText(text).setOnlyAlertOnce(true)
        if (progress != null) {
            val stop = PendingIntent.getService(this, id, Intent(this, DownloadService::class.java).putExtra("cancel", id), PendingIntent.FLAG_IMMUTABLE)
            b.setProgress(100, progress, progress <= 0).setOngoing(true)
                .addAction(Notification.Action.Builder(null, "Cancel", stop).build())
        }
        return b.build()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val cancel = intent?.getIntExtra("cancel", 0) ?: 0
        if (cancel != 0) {
            cancelled.add(cancel); YoutubeDL.getInstance().destroyProcessById("dl$cancel")
            if (active == 0) stopSelf()
            return START_NOT_STICKY
        }
        val url = intent?.getStringExtra("url") ?: return START_NOT_STICKY
        val title = intent.getStringExtra("title") ?: "Video"
        val referer = intent.getStringExtra("referer")
        val audio = intent.getBooleanExtra("audio", false)
        val artist = intent.getStringExtra("artist").orEmpty()
        val trackId = intent.getLongExtra("trackId", 0)
        val headers = intent.getStringArrayExtra("headers") ?: emptyArray()
        val id = (System.currentTimeMillis() % 1_000_000).toInt() + 1
        nm.createNotificationChannel(NotificationChannel("dl", "Downloads", NotificationManager.IMPORTANCE_LOW))
        startForeground(id, note(id, title, "Starting…", 0))
        active++
        scope.launch {
            val dir = File(cacheDir, "dl/$id").apply { mkdirs() }
            val result = runCatching {
                WebMedia.init(this@DownloadService)
                val name = title.replace(Regex("[\\\\/:*?\"<>|%\\n]"), " ").trim().take(80).ifEmpty { "video" }
                var last = 0L
                fun attempt(fast: Boolean) {
                    val req = YoutubeDLRequest(url).addOption("--no-playlist")
                    if (audio) req.addOption("-f", "bestaudio[ext=m4a]/bestaudio/best").addOption("-x").addOption("--audio-format", "m4a")
                    else req.addOption("-f", "bv*[height<=1080][ext=mp4]+ba[ext=m4a]/b[height<=1080]/b")
                        .addOption("--merge-output-format", "mp4")
                    req.addOption("-o", dir.absolutePath + "/" + name + ".%(ext)s")
                    if (referer != null) req.addOption("--referer", referer)
                    headers.forEach { req.addOption("--add-header", it) }
                    if (fast) {   // split into parts and fetch them in parallel
                        req.addOption("--downloader", "http:libaria2c.so")
                            .addOption("--external-downloader-args", "aria2c:\"--summary-interval=1 -x 16 -s 16 -k 1M\"")
                            .addOption("-N", "8")
                    }
                    YoutubeDL.getInstance().execute(req, "dl$id") { p, _, _ ->
                        if (System.currentTimeMillis() - last > 700) {
                            last = System.currentTimeMillis()
                            nm.notify(id, note(id, title, "${p.toInt().coerceAtLeast(0)}%", p.toInt()))
                        }
                    }
                }
                try { attempt(true) } catch (e: Exception) {
                    if (id in cancelled) throw e
                    attempt(false)   // some servers refuse multiple connections
                }
                val file = dir.listFiles()?.maxByOrNull { it.length() } ?: error("Nothing was downloaded")
                if (audio) {   // write title, artist and cover art into the m4a before saving it
                    MusicTags.init(this@DownloadService)
                    val art = MusicTags.artFile(trackId)?.readBytes()
                    TagWriter.write(this@DownloadService, android.net.Uri.fromFile(file), MusicTags.Tag(title, artist, "", "", ""), art)
                }
                save(file, audio)
            }
            dir.deleteRecursively()
            active--
            stopForeground(STOP_FOREGROUND_REMOVE)
            if (id !in cancelled) nm.notify(id + 2_000_000, note(id, title,
                if (result.isSuccess) "Saved in ${if (audio) "Music" else "Download"}/PJ Player" else "Download failed: ${result.exceptionOrNull()?.message?.takeLast(120)}"))
            if (active == 0) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun save(f: File, audio: Boolean) {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, f.name)
                put(MediaStore.Downloads.RELATIVE_PATH, if (audio) "Music/PJ Player" else "Download/PJ Player")
            }
            val uri = contentResolver.insert(if (audio) MediaStore.Audio.Media.EXTERNAL_CONTENT_URI else MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("Can't save the file")
            contentResolver.openOutputStream(uri)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
        } else {
            val out = File(Environment.getExternalStoragePublicDirectory(if (audio) Environment.DIRECTORY_MUSIC else Environment.DIRECTORY_DOWNLOADS), "PJ Player/${f.name}")
            f.copyTo(out, overwrite = true)
            MediaScannerConnection.scanFile(this, arrayOf(out.path), null, null)
        }
    }

    override fun onDestroy() { scope.cancel() }

    companion object {
        fun start(ctx: Context, stream: String, title: String, audio: Boolean = false, artist: String = "", trackId: Long = 0) {
            if (Build.VERSION.SDK_INT < 29 && ctx.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                (ctx as? Activity)?.requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 7)
                Toast.makeText(ctx, "Allow storage, then tap Download again", Toast.LENGTH_LONG).show(); return
            }
            val page = WebMedia.pageFor(stream)
            // download what is actually playing; YouTube stream links are throttled, so use its page there
            val youtube = android.net.Uri.parse(stream).host.orEmpty().let { it.endsWith("googlevideo.com") || it.endsWith("youtube.com") || it == "youtu.be" }
            val headers = WebMedia.headersFor(stream)
            val i = Intent(ctx, DownloadService::class.java)
                .putExtra("url", if (youtube) page else stream)
                .putExtra("title", android.text.Html.fromHtml(title, 0).toString())
            if (!youtube) {
                i.putExtra("headers", headers.filterKeys { !it.equals("Referer", true) }.map { "${it.key}:${it.value}" }.toTypedArray())
                i.putExtra("referer", headers["Referer"] ?: page.takeIf { it != stream })
            }
            ctx.startForegroundService(i.putExtra("audio", audio).putExtra("artist", artist).putExtra("trackId", trackId))
            Toast.makeText(ctx, "Downloading in background", Toast.LENGTH_SHORT).show()
        }
    }
}
