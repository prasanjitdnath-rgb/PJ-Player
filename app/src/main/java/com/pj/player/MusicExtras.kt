package com.pj.player

import android.content.Context
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import coil.compose.AsyncImage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.net.URL
import java.net.URLEncoder

@Composable
fun AlbumArtSettings() {
    var art by remember { mutableStateOf(Prefs.artDownload) }
    var artist by remember { mutableStateOf(Prefs.artistImages) }
    var hi by remember { mutableStateOf(Prefs.artHiRes) }
    Text("Album Art", color = Pj.blue, fontWeight = FontWeight.Bold)
    SwitchRow("Download album art", "Search and download missing album art", art) { art = it; Prefs.artDownload = it; if (it) Prefs.artMissed = emptySet() }
    SwitchRow("Download artist images", "Shown when music is grouped by artist", artist) { artist = it; Prefs.artistImages = it }
    SwitchRow("High resolution", "Sharper downloads, more data and storage", hi) { hi = it; Prefs.artHiRes = it }
}

/** Fills in missing covers one by one (kept inside PJ Player, the files are not touched). */
suspend fun fetchMissingArt(ctx: Context, songs: List<AudioItem>) {
    fun key(s: String) = s.lowercase().substringBefore('(').filter { it.isLetterOrDigit() }
    for (song in songs) {
        if (song.id.toString() in Prefs.artMissed || withContext(Dispatchers.IO) { loadAudioArt(ctx, song, 200) } != null) continue
        val hit = runCatching { MusicWeb.search(song.title, song.artist) }.getOrNull() ?: continue
        // only accept a result whose title really matches, so wrong covers are not attached
        val url = hit.firstOrNull { it.artUrl.isNotBlank() && key(it.title) == key(song.title) }?.artUrl
        val bytes = url?.let { MusicWeb.image(it) }?.let { MusicTags.normalizeArt(it) }
        if (bytes != null) MusicTags.save(song.id, MusicTags.get(song.id) ?: MusicTags.Tag(), bytes)
        else Prefs.artMissed = Prefs.artMissed + song.id.toString()
    }
}

private val artistUrls = HashMap<String, String>()

@Composable
fun ArtistImage(name: String, modifier: Modifier) {
    val url by produceState(artistUrls[name].orEmpty(), name) {
        if (value.isEmpty()) value = withContext(Dispatchers.IO) {
            runCatching {
                val first = name.split('&', ',')[0].trim()
                val json = URL("https://api.deezer.com/search/artist?limit=1&q=" + URLEncoder.encode(first, "UTF-8")).readText()
                JSONObject(json).getJSONArray("data").getJSONObject(0).getString(if (Prefs.artHiRes) "picture_xl" else "picture_medium")
            }.getOrDefault("")
        }.also { if (it.isNotEmpty()) artistUrls[name] = it }
    }
    if (url.isNotEmpty()) AsyncImage(url, name, modifier, contentScale = ContentScale.Crop)
}
