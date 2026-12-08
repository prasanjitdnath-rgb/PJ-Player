package com.pj.player

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color as AColor
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.Chat
import androidx.compose.material.icons.automirrored.filled.HelpOutline
import androidx.compose.material.icons.automirrored.filled.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date

/** Launcher: Folders (local videos) + Music tabs, Favorites, hub (settings & tools). */
class LibraryActivity : ComponentActivity() {
    private var refresh by mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AColor.TRANSPARENT),
        )
        setContent { PjTheme { LibraryApp(refresh) } }
    }

    override fun onResume() { super.onResume(); refresh++ }
}

private sealed interface Dest {
    data object Home : Dest
    data class Folder(val id: Long) : Dest
    data object Favorites : Dest
    data object Hub : Dest
    data object Settings : Dest
}

@Composable
private fun LibraryApp(refresh: Int) {
    val ctx = LocalContext.current
    val videoPerm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO else Manifest.permission.READ_EXTERNAL_STORAGE
    val audioPerm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_AUDIO else Manifest.permission.READ_EXTERNAL_STORAGE
    fun has(p: String) = ContextCompat.checkSelfPermission(ctx, p) == PackageManager.PERMISSION_GRANTED
    var videoOk by remember { mutableStateOf(has(videoPerm)) }
    var audioOk by remember { mutableStateOf(has(audioPerm)) }
    val perms = remember {
        buildList {
            add(videoPerm); if (audioPerm != videoPerm) add(audioPerm)
            if (Build.VERSION.SDK_INT >= 33) add(Manifest.permission.POST_NOTIFICATIONS)
        }.toTypedArray()
    }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        videoOk = has(videoPerm); audioOk = has(audioPerm)
    }
    LaunchedEffect(Unit) { if (!videoOk || !audioOk) launcher.launch(perms) }

    var folders by remember { mutableStateOf<List<VideoFolder>>(emptyList()) }
    var songs by remember { mutableStateOf<List<AudioItem>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    LaunchedEffect(videoOk, audioOk, refresh) {
        loading = folders.isEmpty()
        withContext(Dispatchers.IO) {
            if (videoOk) folders = VideoRepository.load(ctx)
            if (audioOk) songs = AudioRepository.load(ctx)
        }
        loading = false
    }

    var dest by remember { mutableStateOf<Dest>(Dest.Home) }
    var tab by remember { mutableIntStateOf(if (Prefs.videosDefault) 0 else Prefs.lastTab) }
    BackHandler(enabled = dest !is Dest.Home) { dest = Dest.Home }

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding()) {
        when (val d = dest) {
            Dest.Home -> HomeScreen(
                folders, songs, loading, videoOk, audioOk, tab,
                onTab = { tab = it; Prefs.lastTab = it },
                openFolder = { dest = Dest.Folder(it) },
                onFavorites = { dest = Dest.Favorites },
                onHub = { dest = Dest.Hub },
                requestPerm = { launcher.launch(perms) },
            )
            is Dest.Folder -> {
                val f = folders.firstOrNull { it.id == d.id }
                if (f == null) dest = Dest.Home
                else VideoListScreen(f.name, f.videos, { dest = Dest.Home }, { dest = Dest.Favorites })
            }
            Dest.Favorites -> VideoListScreen(
                "Favorites", folders.flatMap { it.videos }.filter { it.id in Prefs.favorites }, { dest = Dest.Home }, null,
            )
            Dest.Hub -> HubScreen(
                onBack = { dest = Dest.Home },
                openFavorites = { dest = Dest.Favorites },
                openMusic = { tab = 1; Prefs.lastTab = 1; dest = Dest.Home },
                openDownloads = {
                    val f = folders.firstOrNull { it.name.equals("Download", true) || it.name.equals("Downloads", true) }
                    if (f != null) dest = Dest.Folder(f.id) else Toast.makeText(ctx, "No videos in Downloads", Toast.LENGTH_SHORT).show()
                },
                openSettings = { dest = Dest.Settings },
            )
            Dest.Settings -> SettingsScreen { dest = Dest.Hub }
        }
    }
}

