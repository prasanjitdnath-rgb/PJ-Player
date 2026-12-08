package com.pj.player

import android.Manifest
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color as AColor
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Bundle
import android.util.LruCache
import android.util.Size
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

private val Accent = Color(0xFF22D3EE)
private val FolderGray = Color(0xFF3A3F4B)

/** Launcher screen: every local folder that contains videos (MX Player "Folders" style). */
class LibraryActivity : ComponentActivity() {
    private var refresh by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AColor.TRANSPARENT),
        )
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary = Accent, background = Color.Black, surface = Color.Black)) {
                LibraryApp(refresh) { list, item ->
                    PlaybackQueue.items = list
                    startActivity(
                        Intent(this, VideoPlayerActivity::class.java).setData(item.uri).putExtra("title", item.name)
                    )
                }
            }
        }
    }

    override fun onResume() { super.onResume(); refresh++ }
}

@Composable
private fun LibraryApp(refresh: Int, onPlay: (List<VideoItem>, VideoItem) -> Unit) {
    val ctx = LocalContext.current
    val perm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_EXTERNAL_STORAGE
    var granted by remember { mutableStateOf(ContextCompat.checkSelfPermission(ctx, perm) == android.content.pm.PackageManager.PERMISSION_GRANTED) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted = it }
    LaunchedEffect(Unit) { if (!granted) launcher.launch(perm) }

    var folders by remember { mutableStateOf<List<VideoFolder>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var openId by remember { mutableStateOf<Long?>(null) }
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }

    LaunchedEffect(granted, refresh) {
        if (!granted) { loading = false; return@LaunchedEffect }
        loading = folders.isEmpty()
        folders = withContext(Dispatchers.IO) { VideoRepository.load(ctx) }
        loading = false
    }

    val open = folders.firstOrNull { it.id == openId }
    BackHandler(enabled = open != null || searching) {
        if (searching) { searching = false; query = "" } else openId = null
    }

    Column(Modifier.fillMaxSize().background(Color.Black).statusBarsPadding()) {
        when {
            open != null -> VideoListScreen(open, onBack = { openId = null }, onPlay = onPlay)
            else -> {
                // ---- header ----
                Row(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp), verticalAlignment = Alignment.CenterVertically) {
                    if (searching) {
                        IconButton({ searching = false; query = "" }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Close search") }
                        TextField(
                            query, { query = it }, Modifier.weight(1f), singleLine = true,
                            placeholder = { Text("Search folders & videos") },
                            colors = TextFieldDefaults.colors(
                                focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent,
                                focusedIndicatorColor = Accent,
                            ),
                        )
                    } else {
                        Text("Folders", fontSize = 28.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                        IconButton({ searching = true }) { Icon(Icons.Default.Search, "Search") }
                    }
                }

                when {
                    !granted -> Message("Allow video access to list your folders") {
                        Button({ launcher.launch(perm) }) { Text("Grant permission") }
                    }
                    loading -> Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator(color = Accent) }
                    folders.isEmpty() -> Message("No videos found on this device") {}
                    else -> {
                        val q = query.trim()
                        val shownFolders = if (q.isEmpty()) folders else folders.filter { it.name.contains(q, true) }
                        val shownVideos = if (q.isEmpty()) emptyList()
                        else folders.flatMap { f -> f.videos.filter { it.name.contains(q, true) }.map { f to it } }
                        LazyColumn(contentPadding = PaddingValues(bottom = 24.dp), modifier = Modifier.navigationBarsPadding()) {
                            items(shownFolders, key = { it.id }) { f -> FolderRow(f) { openId = f.id } }
                            items(shownVideos, key = { "v${it.second.id}" }) { (f, v) ->
                                VideoRow(v) { onPlay(f.videos, v) }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun Message(text: String, action: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize().padding(32.dp), Arrangement.Center, Alignment.CenterHorizontally) {
        Text(text, color = Color.White.copy(alpha = 0.7f))
        Spacer(Modifier.height(16.dp))
        action()
    }
}

@Composable
private fun FolderRow(f: VideoFolder, onClick: () -> Unit) {
    val n = f.name.lowercase()
    val badgeIcon = when {
        "camera" in n -> Icons.Default.CameraAlt
        "whatsapp" in n -> Icons.AutoMirrored.Filled.Chat
        "download" in n -> Icons.Default.Download
        else -> null
    }
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(76.dp), contentAlignment = Alignment.Center) {
            Icon(Icons.Default.Folder, null, tint = FolderGray, modifier = Modifier.size(72.dp))
            badgeIcon?.let { Icon(it, null, tint = Color.White.copy(alpha = 0.3f), modifier = Modifier.size(28.dp).offset(y = 4.dp)) }
            val fresh = f.newCount
            if (fresh > 0) {
                Box(
                    Modifier.align(Alignment.TopEnd).size(24.dp).clip(CircleShape).background(Color(0xFFE5445B)),
                    contentAlignment = Alignment.Center,
                ) { Text("$fresh", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold) }
            }
        }
        Spacer(Modifier.width(18.dp))
        Column {
            Text(f.name, fontSize = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${f.videos.size} video${if (f.videos.size == 1) "" else "s"}", fontSize = 14.sp, color = Color.White.copy(alpha = 0.7f))
        }
    }
}

@Composable
private fun VideoListScreen(folder: VideoFolder, onBack: () -> Unit, onPlay: (List<VideoItem>, VideoItem) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
        Column(Modifier.weight(1f)) {
            Text(folder.name, fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text("${folder.videos.size} videos", fontSize = 12.sp, color = Color.White.copy(alpha = 0.6f))
        }
    }
    LazyColumn(contentPadding = PaddingValues(bottom = 24.dp), modifier = Modifier.navigationBarsPadding()) {
        items(folder.videos, key = { it.id }) { v -> VideoRow(v) { onPlay(folder.videos, v) } }
    }
}

@Composable
private fun VideoRow(v: VideoItem, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        VideoThumb(v, Modifier.width(128.dp).height(72.dp).clip(RoundedCornerShape(8.dp)))
        Spacer(Modifier.width(14.dp))
        Column {
            Text(v.name, fontSize = 15.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            Spacer(Modifier.height(4.dp))
            val date = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date(v.dateAdded * 1000))
            Text("${fmtSize(v.size)} • $date", fontSize = 12.sp, color = Color.White.copy(alpha = 0.6f))
        }
    }
}

private object ThumbCache : LruCache<Long, Bitmap>(96)

@Composable
private fun VideoThumb(v: VideoItem, modifier: Modifier) {
    val ctx = LocalContext.current
    var bmp by remember(v.id) { mutableStateOf(ThumbCache.get(v.id)) }
    LaunchedEffect(v.id) {
        if (bmp == null) {
            bmp = withContext(Dispatchers.IO) { loadThumb(ctx, v) }?.also { ThumbCache.put(v.id, it) }
        }
    }
    Box(modifier.background(Color(0xFF1E232B))) {
        bmp?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop) }
        Text(
            fmtDur(v.durationMs), color = Color.White, fontSize = 11.sp,
            modifier = Modifier.align(Alignment.BottomEnd).padding(4.dp).clip(RoundedCornerShape(4.dp))
                .background(Color.Black.copy(alpha = 0.7f)).padding(horizontal = 5.dp, vertical = 1.dp),
        )
    }
}

private fun loadThumb(ctx: Context, v: VideoItem): Bitmap? = runCatching {
    if (Build.VERSION.SDK_INT >= 29) ctx.contentResolver.loadThumbnail(v.uri, Size(320, 180), null)
    else {
        val r = MediaMetadataRetriever()
        try { r.setDataSource(ctx, v.uri); r.getFrameAtTime(1_000_000) } finally { r.release() }
    }
}.getOrNull()

private fun fmtDur(ms: Long): String {
    val s = ms / 1000
    return if (s >= 3600) "%d:%02d:%02d".format(s / 3600, (s / 60) % 60, s % 60) else "%d:%02d".format(s / 60, s % 60)
}

private fun fmtSize(b: Long): String = when {
    b >= 1L shl 30 -> "%.2f GB".format(b / (1L shl 30).toDouble())
    b >= 1L shl 20 -> "%.1f MB".format(b / (1L shl 20).toDouble())
    else -> "${b / 1024} KB"
}
