package com.pj.player

import android.content.ContentUris
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.util.LruCache
import android.util.Size
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.MusicNote
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class AudioItem(
    val id: Long, val uri: Uri, val title: String, val artist: String, val album: String, val durationMs: Long,
    val genre: String = "",
    val folder: String = "",
    val path: String = "",
    val size: Long = 0,
    val year: Int = 0,
    val added: Long = 0,
)

object AudioRepository {
    fun load(ctx: Context): List<AudioItem> {
        val proj = arrayOf(
            MediaStore.Audio.Media._ID, MediaStore.Audio.Media.TITLE, MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM, MediaStore.Audio.Media.DURATION, MediaStore.Audio.Media.DATA,
            MediaStore.Audio.Media.SIZE, MediaStore.Audio.Media.YEAR, MediaStore.Audio.Media.DATE_ADDED,
        )
        val out = ArrayList<AudioItem>()
        ctx.contentResolver.query(
            MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, proj, "${MediaStore.Audio.Media.DURATION} >= 3000 AND ${MediaStore.Audio.Media.IS_RINGTONE} = 0 AND " +
                "${MediaStore.Audio.Media.IS_NOTIFICATION} = 0 AND ${MediaStore.Audio.Media.IS_ALARM} = 0", null,
            "${MediaStore.Audio.Media.TITLE} COLLATE NOCASE ASC",
        )?.use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val artist = c.getString(2)?.takeIf { it != "<unknown>" } ?: "Unknown artist"
                out += AudioItem(
                    id, ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id),
                    c.getString(1) ?: "Unknown", artist, c.getString(3) ?: "", c.getLong(4),
                    folder = c.getString(5)?.substringBeforeLast('/') ?: "",
                    path = c.getString(5) ?: "",
                    size = c.getLong(6), year = c.getInt(7), added = c.getLong(8),
                )
            }
        }
        return out.map { MusicTags.apply(it) }
    }
}

fun fmtDur(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60) else "%02d:%02d".format(s / 60, s % 60)
}

fun fmtSize(b: Long): String = when {
    b >= 1L shl 30 -> "%.2f GB".format(b / (1L shl 30).toDouble())
    b >= 1L shl 20 -> "%.1f MB".format(b / (1L shl 20).toDouble())
    else -> "${b / 1024} KB"
}

fun playVideo(ctx: Context, list: List<VideoItem>, item: VideoItem, autoDub: Boolean = false) {
    PlaybackQueue.items = list
    ctx.startActivity(
        Intent(ctx, VideoPlayerActivity::class.java).setData(item.uri)
            .putExtra("title", item.name).putExtra("autodub", autoDub)
    )
}

object ThumbCache : LruCache<Long, Bitmap>(96)
object ArtCache : LruCache<Long, Bitmap>(48)

fun loadThumb(ctx: Context, v: VideoItem): Bitmap? = runCatching {
    if (v.uri.scheme != "file" && Build.VERSION.SDK_INT >= 29) ctx.contentResolver.loadThumbnail(v.uri, Size(320, 180), null)
    else {
        val r = MediaMetadataRetriever()
        try {
            if (v.uri.scheme == "file") r.setDataSource(v.uri.path) else r.setDataSource(ctx, v.uri)
            r.getFrameAtTime(1_000_000)
        } finally { r.release() }
    }
}.getOrNull()

private fun embeddedArt(ctx: Context, uri: android.net.Uri): Bitmap? = runCatching {
    val r = MediaMetadataRetriever()
    try { r.setDataSource(ctx, uri); r.embeddedPicture?.let { BitmapFactory.decodeByteArray(it, 0, it.size) } } finally { r.release() }
}.getOrNull()

fun loadAudioArt(ctx: Context, a: AudioItem, size: Int = 600): Bitmap? {
    // a small cached thumbnail must not be stretched into the big player view
    ArtCache.get(a.id)?.takeIf { size < 400 || it.width >= 400 }?.let { return it }
    MusicTags.artFile(a.id)?.let { f ->
        runCatching { BitmapFactory.decodeFile(f.path) }.getOrNull()?.let { ArtCache.put(a.id, it); return it }
    }
    // big views use the real picture: Android's thumbnail is low resolution
    if (size >= 400) embeddedArt(ctx, a.uri)?.let { ArtCache.put(a.id, it); return it }
    val bmp = runCatching {
        if (Build.VERSION.SDK_INT >= 29) ctx.contentResolver.loadThumbnail(a.uri, Size(size, size), null) else null
    }.getOrNull() ?: runCatching {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(ctx, a.uri)
            r.embeddedPicture?.let { BitmapFactory.decodeByteArray(it, 0, it.size) }
        } finally { r.release() }
    }.getOrNull()
    bmp?.let { ArtCache.put(a.id, it) }
    return bmp
}

@Composable
fun VideoThumb(v: VideoItem, modifier: Modifier) {
    val ctx = LocalContext.current
    var bmp by remember(v.id) { mutableStateOf(ThumbCache.get(v.id)) }
    LaunchedEffect(v.id) {
        if (bmp == null) bmp = withContext(Dispatchers.IO) { loadThumb(ctx, v) }?.also { ThumbCache.put(v.id, it) }
    }
    Box(modifier.background(Color(0xFF1E232B))) {
        bmp?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        Text(
            fmtDur(v.durationMs), color = Color.White, fontSize = 12.sp,
            modifier = Modifier.align(Alignment.BottomEnd).padding(6.dp).clip(RoundedCornerShape(6.dp))
                .background(Color.Black.copy(alpha = 0.65f)).padding(horizontal = 6.dp, vertical = 2.dp),
        )
    }
}

@Composable
fun AudioThumb(a: AudioItem, modifier: Modifier) {
    val ctx = LocalContext.current
    var bmp by remember(a.id) { mutableStateOf(ArtCache.get(a.id)) }
    LaunchedEffect(a.id) { if (bmp == null) bmp = withContext(Dispatchers.IO) { loadAudioArt(ctx, a, 200) } }
    Box(modifier.background(Color(0xFF1E232B)), contentAlignment = Alignment.Center) {
        val b = bmp
        if (b != null) Image(b.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
        else Icon(Icons.Default.MusicNote, null, tint = Color.White.copy(alpha = 0.4f))
    }
}

@Composable
fun HeaderIcon(icon: ImageVector, desc: String, tint: Color = Color.White, onClick: () -> Unit) {
    IconButton(onClick, Modifier.size(40.dp)) { Icon(icon, desc, tint = tint, modifier = Modifier.size(22.dp)) }
}

@Composable
fun TypeBadge(text: String) {
    if (text.isEmpty()) return
    Text(
        text.uppercase(), fontSize = 10.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold, color = Pj.blue,
        modifier = Modifier.clip(RoundedCornerShape(4.dp)).background(Pj.blue.copy(alpha = 0.18f)).padding(horizontal = 5.dp, vertical = 1.dp),
    )
}