// ------------------------------------------------------------------ Home (Folders / Music)
@Composable
private fun HomeScreen(
    folders: List<VideoFolder>, songs: List<AudioItem>, loading: Boolean, videoOk: Boolean, audioOk: Boolean,
    tab: Int, onTab: (Int) -> Unit, openFolder: (Long) -> Unit, onFavorites: () -> Unit, onHub: () -> Unit,
    requestPerm: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f)) {
            if (tab == 0) FoldersTab(folders, loading, videoOk, openFolder, onFavorites, onHub, requestPerm)
            else MusicTab(songs, loading, audioOk, requestPerm)
        }
        NavigationBar(containerColor = Pj.card) {
            NavigationBarItem(tab == 0, { onTab(0) }, { Icon(Icons.Default.VideoLibrary, null) }, label = { Text("Videos") })
            NavigationBarItem(tab == 1, { onTab(1) }, { Icon(Icons.Default.MusicNote, null) }, label = { Text("Music") })
        }
    }
}

@Composable
private fun FoldersTab(
    folders: List<VideoFolder>, loading: Boolean, videoOk: Boolean,
    openFolder: (Long) -> Unit, onFavorites: () -> Unit, onHub: () -> Unit, requestPerm: () -> Unit,
) {
    val ctx = LocalContext.current
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var grid by remember { mutableStateOf(Prefs.gridMode) }
    BackHandler(enabled = searching) { searching = false; query = "" }

    val last = folders.firstNotNullOfOrNull { f -> f.videos.firstOrNull { it.id == Prefs.lastVideoId }?.let { f to it } }

    Box(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                if (searching) {
                    IconButton({ searching = false; query = "" }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Close search") }
                    SearchField(query, { query = it }, "Search folders & videos", Modifier.weight(1f))
                } else {
                    Text("Folders", fontSize = 30.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    HeaderIcon(Icons.Default.Favorite, "Favorites", Pj.red, onFavorites)
                    HeaderIcon(Icons.Default.Search, "Search") { searching = true }
                    HeaderIcon(if (grid) Icons.Default.ViewAgenda else Icons.Default.GridView, "Layout") {
                        grid = !grid; Prefs.gridMode = grid
                    }
                    Box(
                        Modifier.padding(start = 4.dp).size(40.dp).clip(CircleShape).background(Pj.brand).clickable(onClick = onHub),
                        Alignment.Center,
                    ) { Icon(Icons.Default.Person, "Menu", tint = Color.White) }
                }
            }
            when {
                !videoOk -> Message("Allow video access to list your folders") { Button(requestPerm) { Text("Grant permission") } }
                loading -> Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator(color = Pj.blue) }
                folders.isEmpty() -> Message("No videos found on this device") {}
                else -> {
                    val q = query.trim()
                    val shownFolders = if (q.isEmpty()) folders else folders.filter { it.name.contains(q, true) }
                    val hits = if (q.isEmpty()) emptyList() else folders.flatMap { f -> f.videos.filter { it.name.contains(q, true) }.map { f to it } }
                    if (grid && q.isEmpty()) {
                        LazyVerticalGrid(GridCells.Fixed(2), contentPadding = PaddingValues(12.dp, 0.dp, 12.dp, 96.dp)) {
                            gridItems(shownFolders, key = { it.id }) { f -> FolderCard(f, f.id == last?.first?.id) { openFolder(f.id) } }
                        }
                    } else {
                        LazyColumn(contentPadding = PaddingValues(bottom = 96.dp)) {
                            items(shownFolders, key = { it.id }) { f -> FolderRow(f, f.id == last?.first?.id) { openFolder(f.id) } }
                            items(hits, key = { "v${it.second.id}" }) { (f, v) ->
                                VideoRow(v, onMenuPlayDub = { playVideo(ctx, f.videos, v, true) }) { playVideo(ctx, f.videos, v) }
                            }
                        }
                    }
                }
            }
        }
        if (last != null && !searching) {
            Box(
                Modifier.align(Alignment.BottomEnd).padding(20.dp).size(72.dp).clip(CircleShape).background(Pj.blue)
                    .clickable { playVideo(ctx, last.first.videos, last.second) },
                Alignment.Center,
            ) { Icon(Icons.Default.PlayArrow, "Resume last played", tint = Color.White, modifier = Modifier.size(44.dp)) }
        }
    }
}

