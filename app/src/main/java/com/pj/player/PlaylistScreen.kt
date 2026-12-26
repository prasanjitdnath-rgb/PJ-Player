package com.pj.player

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.zIndex
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.launch

/** Full-screen play queue. Drag the handle up or down to change what plays next. */
@Composable
fun PlaylistScreen(player: ExoPlayer, close: () -> Unit) {
    val ids = remember { mutableStateListOf<String>().apply { repeat(player.mediaItemCount) { add(player.getMediaItemAt(it).mediaId) } } }
    val songs = remember { MusicHub.queue.associateBy { it.id.toString() } }
    var playing by remember { mutableStateOf(player.currentMediaItem?.mediaId) }
    var dragged by remember { mutableStateOf<String?>(null) }
    var offset by remember { mutableFloatStateOf(0f) }
    val row = with(LocalDensity.current) { 64.dp.toPx() }
    val list = rememberLazyListState(maxOf(0, ids.indexOf(playing)))
    val scope = rememberCoroutineScope()

    Dialog(close, DialogProperties(usePlatformDefaultWidth = false)) {
        Surface(Modifier.fillMaxSize(), color = Color(0xFF0E0C18)) {
            Column(Modifier.safeDrawingPadding()) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(close) { Icon(Icons.Default.ArrowBack, "Back") }
                    Text("Play list (${ids.size})", fontSize = 20.sp)
                }
                LazyColumn(Modifier.fillMaxSize(), state = list) {
                    items(ids, key = { it }) { id ->
                        val song = songs[id] ?: MusicHub.queue.firstOrNull { it.id.toString() == id }
                        val moving = dragged == id
                        Row(
                            Modifier.fillMaxWidth().height(64.dp).zIndex(if (moving) 1f else 0f)
                                .graphicsLayer { translationY = if (moving) offset else 0f }
                                .background(if (moving) Color(0xFF2A2450) else Color(0xFF0E0C18))
                                .clickable { player.seekTo(ids.indexOf(id), 0L); player.play(); playing = id }
                                .padding(start = 16.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            song?.let { AudioThumb(it, Modifier.size(48.dp).clip(RoundedCornerShape(8.dp))) }
                            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                Text(song?.title ?: "Song", maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (id == playing) Pj.blue else Color.White)
                                Text(song?.artist.orEmpty(), fontSize = 12.sp, color = Pj.dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            IconButton({ if (MusicHub.remove(id.toLong())) ids.remove(id) }) { Icon(Icons.Default.Close, "Remove", tint = Pj.dim) }
                            Box(
                                Modifier.size(56.dp).pointerInput(id) {
                                    detectDragGestures(
                                        onDragStart = { dragged = id; offset = 0f; player.shuffleModeEnabled = false },
                                        onDragEnd = { dragged = null; offset = 0f },
                                        onDragCancel = { dragged = null; offset = 0f },
                                    ) { change, amount ->
                                        change.consume()
                                        offset += amount.y
                                        var from = ids.indexOf(id)
                                        while (offset > row / 2 && from < ids.lastIndex) {
                                            player.moveMediaItem(from, from + 1); ids.add(from + 1, ids.removeAt(from)); offset -= row; from++
                                        }
                                        while (offset < -row / 2 && from > 0) {
                                            player.moveMediaItem(from, from - 1); ids.add(from - 1, ids.removeAt(from)); offset += row; from--
                                        }
                                        // scroll the list when the finger reaches its top or bottom
                                        val info = list.layoutInfo
                                        val item = info.visibleItemsInfo.firstOrNull { it.key == id }
                                        if (item != null) {
                                            if (item.offset + offset < row / 2) scope.launch { list.scrollBy(-row / 4) }
                                            else if (item.offset + offset > info.viewportEndOffset - row * 1.5f) scope.launch { list.scrollBy(row / 4) }
                                        }
                                    }
                                },
                                Alignment.Center,
                            ) { Icon(Icons.Default.DragHandle, "Drag to reorder", tint = Pj.dim) }
                        }
                    }
                }
            }
        }
    }
}
