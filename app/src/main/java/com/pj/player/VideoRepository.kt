package com.pj.player

import android.content.ContentUris
import android.content.Context
import android.database.Cursor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore

data class VideoItem(
    val id: Long, val uri: Uri, val name: String,
    val durationMs: Long, val size: Long, val dateAdded: Long, // dateAdded = epoch seconds
    val mime: String = "", val width: Int = 0, val height: Int = 0, val path: String = "",
)

/** Added in the last 7 days and never played. */
val VideoItem.isNew: Boolean
    get() = dateAdded >= System.currentTimeMillis() / 1000 - 7 * 86_400 && !Prefs.isPlayed(uri.toString())

data class VideoFolder(val id: Long, val name: String, val videos: List<VideoItem>) {
    /** Videos added in the last 24 h (shown as the red badge). */
    val newCount: Int get() {
        return videos.count { it.isNew }
    }
}

/** Hands the current folder's playlist to the player (avoids Binder size limits). */
object PlaybackQueue {
    @Volatile var items: List<VideoItem> = emptyList()
}

object VideoRepository {
    private val PROJ = arrayOf(
        MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.DURATION,
        MediaStore.Video.Media.SIZE, MediaStore.Video.Media.BUCKET_ID, MediaStore.Video.Media.BUCKET_DISPLAY_NAME,
        MediaStore.Video.Media.DATE_ADDED, MediaStore.Video.Media.MIME_TYPE, MediaStore.Video.Media.WIDTH,
        MediaStore.Video.Media.HEIGHT, MediaStore.Video.Media.DATA,
    )

    private class Row(val bucketId: Long, val bucketName: String, val item: VideoItem)

    private fun read(c: Cursor): List<Row> {
        val out = ArrayList<Row>()
        while (c.moveToNext()) {
            val id = c.getLong(0)
            out += Row(
                c.getLong(4), c.getString(5) ?: "Internal storage",
                VideoItem(
                    id, ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id),
                    c.getString(1) ?: "Video", c.getLong(2), c.getLong(3), c.getLong(6),
                    c.getString(7) ?: "", c.getInt(8), c.getInt(9), c.getString(10) ?: "",
                ),
            )
        }
        return out
    }

    /** Every folder on local storage (internal + SD) that contains at least one video. */
    fun load(ctx: Context): List<VideoFolder> {
        val rows = ctx.contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, PROJ, null, null,
            "${MediaStore.Video.Media.DISPLAY_NAME} COLLATE NOCASE ASC",
        )?.use { read(it) } ?: emptyList()
        return rows.groupBy { it.bucketId }
            .map { (id, g) -> VideoFolder(id, g.first().bucketName, g.map { it.item }) }
            .sortedBy { it.name.lowercase() }
    }

    /** Videos in the system trash (Android 11+). */
    fun loadTrashed(ctx: Context): List<VideoItem> {
        if (Build.VERSION.SDK_INT < 30) return emptyList()
        val args = Bundle().apply { putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_ONLY) }
        return ctx.contentResolver.query(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, PROJ, args, null)
            ?.use { c -> read(c).map { it.item } } ?: emptyList()
    }
}