@Composable
private fun SearchField(value: String, onChange: (String) -> Unit, hint: String, modifier: Modifier) {
    TextField(
        value, onChange, modifier, singleLine = true, placeholder = { Text(hint) },
        colors = TextFieldDefaults.colors(
            focusedContainerColor = Color.Transparent, unfocusedContainerColor = Color.Transparent, focusedIndicatorColor = Pj.blue,
        ),
    )
}

@Composable
private fun Message(text: String, action: @Composable () -> Unit) {
    Column(Modifier.fillMaxSize().padding(32.dp), Arrangement.Center, Alignment.CenterHorizontally) {
        Text(text, color = Pj.dim)
        Spacer(Modifier.height(16.dp))
        action()
    }
}

@Composable
private fun FolderIcon(f: VideoFolder, size: androidx.compose.ui.unit.Dp) {
    val n = f.name.lowercase()
    val badge = when {
        "camera" in n -> Icons.Default.CameraAlt
        "whatsapp" in n -> Icons.AutoMirrored.Filled.Chat
        "download" in n -> Icons.Default.Download
        "screen" in n -> Icons.Default.Smartphone
        else -> null
    }
    Box(Modifier.size(size + 4.dp), Alignment.Center) {
        Icon(Icons.Default.Folder, null, tint = Pj.folder, modifier = Modifier.size(size))
        badge?.let { Icon(it, null, tint = Color.White.copy(alpha = 0.3f), modifier = Modifier.size(size * 0.38f).offset(y = 4.dp)) }
        if (f.newCount > 0) {
            Box(Modifier.align(Alignment.TopEnd).size(24.dp).clip(CircleShape).background(Pj.red), Alignment.Center) {
                Text("${f.newCount}", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
            }
        }
    }
}

@Composable
private fun FolderRow(f: VideoFolder, highlight: Boolean, onClick: () -> Unit) {
    Row(
        Modifier.fillMaxWidth().clickable(onClick = onClick).padding(horizontal = 20.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        FolderIcon(f, 72.dp)
        Spacer(Modifier.width(18.dp))
        Column {
            Text(f.name, fontSize = 18.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (highlight) Pj.blue else Color.Unspecified)
            Text("${f.videos.size} video${if (f.videos.size == 1) "" else "s"}", fontSize = 14.sp, color = Pj.dim)
        }
    }
}

@Composable
private fun FolderCard(f: VideoFolder, highlight: Boolean, onClick: () -> Unit) {
    Column(Modifier.padding(6.dp).clip(RoundedCornerShape(16.dp)).clickable(onClick = onClick).padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        FolderIcon(f, 88.dp)
        Text(f.name, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (highlight) Pj.blue else Color.Unspecified)
        Text("${f.videos.size} videos", fontSize = 12.sp, color = Pj.dim)
    }
}

// ------------------------------------------------------------------ Video list (folder / favorites)
@Composable
private fun VideoListScreen(title: String, videos: List<VideoItem>, onBack: () -> Unit, onFavorites: (() -> Unit)?) {
    val ctx = LocalContext.current
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var grid by remember { mutableStateOf(Prefs.gridMode) }
    val shown = if (query.isBlank()) videos else videos.filter { it.name.contains(query.trim(), true) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 12.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            if (searching) SearchField(query, { query = it }, "Search videos", Modifier.weight(1f))
            else Text(title, fontSize = 24.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(start = 6.dp))
            if (!searching) {
                onFavorites?.let { HeaderIcon(Icons.Default.Favorite, "Favorites", Pj.red, it) }
                HeaderIcon(Icons.Default.Search, "Search") { searching = true }
                HeaderIcon(if (grid) Icons.Default.ViewAgenda else Icons.Default.GridView, "Layout") { grid = !grid; Prefs.gridMode = grid }
            } else IconButton({ searching = false; query = "" }) { Icon(Icons.Default.Close, "Close") }
        }
        if (shown.isEmpty()) Message(if (videos.isEmpty()) "Nothing here yet" else "No matches") {}
        else if (grid) {
            LazyVerticalGrid(GridCells.Fixed(2), contentPadding = PaddingValues(10.dp, 0.dp, 10.dp, 24.dp)) {
                gridItems(shown, key = { it.id }) { v ->
                    Column(Modifier.padding(6.dp).clickable { playVideo(ctx, videos, v) }) {
                        VideoThumb(v, Modifier.fillMaxWidth().aspectRatio(16 / 9f).clip(RoundedCornerShape(10.dp)))
                        Text(v.name, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp))
                    }
                }
            }
        } else {
            LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                items(shown, key = { it.id }) { v ->
                    VideoRow(v, onMenuPlayDub = { playVideo(ctx, videos, v, true) }) { playVideo(ctx, videos, v) }
                }
            }
        }
    }
}

