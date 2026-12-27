package com.pj.player

import android.content.Context
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class IptvChannel(val name: String, val url: String, val group: String, val logo: String)

/** kind: "m3u" (source = http URL or local file path) or "xtream" (source = server, user/pass). */
data class IptvPlaylist(val id: String, val name: String, val kind: String, val source: String, val user: String = "", val pass: String = "")

object IptvStore {
    const val DEFAULT_URL = "https://iptv-org.github.io/iptv/index.m3u"
    private val cache = HashMap<String, List<IptvChannel>>()

    /** Same as [playlists], but adds the built-in "IPTV" playlist the first time. */
    fun playlistsWithDefault(): List<IptvPlaylist> {
        val l = playlists()
        if (Prefs.iptvSeeded) return l
        Prefs.iptvSeeded = true
        if (l.any { it.source == DEFAULT_URL }) return l
        val next = listOf(IptvPlaylist("default", "IPTV", "m3u", DEFAULT_URL)) + l
        save(next)
        return next
    }

    fun playlists(): List<IptvPlaylist> = runCatching {
        val a = JSONArray(Prefs.iptvJson)
        (0 until a.length()).map {
            val o = a.getJSONObject(it)
            IptvPlaylist(o.getString("id"), o.getString("name"), o.getString("kind"), o.getString("source"), o.optString("user"), o.optString("pass"))
        }
    }.getOrDefault(emptyList())

    fun save(list: List<IptvPlaylist>) {
        val a = JSONArray()
        list.forEach { a.put(JSONObject().put("id", it.id).put("name", it.name).put("kind", it.kind).put("source", it.source).put("user", it.user).put("pass", it.pass)) }
        Prefs.iptvJson = a.toString()
    }

    fun forget(id: String) { cache.remove(id) }

    suspend fun channels(ctx: Context, pl: IptvPlaylist, force: Boolean = false): List<IptvChannel> {
        if (!force) cache[pl.id]?.let { return it }
        val list = withContext(Dispatchers.IO) { if (pl.kind == "xtream") loadXtream(pl) else loadM3u(pl) }
        cache[pl.id] = list
        return list
    }

    private fun get(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15_000; c.readTimeout = 60_000
        c.setRequestProperty("User-Agent", "PJPlayer/1.0")
        if (c.responseCode !in 200..299) error("Server returned ${c.responseCode}")
        return c.inputStream.bufferedReader().use { it.readText() }
    }

    private fun loadM3u(pl: IptvPlaylist): List<IptvChannel> {
        val text = if (pl.source.startsWith("http", true)) get(pl.source) else File(pl.source).readText()
        return M3uParser.parse(text)
    }

    private fun loadXtream(pl: IptvPlaylist): List<IptvChannel> {
        val base = pl.source.trimEnd('/')
        val u = URLEncoder.encode(pl.user, "UTF-8"); val p = URLEncoder.encode(pl.pass, "UTF-8")
        val api = "$base/player_api.php?username=$u&password=$p"
        val cats = JSONArray(get("$api&action=get_live_categories")).let { a ->
            (0 until a.length()).associate { a.getJSONObject(it).optString("category_id") to a.getJSONObject(it).optString("category_name") }
        }
        val arr = JSONArray(get("$api&action=get_live_streams"))
        return (0 until arr.length()).map {
            val o = arr.getJSONObject(it)
            IptvChannel(o.optString("name"), "$base/live/$u/$p/${o.optString("stream_id")}.m3u8", cats[o.optString("category_id")] ?: "", o.optString("stream_icon"))
        }
    }
}

object M3uParser {
    private val attr = Regex("([A-Za-z0-9_-]+)=\"([^\"]*)\"")

    fun parse(text: String): List<IptvChannel> {
        val out = ArrayList<IptvChannel>()
        var name = ""; var group = ""; var logo = ""
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.startsWith("#EXTINF")) {
                val attrs = attr.findAll(line).associate { it.groupValues[1].lowercase() to it.groupValues[2] }
                group = attrs["group-title"] ?: ""
                logo = attrs["tvg-logo"] ?: ""
                name = line.substringAfterLast(',').trim().ifEmpty { attrs["tvg-name"] ?: "" }
            } else if (line.isNotEmpty() && !line.startsWith("#")) {
                out += IptvChannel(name.ifEmpty { line.substringAfterLast('/').substringBefore('?') }, line, group, logo)
                name = ""; group = ""; logo = ""
            }
        }
        return out
    }
}

