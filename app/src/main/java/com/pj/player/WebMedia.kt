package com.pj.player

import android.content.Context
import android.net.Uri
import com.yausername.ffmpeg.FFmpeg
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request

/** Turns a web page address into a playable stream (yt-dlp, with a simple HTML scan as fallback). */
object WebMedia {
    class Found(val stream: String, val title: String, val headers: Map<String, String>,
                val artist: String = "", val art: String = "")
    private class Source(val page: String, val headers: Map<String, String>)

    private val sources = HashMap<String, Source>()
    private var ready = false
    fun headersFor(stream: String) = sources[stream]?.headers ?: emptyMap()
    fun pageFor(stream: String) = sources[stream]?.page ?: stream

    @Synchronized
    fun init(ctx: Context) {
        if (ready) return
        val app = ctx.applicationContext
        YoutubeDL.getInstance().init(app)
        FFmpeg.getInstance().init(app)
        com.yausername.aria2c.Aria2c.getInstance().init(app)
        ready = true
        // sites change often: refresh the extractor at most once a day
        val sp = app.getSharedPreferences("web", 0)
        if (System.currentTimeMillis() - sp.getLong("updated", 0) > 86_400_000L) runCatching {
            YoutubeDL.getInstance().updateYoutubeDL(app, YoutubeDL.UpdateChannel.STABLE)
            sp.edit().putLong("updated", System.currentTimeMillis()).apply()
        }
    }

    private fun isDirect(u: String) = !u.startsWith("http") ||
        Regex("\\.(mp4|mkv|webm|m3u8|mpd|mov|avi|ts|flv|mp3|m4a)$", RegexOption.IGNORE_CASE).containsMatchIn(Uri.parse(u).path ?: "")

    suspend fun resolve(ctx: Context, url: String): Found = withContext(Dispatchers.IO) {
        val name = Uri.parse(url).lastPathSegment ?: url
        if (isDirect(url)) return@withContext Found(url, name, emptyMap())
        val found = try {
            init(ctx)
            val req = YoutubeDLRequest(url).addOption("--no-playlist").addOption("-f", "best[height<=1080]/best")
            val info = YoutubeDL.getInstance().getInfo(req)
            Found(info.url ?: info.manifestUrl ?: error("No video found"), info.title ?: name, info.httpHeaders ?: emptyMap())
        } catch (e: Exception) {
            scanPage(url) ?: throw e
        }
        sources[found.stream] = Source(url, found.headers)
        found
    }

    suspend fun resolveAudio(ctx: Context, url: String): Found = withContext(Dispatchers.IO) {
        val name = (Uri.parse(url).lastPathSegment ?: url).substringBeforeLast('.')
        if (isDirect(url)) return@withContext Found(url, name, emptyMap())
        val found = try {
            init(ctx)
            val info = YoutubeDL.getInstance().getInfo(
                YoutubeDLRequest(url).addOption("--no-playlist").addOption("-f", "bestaudio[ext=m4a]/bestaudio/best"))
            Found(info.url ?: info.manifestUrl ?: error("No audio found"), info.title ?: name, info.httpHeaders ?: emptyMap(),
                info.uploader ?: "", info.thumbnail ?: "")
        } catch (e: Exception) {
            scanPage(url) ?: throw e
        }
        sources[found.stream] = Source(url, found.headers)
        found
    }

    private fun scanPage(url: String): Found? = runCatching {
        val html = OkHttpClient().newCall(Request.Builder().url(url).header("User-Agent", "Mozilla/5.0 (Linux; Android 13)").build())
            .execute().use { it.body?.string().orEmpty() }.replace("\\/", "/")
        val link = Regex("https?://[^\"'<>\\s]+?\\.(m3u8|mp4|mpd|webm)(\\?[^\"'<>\\s]*)?").find(html)?.value?.replace("&amp;", "&")
        val title = Regex("<title>([^<]+)</title>").find(html)?.groupValues?.get(1)?.trim()
        link?.let { Found(it, title?.let { t -> android.text.Html.fromHtml(t, 0).toString() } ?: "Web video", mapOf("Referer" to url)) }
    }.getOrNull()
}
