package com.pj.player

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color as AColor
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.IntentSenderRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.items as gridItems
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/** Launcher: Folders (local videos) + Music tabs, Favorites, tools hub, settings. */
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
    data object Recycle : Dest
    data object Private : Dest
    data object Manager : Dest
    data object Network : Dest
    data object Transfer : Dest
    data object Status : Dest
}

/** Actions available from a video's ⋮ menu. */
private class LibActions(
    val ops: MediaOps,
    val share: (VideoItem) -> Unit,
    val hide: (VideoItem) -> Unit,
)

@Composable
private fun LibraryApp(refresh: Int) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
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
    val permLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        videoOk = has(videoPerm); audioOk = has(audioPerm)
    }
    LaunchedEffect(Unit) { if (!videoOk || !audioOk) permLauncher.launch(perms) }

    // ---- ask once for "Media management", so Android stops confirming every delete ----
    var askManage by remember { mutableStateOf(false) }
    LaunchedEffect(videoOk) {
        if (videoOk && Build.VERSION.SDK_INT >= 31 && !Prefs.askedManageMedia && !MediaStore.canManageMedia(ctx)) askManage = true
    }
    if (askManage) AlertDialog(
        onDismissRequest = { askManage = false; Prefs.askedManageMedia = true },
        title = { Text("Delete without a second popup") },
        text = { Text("Turn on “Media management” for PJ Player. The app will still ask you to confirm once.") },
        confirmButton = { TextButton({ askManage = false; Prefs.askedManageMedia = true; openManageMedia(ctx) }) { Text("Turn on") } },
        dismissButton = { TextButton({ askManage = false; Prefs.askedManageMedia = true }) { Text("Not now") } },
    )

    // ---- consent flow for rename / delete / trash ----
    var local by remember { mutableIntStateOf(0) }
    DisposableEffect(Unit) {   // reload by itself when files are added, renamed or deleted
        val handler = android.os.Handler(android.os.Looper.getMainLooper())
        val reload = Runnable { local++ }
        val observer = object : android.database.ContentObserver(handler) {
            override fun onChange(selfChange: Boolean) {
                handler.removeCallbacks(reload)
                handler.postDelayed(reload, 800)   // wait for a burst of changes to finish
            }
        }
        ctx.contentResolver.registerContentObserver(android.provider.MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, true, observer)
        ctx.contentResolver.registerContentObserver(android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI, true, observer)
        onDispose { handler.removeCallbacks(reload); ctx.contentResolver.unregisterContentObserver(observer) }
    }
    val holder = remember { arrayOfNulls<MediaOps>(1) }
    val sender = rememberLauncherForActivityResult(ActivityResultContracts.StartIntentSenderForResult()) { r ->
        holder[0]?.onResult(r.resultCode == Activity.RESULT_OK)
    }
    val ops = remember {
        MediaOps(
            ctx,
            { s -> sender.launch(IntentSenderRequest.Builder(s).build()) },
            { msg -> Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show(); local++ },
        ).also { holder[0] = it }
    }

    var pinFor by remember { mutableStateOf<VideoItem?>(null) }
    var moving by remember { mutableStateOf(false) }
    fun startHide(v: VideoItem) {
        scope.launch {
            moving = true
            val f = PrivateStore.copyIn(ctx, v)
            moving = false
            if (f == null) { Toast.makeText(ctx, "Couldn't copy the video", Toast.LENGTH_SHORT).show(); return@launch }
            ops.deleteForever(listOf(v), "Moved to Private Folder") {
                f.delete(); Toast.makeText(ctx, "Cancelled — nothing moved", Toast.LENGTH_SHORT).show()
            }
        }
    }
    val acts = remember {
        LibActions(
            ops,
            share = { v ->
                val i = Intent(Intent.ACTION_SEND).setType(v.mime.ifEmpty { "video/*" })
                    .putExtra(Intent.EXTRA_STREAM, v.uri).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                ctx.startActivity(Intent.createChooser(i, "Share video"))
            },
            hide = { v -> if (Prefs.hasPin()) startHide(v) else pinFor = v },
        )
    }

    // ---- Cloud Drive: system picker exposes Google Drive / Dropbox / OneDrive when installed ----
    val cloud = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            runCatching { ctx.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
            val name = runCatching {
                ctx.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { if (it.moveToFirst()) it.getString(0) else null }
            }.getOrNull() ?: "Cloud video"
            val item = VideoItem(-1, uri, name, 0, 0, 0)
            playVideo(ctx, listOf(item), item)
        }
    }

    var folders by remember { mutableStateOf<List<VideoFolder>>(emptyList()) }
    var songs by remember { mutableStateOf<List<AudioItem>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    LaunchedEffect(videoOk, audioOk, refresh, local, MusicRefresh.count) {
        loading = folders.isEmpty()
        withContext(Dispatchers.IO) {
            if (videoOk) folders = VideoRepository.load(ctx)
            if (audioOk) songs = AudioRepository.load(ctx)
        }
        loading = false
    }

    var dest by remember { mutableStateOf<Dest>(Dest.Home) }
    var tab by remember { mutableIntStateOf(if (Prefs.videosDefault) 0 else Prefs.lastTab) }
    BackHandler(enabled = dest !is Dest.Home) {
        dest = if (dest == Dest.Settings || dest == Dest.Recycle || dest == Dest.Manager) Dest.Hub else Dest.Home
    }

    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding()) {
        when (val d = dest) {
            Dest.Home -> HomeScreen(
                folders, songs, loading, videoOk, audioOk, tab, acts,
                onTab = { tab = it; Prefs.lastTab = it },
                openFolder = { dest = Dest.Folder(it) },
                onFavorites = { dest = Dest.Favorites },
                onHub = { dest = Dest.Hub },
                requestPerm = { permLauncher.launch(perms) },
            )
            is Dest.Folder -> {
                val f = folders.firstOrNull { it.id == d.id }
                if (f == null) dest = Dest.Home
                else VideoListScreen(f.name, f.videos, acts, { dest = Dest.Home }, { dest = Dest.Favorites })
            }
            Dest.Favorites -> VideoListScreen(
                "Favorites", folders.flatMap { it.videos }.filter { it.id in Prefs.favorites }, acts, { dest = Dest.Home }, null,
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
                go = { dest = it },
                openCloud = { cloud.launch(arrayOf("video/*")) },
            )
            Dest.Settings -> SettingsScreen { dest = Dest.Hub }
            Dest.Recycle -> RecycleScreen(ops, local) { dest = Dest.Hub }
            Dest.Private -> PrivateScreen { dest = Dest.Home }
            Dest.Manager -> MediaManagerScreen(folders, ops, { dest = Dest.Hub }, { dest = Dest.Recycle })
            Dest.Network -> NetworkScreen { dest = Dest.Home }
            Dest.Transfer -> TransferScreen { dest = Dest.Home }
            Dest.Status -> StatusScreen { dest = Dest.Home }
        }
        if (moving) Box(Modifier.fillMaxSize().background(Color(0x99000000)), Alignment.Center) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                CircularProgressIndicator(color = Pj.blue); Spacer(Modifier.height(12.dp)); Text("Moving to Private Folder…")
            }
        }
    }

    pinFor?.let { v ->
        PinSetupDialog(onDismiss = { pinFor = null }, onDone = { pinFor = null; startHide(v) })
    }
}

