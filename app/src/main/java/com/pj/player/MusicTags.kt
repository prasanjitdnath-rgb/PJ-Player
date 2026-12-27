package com.pj.player

import android.app.Activity
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.max

/**
 * Edited song details live inside PJ Player (title, artist, album, genre, year, album art). The audio file itself is NOT
 * modified — Android doesn't let apps rewrite other apps' media tags without a tag-writing library.
 */
object MusicTags {
    data class Tag(val title: String = "", val artist: String = "", val album: String = "", val genre: String = "", val year: String = "")

    private val map = HashMap<Long, Tag>()
    private var dir: File? = null

    /** Bumped on every save so lists / the player refresh. */
    var version by mutableIntStateOf(0); private set

    fun init(ctx: Context) {
        if (dir != null) return
        dir = ctx.filesDir
        runCatching {
            val f = File(ctx.filesDir, "music_tags.json")
            if (f.exists()) {
                val o = JSONObject(f.readText())
                o.keys().forEach { k ->
                    val t = o.getJSONObject(k)
                    k.toLongOrNull()?.let { id ->
                        map[id] = Tag(t.optString("title"), t.optString("artist"), t.optString("album"), t.optString("genre"), t.optString("year"))
                    }
                }
            }
        }
    }

    fun get(id: Long): Tag? = map[id]

    /** After editing details: give the file the same name as the song title. Needs write access to [uri]. */
    fun renameToTitle(ctx: Context, uri: Uri, title: String) {
        val clean = title.replace(Regex("[\\\\/:*?\"<>|\\n]"), " ").trim().take(100)
        if (clean.isEmpty()) return
        runCatching {
            val old = ctx.contentResolver.query(uri, arrayOf(android.provider.MediaStore.MediaColumns.DISPLAY_NAME), null, null, null)
                ?.use { if (it.moveToFirst()) it.getString(0) else null } ?: return
            val name = clean + "." + old.substringAfterLast('.', "mp3")
            if (name != old) ctx.contentResolver.update(uri, android.content.ContentValues().apply {
                put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, name)
            }, null, null)
        }
    }

    fun artFile(id: Long): File? {
        val d = dir ?: return null
        return File(File(d, "art"), "$id.jpg").takeIf { it.exists() }
    }

    fun apply(a: AudioItem): AudioItem {
        val t = map[a.id] ?: return a
        return a.copy(
            title = t.title.ifBlank { a.title }, artist = t.artist.ifBlank { a.artist },
            album = t.album.ifBlank { a.album }, genre = t.genre,
        )
    }

    fun save(id: Long, tag: Tag, art: ByteArray?) {
        val d = dir ?: return
        map[id] = tag
        val o = JSONObject()
        map.forEach { (k, t) ->
            o.put(k.toString(), JSONObject().put("title", t.title).put("artist", t.artist).put("album", t.album).put("genre", t.genre).put("year", t.year))
        }
        runCatching { File(d, "music_tags.json").writeText(o.toString()) }
        if (art != null) runCatching { File(d, "art").apply { mkdirs() }.let { File(it, "$id.jpg").writeBytes(art) } }
        ArtCache.remove(id)
        version++
    }

    suspend fun genreOf(ctx: Context, a: AudioItem): String? = withContext(Dispatchers.IO) {
        map[a.id]?.genre?.takeIf { it.isNotBlank() } ?: runCatching {
            val r = MediaMetadataRetriever()
            try { r.setDataSource(ctx, a.uri); r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_GENRE) } finally { r.release() }
        }.getOrNull()
    }

    /** Keeps the original JPEG/PNG bytes; only very large or unusual pictures are re-encoded. */
    fun normalizeArt(bytes: ByteArray): ByteArray? = runCatching {
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        val big = max(o.outWidth, o.outHeight)
        if (big in 1..3000 && bytes.size < 5_000_000 && o.outMimeType in listOf("image/jpeg", "image/png")) return@runCatching bytes
        var sample = 1
        while (big / sample > 3000) sample *= 2
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, BitmapFactory.Options().apply { inSampleSize = sample })
            ?: return@runCatching null
        ByteArrayOutputStream().also { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }.toByteArray()
    }.getOrNull()
}

data class WebTrack(val title: String, val artist: String, val album: String, val genre: String, val year: String, val artUrl: String, val source: String)

