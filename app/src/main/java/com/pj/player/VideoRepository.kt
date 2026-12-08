package com.pj.player

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore

data class VideoItem(
    val id: Long, val uri: Uri, val name: String,
    val durationMs: Long, val size: Long, val dateAdded: Long, // dateAdded = epoch seconds
)

data class VideoFolder(val id: Long, val name: String, val videos: List<VideoItem>) {
    /** Videos added in the last 24 h (shown as the red badge). */
    val newCount: Int get() {
        val cutoff = System.currentTimeMillis() / 1000 - 86_400
        return videos.count { it.dateAdded >= cutoff }
    }
}

/** Hands the current folder's playlist to the player (avoids Binder size limits). */
object PlaybackQueue {
    @Volatile var items: List<VideoItem> = emptyList()
}

object VideoRepository {
    /** Every folder on local storage (internal + SD) that contains at least one video. */
    fun load(ctx: Context): List<VideoFolder> {
        val proj = arrayOf(
            MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME, MediaStore.Video.Media.DURATION,
            MediaStore.Video.Media.SIZE, MediaStore.Video.Media.BUCKET_ID,
            MediaStore.Video.Media.BUCKET_DISPLAY_NAME, MediaStore.Video.Media.DATE_ADDED,
        )
        val groups = LinkedHashMap<Long, Pair<String, MutableList<VideoItem>>>()
        ctx.contentResolver.query(
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI, proj, null, null,
            "${MediaStore.Video.Media.DISPLAY_NAME} COLLATE NOCASE ASC",
        )?.use { c ->
            val iId = c.getColumnIndexOrThrow(MediaStore.Video.Media._ID)
            val iName = c.getColumnIndexOrThrow(MediaStore.Video.Media.DISPLAY_NAME)
            val iDur = c.getColumnIndexOrThrow(MediaStore.Video.Media.DURATION)
            val iSize = c.getColumnIndexOrThrow(MediaStore.Video.Media.SIZE)
            val iBid = c.getColumnIndexOrThrow(MediaStore.Video.Media.BUCKET_ID)
            val iBname = c.getColumnIndexOrThrow(MediaStore.Video.Media.BUCKET_DISPLAY_NAME)
            val iDate = c.getColumnIndexOrThrow(MediaStore.Video.Media.DATE_ADDED)
            while (c.moveToNext()) {
                val id = c.getLong(iId)
                val item = VideoItem(
                    id, ContentUris.withAppendedId(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, id),
                    c.getString(iName) ?: "Video", c.getLong(iDur), c.getLong(iSize), c.getLong(iDate),
                )
                val bid = c.getLong(iBid)
                groups.getOrPut(bid) { (c.getString(iBname) ?: "Internal storage") to mutableListOf() }.second += item
            }
        }
        return groups.map { (id, g) -> VideoFolder(id, g.first, g.second) }
            .sortedBy { it.name.lowercase() }
    }
}
