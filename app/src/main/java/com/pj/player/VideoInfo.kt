package com.pj.player

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.provider.OpenableColumns
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date

class InfoSection(val title: String, val rows: List<Pair<String, String>>)

object VideoInfo {
    private fun codec(mime: String) = when (mime) {
        "video/avc" -> "H.264 / AVC"; "video/hevc" -> "H.265 / HEVC"; "video/x-vnd.on2.vp9" -> "VP9"
        "video/x-vnd.on2.vp8" -> "VP8"; "video/av01" -> "AV1"; "video/mp4v-es" -> "MPEG-4"; "video/3gpp" -> "H.263"
        "video/dolby-vision" -> "Dolby Vision"
        "audio/mp4a-latm" -> "AAC"; "audio/mpeg" -> "MP3"; "audio/ac3" -> "AC-3 (Dolby Digital)"; "audio/eac3" -> "E-AC-3 (Dolby Digital Plus)"
        "audio/vorbis" -> "Vorbis"; "audio/opus" -> "Opus"; "audio/flac" -> "FLAC"; "audio/raw" -> "PCM"
        "audio/vnd.dts", "audio/vnd.dts.hd" -> "DTS"; "audio/true-hd" -> "Dolby TrueHD"; "audio/amr-wb", "audio/3gpp" -> "AMR"
        else -> mime.substringAfter('/').uppercase()
    }

    private fun channels(n: Int) = when (n) { 1 -> "Mono"; 2 -> "Stereo"; 6 -> "5.1"; 8 -> "7.1"; else -> "$n ch" }

    private fun MediaFormat.int(key: String): Int? = if (containsKey(key)) runCatching { getInteger(key) }.getOrNull() else null
    private fun MediaFormat.rate(): Float? = if (containsKey(MediaFormat.KEY_FRAME_RATE))
        runCatching { getInteger(MediaFormat.KEY_FRAME_RATE).toFloat() }.getOrNull() ?: runCatching { getFloat(MediaFormat.KEY_FRAME_RATE) }.getOrNull() else null

    private fun gcd(a: Int, b: Int): Int = if (b == 0) a else gcd(b, a % b)