/** Looks a song up on the web (iTunes Search + MusicBrainz / Cover Art Archive — free, no API key). */
object MusicWeb {
    private fun open(url: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 12_000; c.readTimeout = 20_000
        c.setRequestProperty("User-Agent", "PJPlayer/1.0 (Android music player)")
        if (c.responseCode !in 200..299) error("HTTP ${c.responseCode}")
        return c
    }

    private fun text(url: String) = open(url).inputStream.bufferedReader().use { it.readText() }
    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun clean(t: String) = t
        .replace(Regex("\\s*[\\(\\[][^\\)\\]]*[\\)\\]]"), "")
        .replace(Regex("\\.(mp3|m4a|flac|wav|ogg|opus|aac)$", RegexOption.IGNORE_CASE), "")
        .replace('_', ' ').trim()

    private fun artistKnown(a: String) = a.isNotBlank() && !a.contains("unknown", true) && !a.contains("various", true)

    suspend fun search(title: String, artist: String): List<WebTrack> = withContext(Dispatchers.IO) {
        val t = clean(title)
        val out = ArrayList<WebTrack>()
        runCatching { out += itunes(t + if (artistKnown(artist)) " $artist" else "") }
        if (out.size < 3) runCatching { out += musicBrainz(t, if (artistKnown(artist)) artist else "") }
        out
    }

    suspend fun image(url: String): ByteArray? = withContext(Dispatchers.IO) {
        runCatching { open(url).inputStream.use { it.readBytes() } }.getOrNull()
    }

    private fun itunes(q: String): List<WebTrack> {
        val arr = JSONObject(text("https://itunes.apple.com/search?term=${enc(q)}&entity=song&limit=6")).optJSONArray("results") ?: return emptyList()
        return (0 until arr.length()).map { arr.getJSONObject(it) }.map {
            WebTrack(
                it.optString("trackName"), it.optString("artistName"), it.optString("collectionName"),
                it.optString("primaryGenreName"), it.optString("releaseDate").take(4),
                it.optString("artworkUrl100").replace("100x100bb", if (Prefs.artHiRes) "1500x1500bb" else "600x600bb"), "iTunes",
            )
        }.filter { it.title.isNotBlank() }
    }

    private fun musicBrainz(title: String, artist: String): List<WebTrack> {
        val query = "recording:\"$title\"" + if (artist.isNotBlank()) " AND artist:\"$artist\"" else ""
        val arr = JSONObject(text("https://musicbrainz.org/ws/2/recording/?query=${enc(query)}&fmt=json&limit=5")).optJSONArray("recordings") ?: return emptyList()
        return (0 until arr.length()).map { arr.getJSONObject(it) }.map { r ->
            val credit = r.optJSONArray("artist-credit")?.optJSONObject(0)?.optString("name").orEmpty()
            val rel = r.optJSONArray("releases")?.optJSONObject(0)
            val tags: JSONArray? = r.optJSONArray("tags")
            val genre = if (tags != null && tags.length() > 0) tags.getJSONObject(0).optString("name").replaceFirstChar { it.uppercase() } else ""
            WebTrack(
                r.optString("title"), credit, rel?.optString("title").orEmpty(), genre,
                rel?.optString("date").orEmpty().take(4),
                rel?.optString("id")?.takeIf { it.isNotBlank() }?.let { "https://coverartarchive.org/release/$it/front-500" }.orEmpty(),
                "MusicBrainz",
            )
        }.filter { it.title.isNotBlank() }
    }
}