@Composable
fun IptvTab() {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var lists by remember { mutableStateOf(IptvStore.playlistsWithDefault()) }
    var selected by remember { mutableStateOf(lists.firstOrNull()?.id) }
    var channels by remember { mutableStateOf<List<IptvChannel>>(emptyList()) }
    var loading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var query by remember { mutableStateOf("") }
    var group by remember { mutableStateOf("All") }
    var showAdd by remember { mutableStateOf(false) }
    var reload by remember { mutableIntStateOf(0) }

    val current = lists.firstOrNull { it.id == selected }
    LaunchedEffect(selected, lists, reload) {
        val pl = lists.firstOrNull { it.id == selected }
        if (pl == null) { channels = emptyList(); return@LaunchedEffect }
        loading = true; error = null
        runCatching { IptvStore.channels(ctx, pl, force = reload > 0) }
            .onSuccess { channels = it }
            .onFailure { channels = emptyList(); error = it.message ?: "Couldn't load the playlist" }
        loading = false
    }

    val groups = remember(channels) { listOf("All", "Favorites") + channels.map { it.group }.filter { it.isNotBlank() }.distinct().take(60) }
    val shown = remember(channels, query, group, Prefs.iptvFavs) {
        channels.filter { c ->
            (query.isBlank() || c.name.contains(query.trim(), true)) &&
                when (group) { "All" -> true; "Favorites" -> c.url in Prefs.iptvFavs; else -> c.group == group }
        }
    }

    var hideDead by remember { mutableStateOf(true) }
    LaunchedEffect(shown, reload) { ChannelHealth.check(ctx, shown.map { it.url }) }
    val visible by remember(shown) { derivedStateOf { if (hideDead) shown.filter { ChannelHealth.alive[it.url] != false } else shown } }

    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 8.dp, top = 8.dp, bottom = 4.dp), verticalAlignment = Alignment.CenterVertically) {
            Text("IPTV", fontSize = 26.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
            if (current != null) HeaderIcon(Icons.Default.Refresh, "Reload") { ChannelHealth.reset(); reload++ }
            HeaderIcon(Icons.Default.Add, "Add playlist") { showAdd = true }
        }
        if (lists.isEmpty()) {
            Column(Modifier.fillMaxSize().padding(32.dp), Arrangement.Center, Alignment.CenterHorizontally) {
                Icon(Icons.Default.LiveTv, null, tint = Pj.blue, modifier = Modifier.size(48.dp))
                Text("Add an M3U / M3U8 playlist or Xtream Codes login to watch live TV.", color = Pj.dim, modifier = Modifier.padding(vertical = 12.dp))
                Button({ showAdd = true }) { Text("Add playlist") }
                Text("PJ Player is only a player: it doesn't include channels. Use playlists you are allowed to watch.", fontSize = 11.sp, color = Pj.dim, modifier = Modifier.padding(top = 16.dp))
            }
        } else {
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                lists.forEach { pl ->
                    FilterChip(
                        pl.id == selected, { selected = pl.id; group = "All" }, { Text(pl.name) },
                        trailingIcon = {
                            if (pl.id == selected) Icon(
                                Icons.Default.Close, "Remove playlist",
                                Modifier.size(16.dp).clickable {
                                    val next = lists.filter { it.id != pl.id }
                                    IptvStore.save(next); IptvStore.forget(pl.id); lists = next; selected = next.firstOrNull()?.id
                                },
                            )
                        },
                    )
                }
            }
            OutlinedTextField(
                query, { query = it }, singleLine = true, placeholder = { Text("Search channels") },
                modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 6.dp),
            )
            Row(Modifier.horizontalScroll(rememberScrollState()).padding(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FilterChip(hideDead, { hideDead = !hideDead }, { Text("Hide offline") })
                groups.forEach { g -> FilterChip(group == g, { group = g }, { Text(g, maxLines = 1) }) }
            }
            when {
                loading -> Box(Modifier.fillMaxSize(), Alignment.Center) { CircularProgressIndicator(color = Pj.blue) }
                error != null -> Box(Modifier.fillMaxSize().padding(24.dp), Alignment.Center) { Text(error ?: "", color = Pj.red) }
                visible.isEmpty() -> Box(Modifier.fillMaxSize().padding(24.dp), Alignment.Center) { Text("No channels", color = Pj.dim) }
                else -> {
                    val queue = remember(visible) { visible.map { VideoItem(-1, Uri.parse(it.url), it.name, 0, 0, 0) } }
                    LazyColumn(contentPadding = PaddingValues(top = 8.dp, bottom = 16.dp)) {
                        items(visible.size, key = { "$it-${visible[it].url}" }) { i ->
                            val c = visible[i]
                            Row(Modifier.fillMaxWidth().clickable { playVideo(ctx, queue, queue[i]) }.padding(horizontal = 16.dp, vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                                Box(Modifier.size(40.dp).clip(CircleShape).background(Pj.folder), Alignment.Center) {
                                    val letter: @Composable () -> Unit = {
                                        Box(Modifier.fillMaxSize(), Alignment.Center) { Text(c.name.firstOrNull()?.uppercase() ?: "?", fontWeight = FontWeight.Bold) }
                                    }
                                    if (c.logo.isBlank()) letter() else coil.compose.SubcomposeAsyncImage(
                                        model = c.logo, contentDescription = c.name, modifier = Modifier.fillMaxSize().padding(5.dp),
                                        contentScale = androidx.compose.ui.layout.ContentScale.Fit,
                                        loading = { letter() }, error = { letter() },   // missing or dead logo link
                                    )
                                }
                                Column(Modifier.weight(1f).padding(horizontal = 12.dp)) {
                                    Text(c.name, fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    if (c.group.isNotBlank()) Text(c.group, fontSize = 12.sp, color = Pj.dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                }
                                Text("LIVE", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Color.White,
                                    modifier = Modifier.clip(RoundedCornerShape(4.dp)).background(Pj.red).padding(horizontal = 5.dp, vertical = 1.dp))
                                IconButton({ Prefs.toggleIptvFav(c.url) }) {
                                    Icon(if (c.url in Prefs.iptvFavs) Icons.Default.Favorite else Icons.Default.FavoriteBorder, "Favorite",
                                        tint = if (c.url in Prefs.iptvFavs) Pj.red else Pj.dim, modifier = Modifier.size(20.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showAdd) AddPlaylistDialog(ctx, onDismiss = { showAdd = false }) { pl ->
        val next = lists + pl
        IptvStore.save(next); lists = next; selected = pl.id; showAdd = false
    }
}

@Composable
private fun AddPlaylistDialog(ctx: Context, onDismiss: () -> Unit, onAdd: (IptvPlaylist) -> Unit) {
    var kind by remember { mutableIntStateOf(0) } // 0 M3U URL, 1 Xtream
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var user by remember { mutableStateOf("") }
    var pass by remember { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri != null) {
            val id = System.currentTimeMillis().toString()
            val f = File(ctx.filesDir, "iptv").apply { mkdirs() }.let { File(it, "$id.m3u") }
            val ok = runCatching { ctx.contentResolver.openInputStream(uri)?.use { i -> f.outputStream().use { o -> i.copyTo(o) } } }.isSuccess
            if (ok) onAdd(IptvPlaylist(id, name.ifBlank { "My playlist" }, "m3u", f.absolutePath))
            else Toast.makeText(ctx, "Couldn't read that file", Toast.LENGTH_SHORT).show()
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Add playlist") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(kind == 0, { kind = 0 }, { Text("M3U / M3U8") })
                    FilterChip(kind == 1, { kind = 1 }, { Text("Xtream Codes") })
                }
                OutlinedTextField(name, { name = it }, singleLine = true, label = { Text("Name") }, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(url, { url = it }, singleLine = true, label = { Text(if (kind == 0) "Playlist URL" else "Server (http://host:port)") },
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri), modifier = Modifier.fillMaxWidth())
                if (kind == 1) {
                    OutlinedTextField(user, { user = it }, singleLine = true, label = { Text("Username") }, modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(pass, { pass = it }, singleLine = true, label = { Text("Password") },
                        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                } else TextButton({ picker.launch(arrayOf("*/*")) }) { Text("…or pick an M3U file") }
            }
        },
        confirmButton = {
            TextButton({
                val src = url.trim()
                when {
                    !src.startsWith("http", true) -> Toast.makeText(ctx, "Enter a full http(s) address", Toast.LENGTH_SHORT).show()
                    kind == 1 && (user.isBlank() || pass.isBlank()) -> Toast.makeText(ctx, "Enter username and password", Toast.LENGTH_SHORT).show()
                    else -> onAdd(IptvPlaylist(System.currentTimeMillis().toString(), name.ifBlank { if (kind == 1) "Xtream" else "Playlist" }, if (kind == 1) "xtream" else "m3u", src, user.trim(), pass))
                }
            }) { Text("Add") }
        },
        dismissButton = { TextButton(onDismiss) { Text("Cancel") } },
    )
}