    fun build(ctx: Context, v: VideoItem): List<InfoSection> {
        val general = ArrayList<Pair<String, String>>()
        val ext = v.name.substringAfterLast('.', "").uppercase()
        var size = v.size
        if (size <= 0 && v.uri.scheme == "content") size = runCatching {
            ctx.contentResolver.query(v.uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use { if (it.moveToFirst()) it.getLong(0) else 0L }
        }.getOrNull() ?: 0L
        var durationMs = v.durationMs
        val video = ArrayList<Pair<String, String>>()
        val audio = ArrayList<InfoSection>()
        val subs = ArrayList<Pair<String, String>>()

        val live = v.uri.scheme.let { it == "http" || it == "https" || it == "rtsp" || it == "rtmp" }
        var bitrate: String? = null
        var rotation = 0
        var capFps: String? = null
        var created: String? = null
        if (!live) runCatching {
            val r = MediaMetadataRetriever()
            try {
                if (v.uri.scheme == "file") r.setDataSource(v.uri.path) else r.setDataSource(ctx, v.uri)
                if (durationMs <= 0) durationMs = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0
                bitrate = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_BITRATE)?.toLongOrNull()?.let { "%.2f Mb/s".format(it / 1_000_000.0) }
                rotation = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
                capFps = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_CAPTURE_FRAMERATE)
                created = r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE)
            } finally { r.release() }
        }

        var w = v.width; var h = v.height
        if (!live) runCatching {
            val ex = MediaExtractor()
            try {
                if (v.uri.scheme == "file") ex.setDataSource(v.uri.path!!) else ex.setDataSource(ctx, v.uri, null)
                var aIdx = 0
                for (i in 0 until ex.trackCount) {
                    val f = ex.getTrackFormat(i)
                    val mime = f.getString(MediaFormat.KEY_MIME) ?: continue
                    when {
                        mime.startsWith("video/") && video.isEmpty() -> {
                            w = f.int(MediaFormat.KEY_WIDTH) ?: w; h = f.int(MediaFormat.KEY_HEIGHT) ?: h
                            video += "Codec" to codec(mime)
                            video += "Resolution" to "${w}×${h}" + when { h >= 4320 -> "  (8K)"; h >= 2160 -> "  (4K UHD)"; h >= 1440 -> "  (QHD)"; h >= 1080 -> "  (Full HD)"; h >= 720 -> "  (HD)"; else -> "" }
                            if (w > 0 && h > 0) { val g = gcd(w, h); video += "Aspect ratio" to "${w / g}:${h / g}" }
                            (f.rate() ?: capFps?.toFloatOrNull())?.let { video += "Frame rate" to "%.2f fps".format(it) }
                            f.int(MediaFormat.KEY_BIT_RATE)?.let { video += "Video bitrate" to "%.2f Mb/s".format(it / 1_000_000.0) }
                            if (rotation != 0) video += "Rotation" to "$rotation°"
                            val transfer = f.int(MediaFormat.KEY_COLOR_TRANSFER)
                            if (transfer == 6) video += "HDR" to "HDR10 / PQ"
                            if (transfer == 7) video += "HDR" to "HLG"
                        }
                        mime.startsWith("audio/") -> {
                            aIdx++
                            val rows = ArrayList<Pair<String, String>>()
                            rows += "Codec" to codec(mime)
                            f.int(MediaFormat.KEY_SAMPLE_RATE)?.let { rows += "Sample rate" to "$it Hz" }
                            f.int(MediaFormat.KEY_CHANNEL_COUNT)?.let { rows += "Channels" to channels(it) }
                            f.int(MediaFormat.KEY_BIT_RATE)?.let { rows += "Bitrate" to "${it / 1000} kb/s" }
                            if (f.containsKey(MediaFormat.KEY_LANGUAGE)) rows += "Language" to (f.getString(MediaFormat.KEY_LANGUAGE) ?: "")
                            audio += InfoSection("Audio track $aIdx", rows)
                        }
                        mime.startsWith("text/") || mime.contains("subrip") || mime.contains("ssa") -> {
                            val lang = if (f.containsKey(MediaFormat.KEY_LANGUAGE)) f.getString(MediaFormat.KEY_LANGUAGE) else null
                            subs += mime.substringAfter('/') to (lang ?: "—")
                        }
                    }
                }
            } finally { ex.release() }
        }

        general += "Name" to v.name
        general += "Type" to (if (ext.isEmpty()) "—" else ext)
        general += "Container" to (if (v.mime.contains("matroska")) "Matroska (MKV)" else v.mime.ifEmpty { ext.ifEmpty { "—" } })
        general += (if (live) "Address" else "Folder") to (if (live) v.uri.toString() else v.path.substringBeforeLast('/', "—"))
        if (size > 0) general += "Size" to "${fmtSize(size)}  (${"%,d".format(size)} bytes)"
        if (durationMs > 0) general += "Duration" to fmtDur(durationMs)
        bitrate?.let { general += "Overall bitrate" to it }
        if (v.dateAdded > 0) general += "Added" to DateFormat.getDateTimeInstance().format(Date(v.dateAdded * 1000))
        if (v.path.isNotEmpty()) File(v.path).takeIf { it.exists() }?.let { general += "Modified" to DateFormat.getDateTimeInstance().format(Date(it.lastModified())) }
        created?.let { general += "Created (metadata)" to it }

        val out = ArrayList<InfoSection>()
        out += InfoSection("General", general)
        if (video.isNotEmpty()) out += InfoSection("Video", video)
        out += audio
        if (subs.isNotEmpty()) out += InfoSection("Subtitles", subs)
        return out
    }
}

@Composable
fun VideoDetailsDialog(v: VideoItem, onDismiss: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var sections by remember(v.uri) { mutableStateOf<List<InfoSection>?>(null) }
    LaunchedEffect(v.uri) { sections = withContext(Dispatchers.IO) { runCatching { VideoInfo.build(ctx, v) }.getOrDefault(emptyList()) } }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Video details", maxLines = 1, overflow = TextOverflow.Ellipsis) },
        text = {
            val s = sections
            if (s == null) CircularProgressIndicator()
            else Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                s.forEach { sec ->
                    Text(sec.title, color = Pj.blue, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                    sec.rows.forEach { (k, value) ->
                        Row(Modifier.fillMaxWidth()) {
                            Text(k, Modifier.weight(0.38f), color = Pj.dim, fontSize = 12.sp)
                            Text(value, Modifier.weight(0.62f), fontSize = 12.sp)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text("Close") } },
    )
}