@Composable
fun TagEditorDialog(item: AudioItem, onDismiss: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    val saved = remember { MusicTags.get(item.id) }
    var title by remember { mutableStateOf(item.title) }
    var artist by remember { mutableStateOf(item.artist) }
    var album by remember { mutableStateOf(item.album) }
    var genre by remember { mutableStateOf(saved?.genre ?: item.genre) }
    var year by remember { mutableStateOf(saved?.year ?: "") }
    var artBytes by remember { mutableStateOf<ByteArray?>(null) }
    var preview by remember { mutableStateOf<Bitmap?>(null) }
    var results by remember { mutableStateOf<List<WebTrack>?>(null) }
    var searching by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    var pendingWrite by remember { mutableStateOf<(() -> Unit)?>(null) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        if (r.resultCode == Activity.RESULT_OK) pendingWrite?.invoke()
        else {
            Toast.makeText(ctx, "Permission denied — saved inside PJ Player only", Toast.LENGTH_LONG).show()
            saving = false; onDismiss()
        }
    }

    LaunchedEffect(item.id) {
        val (g, y) = withContext(Dispatchers.IO) { TagWriter.genreYear(ctx, item.uri) }
        if (genre.isBlank()) genre = g
        if (year.isBlank()) year = y
    }
    // repair text like "â€¦" that was saved with the wrong encoding
    LaunchedEffect(item.id) {
        if ("â€" in title) runCatching { String(title.toByteArray(charset("windows-1252")), Charsets.UTF_8) }.onSuccess { title = it }
    }
    LaunchedEffect(item.id) { preview = withContext(Dispatchers.IO) { loadAudioArt(ctx, item, 300) } }

    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) scope.launch {
            val b = withContext(Dispatchers.IO) {
                runCatching { ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()?.let { MusicTags.normalizeArt(it) }
            }
            if (b != null) { artBytes = b; preview = BitmapFactory.decodeByteArray(b, 0, b.size) }
            else Toast.makeText(ctx, "Couldn't read that image", Toast.LENGTH_SHORT).show()
        }
    }

    fun applyWeb(w: WebTrack) {
        title = w.title; artist = w.artist
        if (w.album.isNotBlank()) album = w.album
        if (w.genre.isNotBlank()) genre = w.genre
        if (w.year.isNotBlank()) year = w.year
        if (w.artUrl.isNotBlank()) scope.launch {
            val b = MusicWeb.image(w.artUrl)?.let { MusicTags.normalizeArt(it) }
            if (b != null) { artBytes = b; preview = BitmapFactory.decodeByteArray(b, 0, b.size) }
        }
        results = null
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Song details") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.size(96.dp).clip(RoundedCornerShape(12.dp)).background(Pj.folder)) {
                        preview?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
                    }
                    Column(Modifier.padding(start = 12.dp)) {
                        TextButton({ picker.launch(arrayOf("image/*")) }) { Text("Pick album art") }
                        TextButton({
                            searching = true
                            scope.launch { results = runCatching { MusicWeb.search(title, artist) }.getOrDefault(emptyList()); searching = false }
                        }) { Text(if (searching) "Searching…" else "Find online") }
                    }
                }
                results?.let { list ->
                    if (list.isEmpty()) Text("No matches found online.", fontSize = 12.sp, color = Pj.dim)
                    list.forEach { w ->
                        Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp)).clickable { applyWeb(w) }.padding(8.dp)) {
                            Text(w.title, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                listOf(w.artist, w.album, w.genre, w.year).filter { it.isNotBlank() }.joinToString(" • ") + "  (${w.source})",
                                fontSize = 11.sp, color = Pj.dim, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
                OutlinedTextField(title, { title = it }, singleLine = true, label = { Text("Title") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(artist, { artist = it }, singleLine = true, label = { Text("Artist") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(album, { album = it }, singleLine = true, label = { Text("Album") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(genre, { genre = it }, singleLine = true, label = { Text("Genre") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(year, { year = it.filter { c -> c.isDigit() }.take(4) }, singleLine = true, label = { Text("Year") }, modifier = Modifier.fillMaxWidth())
                Text("Written into the audio file itself (Android may ask for permission once). A copy is also kept in PJ Player.", fontSize = 11.sp, color = Pj.dim)
            }
        },
        confirmButton = {
            TextButton(
                {
                    val tag = MusicTags.Tag(title.trim(), artist.trim(), album.trim(), genre.trim(), year.trim())
                    MusicTags.save(item.id, tag, artBytes)          // always keep it inside PJ Player too
                    saving = true
                    scope.launch {
                        val request = withContext(Dispatchers.IO) { TagWriter.accessRequest(ctx, item.uri) }
                        val doWrite: () -> Unit = {
                            scope.launch {
                                val err = MusicHub.whileReleased(item.id) {
                                    withContext(Dispatchers.IO) {
                                        TagWriter.write(ctx, item.uri, tag, artBytes).also { MusicTags.renameToTitle(ctx, item.uri, tag.title) }
                                    }
                                }
                                Toast.makeText(
                                    ctx,
                                    if (err == null) "Saved into the audio file" else "Couldn't edit the file ($err) — saved inside PJ Player",
                                    Toast.LENGTH_LONG,
                                ).show()
                                saving = false
                                onDismiss()
                            }
                        }
                        if (request != null) { pendingWrite = doWrite; permission.launch(IntentSenderRequest.Builder(request).build()) }
                        else doWrite()
                    }
                },
                enabled = !saving,
            ) { Text(if (saving) "Saving…" else "Save") }
        },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } },
    )
}
