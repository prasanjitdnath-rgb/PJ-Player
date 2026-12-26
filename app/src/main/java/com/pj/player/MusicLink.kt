package com.pj.player

import android.net.Uri
import android.widget.Toast
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs

/** Play music from a direct link, a video link or a web page. */
@Composable
fun MusicLinkDialog(close: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var url by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    val recents = remember { mutableStateListOf<String>().apply { addAll(Prefs.recentUrls()) } }

    fun go(u: String) {
        val link = u.trim()
        if (busy || link.isEmpty()) return
        busy = true
        scope.launch {
            try {
                val f = WebMedia.resolveAudio(ctx, link)
                Prefs.addRecentUrl(link)
                // web songs get a negative id, so they never clash with files on the phone
                val id = -(abs(link.hashCode().toLong()) + 1)
                val art = if (f.art.isBlank()) null else withContext(Dispatchers.IO) {
                    runCatching { MusicWeb.image(f.art)?.let { MusicTags.normalizeArt(it) } }.getOrNull()
                }
                MusicTags.save(id, MusicTags.Tag(f.title, f.artist), art)
                MusicHub.play(ctx, listOf(AudioItem(id, Uri.parse(f.stream), f.title, f.artist, "Web", 0)), 0)
                close()
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                Toast.makeText(ctx, "No playable audio found at this link", Toast.LENGTH_LONG).show()
                busy = false
            }
        }
    }

    AlertDialog(
        onDismissRequest = close,
        title = { Text("Play from link") },
        text = {
            Column {
                OutlinedTextField(url, { url = it }, singleLine = true, label = { Text("Audio, video or page address") }, modifier = Modifier.fillMaxWidth())
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth().padding(top = 8.dp))
                recents.toList().forEach { r ->
                    Row(Modifier.fillMaxWidth().clickable { go(r) }, verticalAlignment = Alignment.CenterVertically) {
                        Text(r, Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                        IconButton({ Prefs.removeRecentUrl(r); recents.remove(r) }) { Icon(Icons.Default.Delete, "Delete", tint = Pj.dim) }
                    }
                }
            }
        },
        confirmButton = { TextButton({ go(url) }, enabled = !busy) { Text(if (busy) "Finding…" else "Play") } },
        dismissButton = { TextButton(close) { Text("Cancel") } },
    )
}
