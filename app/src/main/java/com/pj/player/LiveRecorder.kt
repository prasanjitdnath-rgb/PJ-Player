package com.pj.player

import android.content.Context
import android.net.Uri
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * Records a LIVE http(s) stream while you watch it:
 *  - HLS (.m3u8): downloads each new MPEG-TS segment and appends it (unencrypted, TS segments only);
 *  - plain TS / progressive streams: copies the bytes as they arrive.
 * The result is a .ts file in Movies/PJ Records (plays in PJ Player and most players).
 */
class LiveRecorder(private val ctx: Context, private val url: String) {
    @Volatile private var running = false
    @Volatile var error: String? = null; private set
    @Volatile var bytes = 0L; private set
    private var job: Job? = null
    @Volatile private var conn: HttpURLConnection? = null
    private val tmp = File(ctx.cacheDir, "live_${System.currentTimeMillis()}.ts")

    fun start(scope: CoroutineScope) {
        running = true
        job = scope.launch(Dispatchers.IO) {
            try {
                if (url.contains(".m3u8", true)) recordHls() else recordProgressive()
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                if (running) error = t.message ?: "Recording failed"
            }
        }
    }

    /** Stops, saves to the gallery and returns the saved Uri (null if nothing was recorded). */
    suspend fun stop(name: String): Uri? {
        running = false
        runCatching { conn?.disconnect() }
        job?.join()
        if (bytes <= 0 || !tmp.exists()) { tmp.delete(); return null }
        val safe = name.substringBeforeLast('.').replace(Regex("[\\\\/:*?\"<>|]"), "_").ifBlank { "live" }
        val uri = withContext(Dispatchers.IO) {
            insertMedia(ctx, "${safe}_live_${System.currentTimeMillis() / 1000}.ts", "video/mp2t", "PJ Records", true) { out ->
                tmp.inputStream().use { it.copyTo(out) }
            }
        }
        tmp.delete()
        return uri
    }

    private fun open(u: String): HttpURLConnection {
        val c = URL(u).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 30_000
        c.setRequestProperty("User-Agent", "PJPlayer/1.0")
        conn = c
        if (c.responseCode !in 200..299) error("Server returned ${c.responseCode}")
        return c
    }

    private fun text(u: String): String = open(u).inputStream.bufferedReader().use { it.readText() }

    private fun resolve(base: String, rel: String) = URL(URL(base), rel).toString()

    private fun copyTo(c: HttpURLConnection, out: OutputStream) {
        c.inputStream.use { input ->
            val buf = ByteArray(64 * 1024)
            while (running) {
                val n = input.read(buf)
                if (n < 0) break
                out.write(buf, 0, n); bytes += n
            }
        }
    }

    private fun recordProgressive() {
        tmp.outputStream().use { out -> copyTo(open(url), out) }
    }

    private fun recordHls() {
        var playlist = url
        val first = text(playlist)
        if (first.contains("#EXT-X-STREAM-INF")) {
            // master playlist → pick the highest-bandwidth variant
            var best = -1L; var bestUri: String? = null
            val lines = first.lines()
            for (i in lines.indices) {
                if (lines[i].startsWith("#EXT-X-STREAM-INF")) {
                    val bw = Regex("BANDWIDTH=(\\d+)").find(lines[i])?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                    val next = lines.drop(i + 1).firstOrNull { it.isNotBlank() && !it.startsWith("#") }?.trim()
                    if (next != null && bw > best) { best = bw; bestUri = next }
                }
            }
            playlist = resolve(playlist, bestUri ?: error("Empty master playlist"))
        }
        val seen = HashSet<String>()
        tmp.outputStream().use { out ->
            while (running) {
                val body = text(playlist)
                if (body.contains("#EXT-X-KEY") && !body.contains("METHOD=NONE")) error("Encrypted streams can't be recorded")
                if (body.contains("#EXT-X-MAP")) error("This stream uses fMP4 segments — only MPEG-TS HLS can be recorded")
                val target = Regex("#EXT-X-TARGETDURATION:(\\d+)").find(body)?.groupValues?.get(1)?.toLongOrNull() ?: 6L
                for (line in body.lines()) {
                    val l = line.trim()
                    if (l.isEmpty() || l.startsWith("#")) continue
                    val seg = resolve(playlist, l)
                    if (seen.add(seg)) {
                        copyTo(open(seg), out)
                        if (!running) break
                    }
                }
                if (seen.size > 3000) seen.clear()
                if (body.contains("#EXT-X-ENDLIST")) break
                var waited = 0L
                val wait = (target * 500).coerceAtLeast(1000)
                while (running && waited < wait) { Thread.sleep(200); waited += 200 }
            }
        }
    }
}