// ------------------------------------------------------------------ Home (Folders / Music)
@Composable
private fun HomeScreen(
    folders: List<VideoFolder>, songs: List<AudioItem>, loading: Boolean, videoOk: Boolean, audioOk: Boolean,
    tab: Int, acts: LibActions, onTab: (Int) -> Unit, openFolder: (Long) -> Unit, onFavorites: () -> Unit,
    onHub: () -> Unit, requestPerm: () -> Unit,
) {
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f)) {
            when (tab) {
                0 -> FoldersTab(folders, loading, videoOk, acts, openFolder, onFavorites, onHub, requestPerm)
                1 -> MusicTab(songs, loading, audioOk, requestPerm, acts.ops)
                else -> IptvTab()
            }
        }
        if (tab == 1) MusicMiniBar()
        NavigationBar(containerColor = Pj.card) {
            NavigationBarItem(tab == 0, { onTab(0) }, { Icon(Icons.Default.VideoLibrary, null) }, label = { Text("Videos") })
            NavigationBarItem(tab == 1, { onTab(1) }, { Icon(Icons.Default.MusicNote, null) }, label = { Text("Music") })
            NavigationBarItem(tab == 2, { onTab(2) }, { Icon(Icons.Default.LiveTv, null) }, label = { Text("IPTV") })
        }
    }
}