@Composable
private fun VideoRow(v: VideoItem, onMenuPlayDub: () -> Unit, onPlay: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf(false) }
    val fav = v.id in Prefs.favorites
    Row(Modifier.fillMaxWidth().clickable(onClick = onPlay).padding(start = 16.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        VideoThumb(v, Modifier.width(156.dp).height(88.dp).clip(RoundedCornerShape(10.dp)))
        Spacer(Modifier.width(16.dp))
        Column(Modifier.weight(1f)) {
            Text(v.name, fontSize = 16.sp, maxLines = 2, overflow = TextOverflow.Ellipsis)
            val fresh = System.currentTimeMillis() / 1000 - v.dateAdded < 86_400
            Text(
                fmtSize(v.size) + if (fresh) "  •  NEW" else "", fontSize = 12.sp,
                color = if (fresh) Pj.blue else Pj.dim, modifier = Modifier.padding(top = 4.dp),
            )
        }
        Box {
            IconButton({ menu = true }) { Icon(Icons.Default.MoreVert, "More") }
            DropdownMenu(menu, { menu = false }) {
                DropdownMenuItem(text = { Text("Play") }, onClick = { menu = false; onPlay() })
                DropdownMenuItem(text = { Text("Auto Dub (CJK → Hindi) & play") }, onClick = { menu = false; onMenuPlayDub() })
                DropdownMenuItem(text = { Text(if (fav) "Remove from favorites" else "Add to favorites") }, onClick = { menu = false; Prefs.toggleFavorite(v.id) })
                DropdownMenuItem(text = { Text("Details") }, onClick = { menu = false; info = true })
            }
        }
    }
    if (info) AlertDialog(
        onDismissRequest = { info = false },
        title = { Text(v.name, maxLines = 2, overflow = TextOverflow.Ellipsis) },
        text = {
            Text("Duration: ${fmtDur(v.durationMs)}\nSize: ${fmtSize(v.size)}\nAdded: ${DateFormat.getDateTimeInstance().format(Date(v.dateAdded * 1000))}")
        },
        confirmButton = { TextButton({ info = false }) { Text("Close") } },
    )
}

