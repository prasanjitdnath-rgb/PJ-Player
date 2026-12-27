package com.pj.player

import android.app.RecoverableSecurityException
import android.content.ContentValues
import android.content.Context
import android.content.IntentSender
import android.net.Uri
import android.os.Build
import android.provider.MediaStore
import android.provider.OpenableColumns
import org.jaudiotagger.audio.AudioFileIO
import org.jaudiotagger.tag.FieldKey
import org.jaudiotagger.tag.images.StandardArtwork
import java.io.File
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Writes the edited tags (title, artist, album, genre, year, cover art) INTO the audio file (MP3, M4A/AAC, FLAC, OGG, WAV…)
 * using jaudiotagger. The file is copied to the cache, edited there, verified, and then written back to the original.
 * Android needs the user's permission to modify a file that another app created — [accessRequest] provides it.
 */
object TagWriter {
    /** Non-null → show this system permission prompt first (Android 10+); null → we can already write. */
    fun accessRequest(ctx: Context, uri: Uri): IntentSender? {
        return try {
            ctx.contentResolver.openFileDescriptor(uri, "rw")?.close()
            null
        } catch (e: SecurityException) {
            when {
                Build.VERSION.SDK_INT >= 30 -> MediaStore.createWriteRequest(ctx.contentResolver, listOf(uri)).intentSender
                Build.VERSION.SDK_INT >= 29 && e is RecoverableSecurityException -> e.userAction.actionIntent.intentSender
                else -> null
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun displayName(ctx: Context, uri: Uri): String? = runCatching {
        ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()

    private fun filePath(ctx: Context, uri: Uri): String? = runCatching {
        ctx.contentResolver.query(uri, arrayOf(MediaStore.MediaColumns.DATA), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
    }.getOrNull()

    /** Genre and year as stored inside the file. Run on a background thread. */
    fun genreYear(ctx: Context, uri: Uri): Pair<String, String> {
        val ext = (displayName(ctx, uri) ?: "audio.mp3").substringAfterLast('.', "mp3").lowercase()
        val tmp = File(ctx.cacheDir, "tagread_${System.nanoTime()}.$ext")
        return try {
            ctx.contentResolver.openInputStream(uri)!!.use { i -> tmp.outputStream().use { i.copyTo(it) } }
            val t = AudioFileIO.read(tmp).tag
            (t?.getFirst(FieldKey.GENRE) ?: "") to (t?.getFirst(FieldKey.YEAR) ?: "")
        } catch (e: Throwable) { "" to "" } finally { tmp.delete() }
    }

    /** Returns null on success, or a short error message. Run on a background thread. */
    fun write(ctx: Context, uri: Uri, tag: MusicTags.Tag, art: ByteArray?): String? {
        val ext = (displayName(ctx, uri) ?: uri.lastPathSegment ?: "audio.mp3").substringAfterLast('.', "mp3").lowercase().ifEmpty { "mp3" }
        val tmp = File(ctx.cacheDir, "tagedit_${System.currentTimeMillis()}.$ext")
        return try {
            Logger.getLogger("org.jaudiotagger").level = Level.OFF
            val copied = ctx.contentResolver.openInputStream(uri)?.use { i -> tmp.outputStream().use { o -> i.copyTo(o) }; true } ?: false
            if (!copied) return "couldn't read the file"

            val audio = AudioFileIO.read(tmp)
            val t = audio.tagAndConvertOrCreateAndSetDefault
            if (tag.title.isNotBlank()) t.setField(FieldKey.TITLE, tag.title)
            if (tag.artist.isNotBlank()) t.setField(FieldKey.ARTIST, tag.artist)
            if (tag.album.isNotBlank()) t.setField(FieldKey.ALBUM, tag.album)
            if (tag.genre.isNotBlank()) t.setField(FieldKey.GENRE, tag.genre)
            if (tag.year.isNotBlank()) t.setField(FieldKey.YEAR, tag.year)
            if (art != null) {
                t.deleteArtworkField()
                val cover = StandardArtwork()
                cover.binaryData = art
                cover.mimeType = if (art.size > 1 && art[0] == 0x89.toByte() && art[1] == 0x50.toByte()) "image/png" else "image/jpeg"
                cover.pictureType = 3 // front cover
                t.setField(cover)
            }
            audio.commit()
            AudioFileIO.read(tmp) // make sure the edited copy is still a valid file before replacing the original

            val ok = ctx.contentResolver.openOutputStream(uri, "wt")?.use { o -> tmp.inputStream().use { it.copyTo(o) }; true } ?: false
            if (!ok) return "couldn't write the file"

            // keep Android's media database in step so lists show the new text immediately
            runCatching {
                ctx.contentResolver.update(uri, ContentValues().apply {
                    if (tag.title.isNotBlank()) put(MediaStore.Audio.Media.TITLE, tag.title)
                    if (tag.artist.isNotBlank()) put(MediaStore.Audio.Media.ARTIST, tag.artist)
                    if (tag.album.isNotBlank()) put(MediaStore.Audio.Media.ALBUM, tag.album)
                }, null, null)
            }
            android.media.MediaScannerConnection.scanFile(ctx, arrayOf(filePath(ctx, uri) ?: ""), null, null)
            null
        } catch (t: Throwable) {
            t.message ?: t.javaClass.simpleName
        } finally {
            tmp.delete()
        }
    }
}
