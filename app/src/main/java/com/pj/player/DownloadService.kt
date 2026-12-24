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
        val id = (System.currentTimeMillis() % 1_000_000).toInt() + 1
        nm.createNotificationChannel(NotificationChannel("dl", "Downloads", NotificationManager.IMPORTANCE_LOW))
        startForeground(id, note(id, title, "Starting…", 0))
        active++
        scope.launch {
            val dir = File(cacheDir, "dl/$id").apply { mkdirs() }
            val result = runCatching {
                WebMedia.init(this@DownloadService)
                val req = YoutubeDLRequest(url).addOption("--no-playlist")
                    .addOption("-f", "bv*[height<=1080][ext=mp4]+ba[ext=m4a]/b[height<=1080]/b")
                    .addOption("--merge-output-format", "mp4")
                    .addOption("-o", dir.absolutePath + "/%(title).80s.%(ext)s")
                if (referer != null) req.addOption("--referer", referer)
                var last = 0L
                YoutubeDL.getInstance().execute(req, "dl$id") { p, _, _ ->
                    if (System.currentTimeMillis() - last > 700) {
                        last = System.currentTimeMillis()
                        nm.notify(id, note(id, title, "${p.toInt().coerceAtLeast(0)}%", p.toInt()))
                    }
                }
                save(dir.listFiles()?.maxByOrNull { it.length() } ?: error("Nothing was downloaded"))
            }
            dir.deleteRecursively()
            active--
            stopForeground(STOP_FOREGROUND_REMOVE)
            if (id !in cancelled) nm.notify(id + 2_000_000, note(id, title,
                if (result.isSuccess) "Saved in Download/PJ Player" else "Download failed: ${result.exceptionOrNull()?.message?.takeLast(120)}"))
            if (active == 0) stopSelf()
        }
        return START_NOT_STICKY
    }

    private fun save(f: File) {
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, f.name)
                put(MediaStore.Downloads.RELATIVE_PATH, "Download/PJ Player")
            }
            val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: error("Can't write to Downloads")
            contentResolver.openOutputStream(uri)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
        } else {
            val out = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), "PJ Player/${f.name}")
            f.copyTo(out, overwrite = true)
            MediaScannerConnection.scanFile(this, arrayOf(out.path), null, null)
        }
    }

    override fun onDestroy() { scope.cancel() }

    companion object {
        fun start(ctx: Context, stream: String, title: String) {
            if (Build.VERSION.SDK_INT < 29 && ctx.checkSelfPermission(android.Manifest.permission.WRITE_EXTERNAL_STORAGE) != android.content.pm.PackageManager.PERMISSION_GRANTED) {
                (ctx as? Activity)?.requestPermissions(arrayOf(android.Manifest.permission.WRITE_EXTERNAL_STORAGE), 7)
                Toast.makeText(ctx, "Allow storage, then tap Download again", Toast.LENGTH_LONG).show(); return
            }
            val page = WebMedia.pageFor(stream)
            ctx.startForegroundService(Intent(ctx, DownloadService::class.java).putExtra("url", page).putExtra("title", title))
            Toast.makeText(ctx, "Downloading in background", Toast.LENGTH_SHORT).show()
        }
    }
}