// ------------------------------------------------------------------ Music tab
@Composable
private fun MusicTab(songs: List<AudioItem>, loading: Boolean, audioOk: Boolean, requestPerm: () -> Unit) {
    val ctx = LocalContext.current
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (searching) {
                IconButton({ searching = false; query = "" }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Close") }
                SearchField(query, { query = it }, "Search songs", Modifier.weight(1f))
            } else {
                Text("Music", fontSize = 30.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                HeaderIcon(Icons.Default.Search, "Search") { searching = true }
            }
        }
        when {
            !audioOk -> Message("Allow audio access to list your music") { Button(requestPerm) { Text("Grant permission") } }
            loading -> Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator(color = Pj.blue) }
            songs.isEmpty() -> Message("No music found on this device") {}
            else -> {
                val list = songs.withIndex().filter { query.isBlank() || it.value.title.contains(query.trim(), true) || it.value.artist.contains(query.trim(), true) }
                LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
                    items(list, key = { it.value.id }) { (i, s) ->
                        Row(Modifier.fillMaxWidth().clickable { MusicHub.play(ctx, songs, i) }.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            AudioThumb(s, Modifier.size(56.dp).clip(RoundedCornerShape(10.dp)))
                            Spacer(Modifier.width(14.dp))
                            Column(Modifier.weight(1f)) {
                                Text(s.title, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(s.artist, fontSize = 13.sp, color = Pj.dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Text(fmtDur(s.durationMs), fontSize = 12.sp, color = Pj.dim)
                        }
                    }
                }
            }
        }
    }
}

// ------------------------------------------------------------------ Hub (tools & settings)
@Composable
private fun HubScreen(
    onBack: () -> Unit, openFavorites: () -> Unit, openMusic: () -> Unit, openDownloads: () -> Unit, openSettings: () -> Unit,
) {
    val ctx = LocalContext.current
    fun soon() = Toast.makeText(ctx, "Coming soon", Toast.LENGTH_SHORT).show()
    var videosDefault by remember { mutableStateOf(Prefs.videosDefault) }
    var dialog by remember { mutableStateOf("") }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).navigationBarsPadding()) {
        IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
        Spacer(Modifier.height(8.dp))
        HubCard {
            val tiles = listOf(
                Triple(Icons.Default.Download, "Downloads", openDownloads),
                Triple(Icons.Default.SwapHoriz, "File Transfer", ::soon),
                Triple(Icons.Default.Lock, "Private Folder", ::soon),
                Triple(Icons.AutoMirrored.Filled.PlaylistAdd, "Video Playlists", openFavorites),
                Triple(Icons.Default.Storage, "Media Manager", ::soon),
                Triple(Icons.Default.Computer, "Local Network", ::soon),
                Triple(Icons.Default.MusicNote, "Music Player", openMusic),
                Triple(Icons.Default.Cloud, "Cloud Drive", ::soon),
                Triple(Icons.Default.Delete, "Recycle Bin", ::soon),
            )
            tiles.chunked(3).forEach { row ->
                Row(Modifier.fillMaxWidth().padding(vertical = 10.dp)) {
                    row.forEach { (icon, label, action) ->
                        Column(Modifier.weight(1f).clickable { action() }.padding(4.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Icon(icon, label, tint = Pj.blue, modifier = Modifier.size(30.dp))
                            Spacer(Modifier.height(6.dp))
                            Text(label, fontSize = 13.sp, maxLines = 1)
                        }
                    }
                }
            }
        }
        Spacer(Modifier.height(14.dp))
        HubCard { HubRow(Icons.Default.FileDownload, "Status Saver", tint = Color(0xFF4CAF50), onClick = ::soon) }
        Spacer(Modifier.height(14.dp))
        HubCard {
            Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(Icons.Default.Bookmark, null, modifier = Modifier.padding(horizontal = 8.dp))
                Column(Modifier.weight(1f).padding(start = 8.dp)) {
                    Text("Make Videos Default", fontSize = 18.sp)
                    Text("Open Videos section on app launch", fontSize = 13.sp, color = Pj.dim)
                }
                Switch(videosDefault, { videosDefault = it; Prefs.videosDefault = it })
            }
            HubRow(Icons.Default.Checkroom, "App Theme") { dialog = "theme" }
            HubRow(Icons.Default.Settings, "Settings", onClick = openSettings)
            HubRow(Icons.Default.PictureInPictureAlt, "Custom Pop-up Play") { dialog = "popup" }
        }
        Spacer(Modifier.height(14.dp))
        HubCard {
            HubRow(Icons.Default.Gavel, "Legal") { dialog = "legal" }
            HubRow(Icons.AutoMirrored.Filled.HelpOutline, "Help") { dialog = "help" }
        }
        Spacer(Modifier.height(24.dp))
    }

    when (dialog) {
        "theme" -> {
            var amoled by remember { mutableStateOf(Prefs.amoled) }
            AlertDialog(
                onDismissRequest = { dialog = "" }, title = { Text("App Theme") },
                text = {
                    Column {
                        listOf(true to "AMOLED black", false to "Dark gray").forEach { (v, l) ->
                            Row(Modifier.fillMaxWidth().clickable { amoled = v; Prefs.setAmoled(v) }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(amoled == v, { amoled = v; Prefs.setAmoled(v) }); Text(l)
                            }
                        }
                    }
                },
                confirmButton = { TextButton({ dialog = "" }) { Text("Done") } },
            )
        }
        "popup" -> {
            var on by remember { mutableStateOf(Prefs.popupPlay) }
            AlertDialog(
                onDismissRequest = { dialog = "" }, title = { Text("Pop-up Play") },
                text = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Keep video playing in a floating window when you press Home", Modifier.weight(1f))
                        Switch(on, { on = it; Prefs.popupPlay = it })
                    }
                },
                confirmButton = { TextButton({ dialog = "" }) { Text("Done") } },
            )
        }
        "legal" -> InfoDialog("Legal", "PJ Player uses AndroidX Media3 (Apache 2.0), Vosk speech recognition (Apache 2.0), Google ML Kit on-device translation (ML Kit terms) and Android text-to-speech.\n\nYou are responsible for having the rights to any video you dub.") { dialog = "" }
        "help" -> InfoDialog("Help", "• Swipe left/right side: brightness / volume\n• Swipe horizontally: seek\n• Double-tap: ±10 s\n• Pinch: aspect modes\n• Auto Dub (video screen → translate button): Chinese / Japanese / Korean → Hindi, offline. Download the pack once from the Auto Dub dialog.") { dialog = "" }
    }
}

