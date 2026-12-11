package com.pj.player

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.nio.ByteBuffer

/**
 * "Record": press once to mark the start, again to stop. The segment is copied sample-by-sample (no re-encoding,
 * so it is instant and lossless) into an MP4 in Movies/PJ Records. Works for local files; live streams can't be clipped.
 * Tracks the MP4 container can't hold (e.g. AC-3 / DTS audio from MKV) are skipped.
 */
object ClipRecorder {
    suspend fun cut(ctx: Context, src: Uri, startMs: Long, endMs: Long, baseName: String): Uri? = withContext(Dispatchers.IO) {
        val tmp = File(ctx.cacheDir, "clip_${System.currentTimeMillis()}.mp4")
        var ok = false
        val ex = MediaExtractor()
        var muxer: MediaMuxer? = null
        try {
            ex.setDataSource(ctx, src, null)
            val rotation = runCatching {
                val r = MediaMetadataRetriever()
                try { r.setDataSource(ctx, src); r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0 } finally { r.release() }
            }.getOrDefault(0)
            val m = MediaMuxer(tmp.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            muxer = m
            if (rotation != 0) m.setOrientationHint(rotation)
            val map = HashMap<Int, Int>()
            for (i in 0 until ex.trackCount) {
                val f: MediaFormat = ex.getTrackFormat(i)
                val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                if (!mime.startsWith("video/") && !mime.startsWith("audio/")) continue
                val idx = runCatching { m.addTrack(f) }.getOrNull() ?: continue
                map[i] = idx
                ex.selectTrack(i)
            }
            if (map.isEmpty()) return@withContext null
            m.start()
            ex.seekTo(startMs * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val buf = ByteBuffer.allocate(2 shl 20)
            val info = MediaCodec.BufferInfo()
            val endUs = endMs * 1000
            var base = -1L
            while (true) {
                val size = ex.readSampleData(buf, 0)
                if (size < 0) break
                val t = ex.sampleTime
                if (t > endUs) break
                val out = map[ex.sampleTrackIndex]
                if (out != null && t >= 0) {
                    if (base < 0) base = t
                    val flags = if (ex.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0) MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                    info.set(0, size, maxOf(0L, t - base), flags)
                    m.writeSampleData(out, buf, info)
                }
                ex.advance()
            }
            m.stop()
            ok = true
        } catch (_: Throwable) {
            ok = false
        } finally {
            runCatching { muxer?.release() }
            ex.release()
        }
        if (!ok) { tmp.delete(); return@withContext null }
        val name = baseName.substringBeforeLast('.').replace(Regex("[\\\\/:*?\"<>|]"), "_") + "_clip_${System.currentTimeMillis() / 1000}.mp4"
        val uri = insertMedia(ctx, name, "video/mp4", "PJ Records", true) { out -> tmp.inputStream().use { it.copyTo(out) } }
        tmp.delete()
        uri
    }
}
