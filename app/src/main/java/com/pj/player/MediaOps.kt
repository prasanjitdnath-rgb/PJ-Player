package com.pj.player

import android.app.RecoverableSecurityException
import android.content.ContentValues
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.media.MediaScannerConnection
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.OutputStream

fun mimeFor(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
    "mkv" -> "video/x-matroska"
    "webm" -> "video/webm"
    "avi" -> "video/x-msvideo"
    "3gp" -> "video/3gpp"
    "mov" -> "video/quicktime"
    "jpg", "jpeg" -> "image/jpeg"
    "png" -> "image/png"
    "gif" -> "image/gif"
    else -> "video/mp4"
}

/** Writes a new file into the shared Movies / Pictures collection and returns its Uri (null on failure). */
fun insertMedia(ctx: Context, name: String, mime: String, folder: String, isVideo: Boolean, write: (OutputStream) -> Unit): Uri? =
    runCatching {
        if (Build.VERSION.SDK_INT >= 29) {
            val base = if (isVideo) MediaStore.Video.Media.EXTERNAL_CONTENT_URI else MediaStore.Images.Media.EXTERNAL_CONTENT_URI
            val rel = (if (isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES) + "/" + folder
            val cv = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, rel)
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = ctx.contentResolver.insert(base, cv) ?: return@runCatching null
            ctx.contentResolver.openOutputStream(uri)?.use(write)
            cv.clear(); cv.put(MediaStore.MediaColumns.IS_PENDING, 0)
            ctx.contentResolver.update(uri, cv, null, null)
            uri
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(if (isVideo) Environment.DIRECTORY_MOVIES else Environment.DIRECTORY_PICTURES), folder,
            ).apply { mkdirs() }
            val f = File(dir, name)
            f.outputStream().use(write)
            MediaScannerConnection.scanFile(ctx, arrayOf(f.path), arrayOf(mime), null)
            Uri.fromFile(f)
        }
    }.getOrNull()

fun saveToMediaStore(ctx: Context, name: String, mime: String, folder: String, isVideo: Boolean, write: (OutputStream) -> Unit): Boolean =
    insertMedia(ctx, name, mime, folder, isVideo, write) != null

/**
 * Rename / trash / delete videos that PJ Player doesn't own. Android needs the user's consent for that:
 * 11+ uses createWriteRequest / createTrashRequest / createDeleteRequest, 10 uses RecoverableSecurityException.
 */
class MediaOps(
    private val ctx: Context,
    private val launch: (IntentSender) -> Unit,
    private val onChanged: (String) -> Unit,
) {
    private var pending: (() -> Unit)? = null
    private var cancelled: (() -> Unit)? = null

    fun onResult(ok: Boolean) {
        val p = pending; val c = cancelled
        pending = null; cancelled = null
        if (ok) p?.invoke() else { c?.invoke() ?: onChanged("Cancelled") }
    }

    private fun request(sender: IntentSender, onCancel: (() -> Unit)? = null, after: () -> Unit) {
        pending = after; cancelled = onCancel
        launch(sender)
    }

    /** Move to the system Recycle Bin (Android 11+). Older versions delete permanently. */
    fun trash(videos: List<VideoItem>, trashed: Boolean) {
        if (videos.isEmpty()) return
        if (Build.VERSION.SDK_INT >= 30) {
            request(MediaStore.createTrashRequest(ctx.contentResolver, videos.map { it.uri }, trashed).intentSender) {
                onChanged(if (trashed) "Moved to Recycle Bin" else "Restored")
            }
        } else deleteForever(videos)
    }

    fun deleteForever(videos: List<VideoItem>, doneMsg: String = "Deleted", onCancel: (() -> Unit)? = null) {
        if (videos.isEmpty()) return
        if (Build.VERSION.SDK_INT >= 30) {
            request(MediaStore.createDeleteRequest(ctx.contentResolver, videos.map { it.uri }).intentSender, onCancel) { onChanged(doneMsg) }
        } else deleteLegacy(videos, doneMsg, onCancel)
    }

    private fun deleteLegacy(rest: List<VideoItem>, doneMsg: String, onCancel: (() -> Unit)?) {
        val v = rest.firstOrNull() ?: run { onChanged(doneMsg); return }
        try {
            ctx.contentResolver.delete(v.uri, null, null)
            deleteLegacy(rest.drop(1), doneMsg, onCancel)
        } catch (e: SecurityException) {
            if (Build.VERSION.SDK_INT >= 29 && e is RecoverableSecurityException) {
                request(e.userAction.actionIntent.intentSender, onCancel) { deleteLegacy(rest, doneMsg, onCancel) }
            } else onChanged("Couldn't delete: ${e.message}")
        }
    }

    fun rename(v: VideoItem, newBase: String, after: (() -> Unit)? = null) {
        val clean = newBase.trim().replace(Regex("[\\\\/:*?\"<>|]"), "_")
        if (clean.isEmpty()) { onChanged("Name can't be empty"); return }
        val ext = v.name.substringAfterLast('.', "")
        val name = if (ext.isEmpty() || clean.endsWith(".$ext", true)) clean else "$clean.$ext"
        val values = ContentValues().apply { put(MediaStore.MediaColumns.DISPLAY_NAME, name) }
        if (Build.VERSION.SDK_INT >= 30) {
            request(MediaStore.createWriteRequest(ctx.contentResolver, listOf(v.uri)).intentSender) { applyRename(v, values, after) }
        } else applyRename(v, values, after)
    }

    private fun applyRename(v: VideoItem, values: ContentValues, after: (() -> Unit)?) {
        try {
            val name = values.getAsString(MediaStore.MediaColumns.DISPLAY_NAME)
            val old = java.io.File(v.path)
            val target = java.io.File(old.parentFile, name)
            if (name != v.name && target.exists() && !name.equals(v.name, true)) { onChanged("A file with this name already exists"); return }
            if (Build.VERSION.SDK_INT < 29) {   // old Android only renames the database row, so rename the file itself
                if (!old.renameTo(target)) { onChanged("Rename failed: allow storage access"); return }
                runCatching { ctx.contentResolver.delete(v.uri, null, null) }
                MediaScannerConnection.scanFile(ctx, arrayOf(target.path), null) { _, _ -> }
                after?.invoke(); onChanged("Renamed"); return
            }
            val n = ctx.contentResolver.update(v.uri, values, null, null)
            if (n > 0) after?.invoke()
            onChanged(if (n > 0) "Renamed" else "Rename failed")
        } catch (e: SecurityException) {
            if (Build.VERSION.SDK_INT >= 29 && e is RecoverableSecurityException) {
                request(e.userAction.actionIntent.intentSender) { applyRename(v, values, after) }
            } else onChanged("Couldn't rename: ${e.message}")
        } catch (e: Exception) {   // duplicate or too-long names used to crash here
            onChanged("Couldn't rename: ${e.message}")
        }
    }
}