@Composable
private fun InfoDialog(title: String, body: String, onDismiss: () -> Unit) {
    AlertDialog(onDismissRequest = onDismiss, title = { Text(title) }, text = { Text(body, fontSize = 14.sp) }, confirmButton = { TextButton(onDismiss) { Text("OK") } })
}

@Composable
private fun HubCard(content: @Composable ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(22.dp)).background(Pj.card).padding(horizontal = 12.dp, vertical = 4.dp), content = content)
}

@Composable
private fun HubRow(icon: ImageVector, label: String, tint: Color = Color.White, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = onClick).padding(vertical = 18.dp, horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = tint)
        Text(label, fontSize = 18.sp, modifier = Modifier.weight(1f).padding(start = 16.dp))
        Icon(Icons.AutoMirrored.Filled.KeyboardArrowRight, null, tint = Pj.dim)
    }
}

// ------------------------------------------------------------------ Settings
@Composable
private fun SettingsScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    var resume by remember { mutableStateOf(Prefs.resume) }
    var popup by remember { mutableStateOf(Prefs.popupPlay) }
    var sw by remember { mutableStateOf(Prefs.softwareDecoder) }
    var src by remember { mutableStateOf(Prefs.dubSrc) }
    var amoled by remember { mutableStateOf(Prefs.amoled) }
    var cacheMb by remember { mutableStateOf(dubCacheMb(ctx)) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).navigationBarsPadding()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            Text("Settings", fontSize = 24.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(8.dp))
        HubCard {
            SwitchRow("Resume playback", "Continue videos where you left off", resume) { resume = it; Prefs.resume = it }
            SwitchRow("Pop-up play", "Floating window when you press Home", popup) { popup = it; Prefs.popupPlay = it }
            SwitchRow("Software decoder by default", "Use if hardware decoding fails", sw) { sw = it; Prefs.softwareDecoder = it }
            SwitchRow("AMOLED black theme", "Pure black background", amoled) { amoled = it; Prefs.setAmoled(it) }
        }
        Spacer(Modifier.height(14.dp))
        HubCard {
            Column(Modifier.padding(12.dp)) {
                Text("Auto Dub — video language", fontSize = 18.sp)
                Text("Dubs into Hindi, fully offline", fontSize = 13.sp, color = Pj.dim)
                Row(Modifier.padding(top = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("zh" to "中文", "ja" to "日本語", "ko" to "한국어").forEach { (c, l) ->
                        FilterChip(src == c, { src = c; Prefs.dubSrc = c }, { Text(l) })
                    }
                }
            }
            HubRow(Icons.Default.Delete, "Clear dub cache ($cacheMb MB)") {
                File(ctx.cacheDir, "dub").deleteRecursively(); cacheMb = 0
                Toast.makeText(ctx, "Dub cache cleared", Toast.LENGTH_SHORT).show()
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

private fun dubCacheMb(ctx: android.content.Context): Long =
    File(ctx.cacheDir, "dub").walkTopDown().filter { it.isFile }.sumOf { it.length() } / (1024 * 1024)

@Composable
private fun SwitchRow(title: String, sub: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp, horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { Text(title, fontSize = 17.sp); Text(sub, fontSize = 13.sp, color = Pj.dim) }
        Switch(checked, onChange)
    }
}