@Composable
private fun FoldersTab(
    folders: List<VideoFolder>, loading: Boolean, videoOk: Boolean, acts: LibActions,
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
                    Text("Folders", fontSize = 26.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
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
                                VideoRow(v, acts, onMenuPlayDub = { playVideo(ctx, f.videos, v, true) }) { playVideo(ctx, f.videos, v) }
                            }
                        }
                    }
                }
            }
        }
        if (last != null && !searching) {
            Box(
                Modifier.align(Alignment.BottomEnd).padding(16.dp).size(52.dp).clip(CircleShape).background(Pj.blue)
                    .clickable { playVideo(ctx, last.first.videos, last.second) },
                Alignment.Center,
            ) { Icon(Icons.Default.PlayArrow, "Resume last played", tint = Color.White, modifier = Modifier.size(30.dp)) }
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
private fun FolderIcon(f: VideoFolder, size: Dp) {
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
        FolderIcon(f, 56.dp)
        Spacer(Modifier.width(18.dp))
        Column {
            Text(f.name, fontSize = 16.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (highlight) Pj.blue else Color.Unspecified)
            Text("${f.videos.size} video${if (f.videos.size == 1) "" else "s"}", fontSize = 12.sp, color = Pj.dim)
        }
    }
}

@Composable
private fun FolderCard(f: VideoFolder, highlight: Boolean, onClick: () -> Unit) {
    Column(Modifier.padding(6.dp).clip(RoundedCornerShape(16.dp)).clickable(onClick = onClick).padding(10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        FolderIcon(f, 72.dp)
        Text(f.name, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (highlight) Pj.blue else Color.Unspecified)
        Text("${f.videos.size} videos", fontSize = 12.sp, color = Pj.dim)
    }
}

// ------------------------------------------------------------------ Video list (folder / favorites)
@Composable
private fun VideoListScreen(title: String, videos: List<VideoItem>, acts: LibActions, onBack: () -> Unit, onFavorites: (() -> Unit)?) {
    val ctx = LocalContext.current
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var grid by remember { mutableStateOf(Prefs.gridMode) }
    var sort by remember { mutableIntStateOf(Prefs.videoSort) }
    var sortMenu by remember { mutableStateOf(false) }
    val sorted = remember(videos, sort) {
        when (sort) {
            1 -> videos.sortedBy { it.dateAdded }
            2 -> videos.sortedByDescending { it.size }
            3 -> videos.sortedBy { it.size }
            4 -> videos.sortedWith(compareBy<VideoItem> { it.name.substringAfterLast('.', "").lowercase() }.thenBy { it.name.lowercase() })
            else -> videos.sortedByDescending { it.dateAdded }
        }
    }
    val shown = if (query.isBlank()) sorted else sorted.filter { it.name.contains(query.trim(), true) }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 8.dp, end = 12.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            if (searching) SearchField(query, { query = it }, "Search videos", Modifier.weight(1f))
            else Text(title, fontSize = 24.sp, fontWeight = FontWeight.Bold, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(start = 6.dp))
            if (!searching) {
                onFavorites?.let { HeaderIcon(Icons.Default.Favorite, "Favorites", Pj.red, it) }
                HeaderIcon(Icons.Default.Search, "Search") { searching = true }
                Box {
                    HeaderIcon(Icons.Default.SwapVert, "Sort") { sortMenu = true }
                    DropdownMenu(sortMenu, { sortMenu = false }) {
                        listOf("Date: newest first", "Date: oldest first", "Size: largest first", "Size: smallest first", "Type").forEachIndexed { i, label ->
                            DropdownMenuItem(
                                text = { Text(label) },
                                trailingIcon = { if (sort == i) Icon(Icons.Default.Check, null) },
                                onClick = { sort = i; Prefs.videoSort = i; sortMenu = false },
                            )
                        }
                    }
                }
                HeaderIcon(if (grid) Icons.Default.ViewAgenda else Icons.Default.GridView, "Layout") { grid = !grid; Prefs.gridMode = grid }
            } else IconButton({ searching = false; query = "" }) { Icon(Icons.Default.Close, "Close") }
        }
        if (shown.isEmpty()) Message(if (videos.isEmpty()) "Nothing here yet" else "No matches") {}
        else if (grid) {
            LazyVerticalGrid(GridCells.Fixed(2), contentPadding = PaddingValues(10.dp, 0.dp, 10.dp, 24.dp)) {
                gridItems(shown, key = { it.id }) { v ->
                    Column(Modifier.padding(6.dp).clickable { playVideo(ctx, sorted, v) }) {
                        Box {
                            VideoThumb(v, Modifier.fillMaxWidth().aspectRatio(16 / 9f).clip(RoundedCornerShape(10.dp)))
                            if (v.isNew) NewTag(Modifier.align(Alignment.TopStart))
                        }
                        Text(v.name, fontSize = 13.sp, maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 6.dp))
                    }
                }
            }
        } else {
            LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
                items(shown, key = { it.id }) { v ->
                    VideoRow(v, acts, onMenuPlayDub = { playVideo(ctx, sorted, v, true) }) { playVideo(ctx, sorted, v) }
                }
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun VideoRow(v: VideoItem, acts: LibActions, onMenuPlayDub: () -> Unit, onPlay: () -> Unit) {
    var menu by remember { mutableStateOf(false) }
    var info by remember { mutableStateOf(false) }
    var rename by remember { mutableStateOf(false) }
    var delete by remember { mutableStateOf(false) }
    val fav = v.id in Prefs.favorites
    val ext = v.name.substringAfterLast('.', "")
    Box {
        Row(
            Modifier.fillMaxWidth().combinedClickable(onClick = onPlay, onLongClick = { menu = true })
                .padding(start = 16.dp, top = 6.dp, bottom = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box {
                VideoThumb(v, Modifier.width(128.dp).height(72.dp).clip(RoundedCornerShape(8.dp)))
                if (v.isNew) NewTag(Modifier.align(Alignment.TopStart))
            }
            Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text(v.name, fontSize = 14.sp, fontWeight = FontWeight.Medium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                val fresh = v.isNew
                Row(Modifier.padding(top = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                    TypeBadge(ext)
                    Text(
                        "  ${fmtSize(v.size)}", fontSize = 11.sp,
                        color = Pj.dim,
                    )
                }
            }
            IconButton({ menu = true }, Modifier.size(36.dp)) { Icon(Icons.Default.MoreVert, "More", Modifier.size(20.dp)) }
        }
        DropdownMenu(menu, { menu = false }) {
            MenuItem("Play", Icons.Default.PlayArrow) { menu = false; onPlay() }
            MenuItem("Speech-to-Speech Dub & play", Icons.Default.Translate) { menu = false; onMenuPlayDub() }
            MenuItem(if (fav) "Remove from favorites" else "Add to favorites", Icons.Default.Favorite) { menu = false; Prefs.toggleFavorite(v.id) }
            MenuItem("Share", Icons.Default.Share) { menu = false; acts.share(v) }
            MenuItem("Move to Private Folder", Icons.Default.VisibilityOff) { menu = false; acts.hide(v) }
            MenuItem("Rename", Icons.Default.Edit) { menu = false; rename = true }
            MenuItem("Delete", Icons.Default.Delete) { menu = false; delete = true }
            MenuItem("Details", Icons.Default.Info) { menu = false; info = true }
        }
    }

    if (rename) {
        var text by remember { mutableStateOf(v.name.substringBeforeLast('.')) }
        AlertDialog(
            onDismissRequest = { rename = false },
            title = { Text("Rename") },
            text = { OutlinedTextField(text, { text = it }, singleLine = true, modifier = Modifier.fillMaxWidth()) },
            confirmButton = { TextButton({ rename = false; acts.ops.rename(v, text) }) { Text("Rename") } },
            dismissButton = { TextButton({ rename = false }) { Text("Cancel") } },
        )
    }
    if (delete) AlertDialog(
        onDismissRequest = { delete = false },
        title = { Text(if (Build.VERSION.SDK_INT >= 30) "Move to Recycle Bin?" else "Delete permanently?") },
        text = { Text(v.name) },
        confirmButton = { TextButton({ delete = false; acts.ops.trash(listOf(v), true) }) { Text("Delete") } },
        dismissButton = { TextButton({ delete = false }) { Text("Cancel") } },
    )
    if (info) VideoDetailsDialog(v) { info = false }
}

@Composable
private fun MenuItem(label: String, icon: ImageVector, onClick: () -> Unit) {
    DropdownMenuItem(text = { Text(label) }, leadingIcon = { Icon(icon, null) }, onClick = onClick)
}

// ------------------------------------------------------------------ Music tab
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun MusicTab(songs: List<AudioItem>, loading: Boolean, audioOk: Boolean, requestPerm: () -> Unit, ops: MediaOps) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var linking by remember { mutableStateOf(false) }
    var groupBy by remember { mutableIntStateOf(0) }   // 0 all, 1 album, 2 artist, 3 year, 4 newest
    var picked by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(songs) { if (Prefs.artDownload) fetchMissingArt(ctx, songs) }
    androidx.activity.compose.BackHandler(picked != null) { picked = null }
    @Suppress("UNUSED_VARIABLE") val tagV = MusicTags.version
    var editing by remember { mutableStateOf<AudioItem?>(null) }
    var menuFor by remember { mutableStateOf<Long?>(null) }
    var renaming by remember { mutableStateOf<AudioItem?>(null) }
    var deleting by remember { mutableStateOf<AudioItem?>(null) }
    var searching by remember { mutableStateOf(false) }
    var query by remember { mutableStateOf("") }
    var choosing by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(Prefs.hiddenMusicFolders) }
    val folderNames = songs.map { it.folder }.distinct().sorted()
    // until the user chooses, recording / ringtone style folders start unticked
    val junk = Regex("call|record|ringtone|notification|alarm", RegexOption.IGNORE_CASE)
    val hidden = saved ?: folderNames.filter { junk.containsMatchIn(it.removePrefix("/storage/emulated/0")) }.toSet()
    val shown = songs.filter { it.folder !in hidden }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (searching) {
                IconButton({ searching = false; query = "" }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Close") }
                SearchField(query, { query = it }, "Search songs", Modifier.weight(1f))
            } else {
                Text("Music", fontSize = 26.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                HeaderIcon(Icons.Default.Refresh, "Refresh") { MusicRefresh.count++; android.widget.Toast.makeText(ctx, "Refreshing music…", android.widget.Toast.LENGTH_SHORT).show() }
                HeaderIcon(Icons.Default.Folder, "Folders") { choosing = true }
                HeaderIcon(Icons.Default.Link, "Play link") { linking = true }
                HeaderIcon(Icons.Default.Search, "Search") { searching = true }
            }
        }
        when {
            !audioOk -> Message("Allow audio access to list your music") { Button(requestPerm) { Text("Grant permission") } }
            loading -> Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator(color = Pj.blue) }
            shown.isEmpty() -> Message(if (songs.isEmpty()) "No music found on this device" else "All folders are unticked") {}
            else -> {
                Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("All Songs", "Album", "Artist", "Year", "New 10").forEachIndexed { n, label ->
                        FilterChip(groupBy == n, { groupBy = n; picked = null }, { Text(label) })
                    }
                }
                fun groupName(a: AudioItem): String = MusicTags.apply(a).let { m ->
                    when (groupBy) {
                        1 -> m.album.ifBlank { "Unknown album" }
                        2 -> m.artist
                        else -> MusicTags.get(a.id)?.year?.takeIf { it.isNotBlank() } ?: a.year.takeIf { it > 0 }?.toString() ?: "Unknown year"
                    }
                }
                if (groupBy in 1..3 && picked == null && query.isBlank()) {
                    val groups = shown.groupBy { groupName(it) }.toList()
                        .let { g -> if (groupBy == 3) g.sortedByDescending { it.first } else g.sortedBy { it.first.lowercase() } }
                    LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
                        items(groups, key = { it.first }) { (name, members) ->
                            Row(Modifier.fillMaxWidth().clickable { picked = name }.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(56.dp).clip(RoundedCornerShape(10.dp))) {
                                    AudioThumb(members.first(), Modifier.fillMaxSize())
                                    if (groupBy == 2 && Prefs.artistImages) ArtistImage(name, Modifier.fillMaxSize())
                                }
                                Column(Modifier.padding(start = 14.dp)) {
                                    Text(name, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text("${members.size} songs", fontSize = 12.sp, color = Pj.dim)
                                }
                            }
                        }
                    }
                } else {
                picked?.let { TextButton({ picked = null }) { Text("← $it") } }
                val shown = when {
                    groupBy == 4 -> shown.sortedByDescending { it.added }.take(10)
                    groupBy in 1..3 && picked != null -> shown.filter { groupName(it) == picked }
                    else -> shown
                }
                val list = shown.withIndex().filter { query.isBlank() || it.value.title.contains(query.trim(), true) || it.value.artist.contains(query.trim(), true) }
                LazyColumn(contentPadding = PaddingValues(bottom = 16.dp)) {
                    items(list, key = { it.value.id }) { (i, s0) ->
                        val s = MusicTags.apply(s0)
                        Row(Modifier.fillMaxWidth().combinedClickable(onClick = { MusicHub.play(ctx, shown, i) }, onLongClick = { menuFor = s0.id }).padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            DropdownMenu(menuFor == s0.id, { menuFor = null }) {
                                @Composable
                                fun entry(label: String, icon: androidx.compose.ui.graphics.vector.ImageVector, action: () -> Unit) =
                                    DropdownMenuItem({ Text(label) }, { menuFor = null; action() }, leadingIcon = { Icon(icon, null) })
                                entry("Play Now", Icons.Default.PlayArrow) { MusicHub.play(ctx, shown, i) }
                                entry("Play Next", Icons.Default.SkipNext) { MusicHub.playNext(ctx, s0); android.widget.Toast.makeText(ctx, "Will play next", android.widget.Toast.LENGTH_SHORT).show() }
                                entry("Remove from playlist", Icons.Default.Clear) {
                                    val done = MusicHub.remove(s0.id)
                                    android.widget.Toast.makeText(ctx, if (done) "Removed from playlist" else "Not in the playlist", android.widget.Toast.LENGTH_SHORT).show()
                                }
                                entry("Rename", Icons.Default.Edit) { renaming = s0 }
                                entry("Delete", Icons.Default.Delete) { deleting = s0 }
                                entry("Song Details", Icons.Default.Info) { editing = s }
                            }
                            AudioThumb(s, Modifier.size(56.dp).clip(RoundedCornerShape(10.dp)))
                            Spacer(Modifier.width(14.dp))
                            Column(Modifier.weight(1f)) {
                                Text(s.title, fontSize = 16.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(s.artist, fontSize = 13.sp, color = Pj.dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                            Column(horizontalAlignment = Alignment.End) {
                                Text(fmtDur(s.durationMs), fontSize = 12.sp, color = Pj.dim)
                                if (s0.size > 0) Text(fmtSize(s0.size), fontSize = 11.sp, color = Pj.dim)
                            }
                        }
                    }
                }
                }
            }
        }
    }
    editing?.let { TagEditorDialog(it) { editing = null } }
    if (linking) MusicLinkDialog { linking = false }
    fun asFile(a: AudioItem) = VideoItem(a.id, a.uri, a.path.substringAfterLast('/'), a.durationMs, 0, 0, path = a.path)
    renaming?.let { song ->
        var name by remember(song.id) { mutableStateOf(song.path.substringAfterLast('/').substringBeforeLast('.')) }
        AlertDialog(
            onDismissRequest = { renaming = null },
            title = { Text("Rename file") },
            text = { OutlinedTextField(name, { name = it }, singleLine = true) },
            confirmButton = { TextButton({ renaming = null; val t = name.trim()
                val old = MusicTags.get(song.id)
                val tag = MusicTags.Tag(t, song.artist, song.album, old?.genre ?: song.genre, old?.year ?: "")
                ops.rename(asFile(song), t) {
                    MusicTags.save(song.id, tag, null)
                    MusicHub.scope.launch {
                        MusicHub.whileReleased(song.id) { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { TagWriter.write(ctx, song.uri, tag, null) } }
                    }
                }
            }) { Text("Rename") } },
            dismissButton = { TextButton({ renaming = null }) { Text("Cancel") } },
        )
    }
    deleting?.let { song ->
        AlertDialog(
            onDismissRequest = { deleting = null },
            title = { Text("Delete permanently?") },
            text = { Text(song.path.substringAfterLast('/')) },
            confirmButton = { TextButton({ deleting = null; MusicHub.remove(song.id); ops.deleteForever(listOf(asFile(song))) }) { Text("Delete") } },
            dismissButton = { TextButton({ deleting = null }) { Text("Cancel") } },
        )
    }
    if (choosing) {
        fun save(v: Set<String>) { saved = v; Prefs.hiddenMusicFolders = v }
        AlertDialog(
            onDismissRequest = { choosing = false },
            title = { Text("Music folders") },
            text = {
                Column {
                    Row {
                        TextButton({ save(emptySet()) }) { Text("Select all") }
                        TextButton({ save(folderNames.toSet()) }) { Text("Deselect all") }
                    }
                    LazyColumn {
                        items(folderNames) { f ->
                            Row(Modifier.fillMaxWidth().clickable { save(if (f in hidden) hidden - f else hidden + f) }, verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(f !in hidden, { on -> save(if (on) hidden - f else hidden + f) })
                                Column {
                                    Text(f.substringAfterLast('/') + " (" + songs.count { it.folder == f } + ")", fontSize = 15.sp)
                                    Text(f.removePrefix("/storage/emulated/0/"), fontSize = 11.sp, color = Pj.dim)
                                }
                            }
                        }
                    }
                }
            },
            confirmButton = { TextButton({ choosing = false }) { Text("Done") } },
        )
    }
}

private object MusicRefresh { var count by mutableIntStateOf(0) }

// ------------------------------------------------------------------ Hub (tools & settings)
@Composable
private fun HubScreen(
    onBack: () -> Unit, openFavorites: () -> Unit, openMusic: () -> Unit, openDownloads: () -> Unit,
    openSettings: () -> Unit, go: (Dest) -> Unit, openCloud: () -> Unit,
) {
    var videosDefault by remember { mutableStateOf(Prefs.videosDefault) }
    var dialog by remember { mutableStateOf("") }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).navigationBarsPadding()) {
        IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
        Spacer(Modifier.height(8.dp))
        HubCard {
            val tiles = listOf(
                Triple(Icons.Default.Download, "Downloads", openDownloads),
                Triple(Icons.Default.SwapHoriz, "File Transfer", { go(Dest.Transfer) }),
                Triple(Icons.Default.Lock, "Private Folder", { go(Dest.Private) }),
                Triple(Icons.AutoMirrored.Filled.PlaylistAdd, "Video Playlists", openFavorites),
                Triple(Icons.Default.Storage, "Media Manager", { go(Dest.Manager) }),
                Triple(Icons.Default.Computer, "Local Network", { go(Dest.Network) }),
                Triple(Icons.Default.MusicNote, "Music Player", openMusic),
                Triple(Icons.Default.Cloud, "Cloud Drive", openCloud),
                Triple(Icons.Default.Delete, "Recycle Bin", { go(Dest.Recycle) }),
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
        HubCard { HubRow(Icons.Default.FileDownload, "Status Saver", tint = Color(0xFF4CAF50)) { go(Dest.Status) } }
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
                            Row(Modifier.fillMaxWidth().clickable { amoled = v; Prefs.updateAmoled(v) }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                                RadioButton(amoled == v, { amoled = v; Prefs.updateAmoled(v) }); Text(l)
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
        "legal" -> InfoDialog("Legal", "PJ Player uses AndroidX Media3 (Apache 2.0), Vosk speech recognition (Apache 2.0), Google ML Kit on-device translation (ML Kit terms), NanoHTTPD (BSD) and Android text-to-speech.\n\nYou are responsible for having the rights to any video you dub, transfer or save.") { dialog = "" }
        "help" -> InfoDialog("Help", "• Swipe left side: volume, right side: brightness\n• Swipe horizontally: seek\n• Double-tap: ±10 s\n• Pinch: aspect modes\n• Translate button in the player: speech-to-speech dub into Hindi — offline (English/Japanese/Chinese/Korean) or online (Gemini Live / OpenAI Realtime)\n• Settings icon in the player: audio tracks, subtitles, 3D View, decoder, info\n• Record button: saves a clip of the video you're watching\n• Long-press a video: rename, delete, move to Private Folder, details") { dialog = "" }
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
    var src by remember { mutableStateOf(Prefs.dubSource) }
    var orient by remember { mutableIntStateOf(Prefs.orientationMode) }
    var amoled by remember { mutableStateOf(Prefs.amoled) }

    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp).navigationBarsPadding()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            Text("Settings", fontSize = 24.sp, fontWeight = FontWeight.Bold)
        }
        Spacer(Modifier.height(8.dp))
        HubCard {
            if (Build.VERSION.SDK_INT >= 31) TextButton({ openManageMedia(ctx) }) { Text("Delete without system popup (Media management)") }
            AlbumArtSettings()
            SwitchRow("Resume playback", "Continue videos where you left off", resume) { resume = it; Prefs.resume = it }
            var bg by remember { mutableStateOf(Prefs.backgroundPlay) }
            var hold by remember { mutableFloatStateOf(Prefs.holdSpeed) }
            SwitchRow("Background play", "Keep playing sound when the screen is off or you leave the app", bg) { bg = it; Prefs.backgroundPlay = it }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Hold to speed up", Modifier.weight(1f))
                listOf(2f, 3f).forEach { s -> FilterChip(hold == s, { hold = s; Prefs.holdSpeed = s }, { Text("${s.toInt()}x") }) }
            }
            SwitchRow("Pop-up play", "Floating window when you press Home", popup) { popup = it; Prefs.popupPlay = it }
            SwitchRow("Software decoder by default", "Use if hardware decoding fails (e.g. some MKV/HEVC files)", sw) { sw = it; Prefs.softwareDecoder = it }
            SwitchRow("AMOLED black theme", "Pure black background", amoled) { amoled = it; Prefs.updateAmoled(it) }
        }
        Spacer(Modifier.height(14.dp))
        HubCard {
            Column(Modifier.padding(12.dp)) {
                Text("Screen orientation", fontSize = 17.sp)
                Text("Auto follows the video: portrait videos open upright", fontSize = 13.sp, color = Pj.dim)
                Row(Modifier.padding(top = 8.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(0 to "Auto (video)", 1 to "Sensor", 2 to "Landscape", 3 to "Portrait").forEach { (m, l) ->
                        FilterChip(orient == m, { orient = m; Prefs.orientationMode = m }, { Text(l) })
                    }
                }
            }
            Column(Modifier.padding(12.dp)) {
                Text("Speech-to-Speech dub — source language", fontSize = 17.sp)
                Text("Dubs into Hindi. Offline (on-device) or online streaming — choose the mode below.", fontSize = 13.sp, color = Pj.dim)
                Row(Modifier.padding(top = 8.dp).horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DUB_SOURCES.forEach { (c, l) -> FilterChip(src == c, { src = c; Prefs.dubSource = c }, { Text(l) }) }
                }
                DubSettings(src)
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
internal fun SwitchRow(title: String, sub: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 12.dp, horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) { Text(title, fontSize = 17.sp); Text(sub, fontSize = 13.sp, color = Pj.dim) }
        Switch(checked, onChange)
    }
}

private fun openManageMedia(ctx: android.content.Context) {
    if (Build.VERSION.SDK_INT < 31) return
    runCatching {
        ctx.startActivity(Intent(android.provider.Settings.ACTION_REQUEST_MANAGE_MEDIA, Uri.parse("package:" + ctx.packageName)))
    }.onFailure { Toast.makeText(ctx, "Open Settings → Special app access → Media management apps", Toast.LENGTH_LONG).show() }
}

@Composable
private fun NewTag(modifier: Modifier) {
    Text("NEW", modifier.padding(5.dp).background(Pj.red, RoundedCornerShape(4.dp)).padding(horizontal = 5.dp),
        color = Color.White, fontSize = 10.sp, lineHeight = 14.sp, fontWeight = FontWeight.Bold)
}
