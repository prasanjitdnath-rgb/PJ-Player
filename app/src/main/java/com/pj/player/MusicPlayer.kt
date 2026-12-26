package com.pj.player

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color as AColor
import android.media.audiofx.AudioEffect
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.QueueMusic
import androidx.compose.material.icons.filled.*
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSessionService
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Process-wide music player (survives the Activity, driven by PlaybackService for background play). */
object MusicHub {
    @Volatile private var p: ExoPlayer? = null
    @Volatile var queue: List<AudioItem> = emptyList(); private set

    /** Equalizer + Smart Auto EQ for the music session. */
    val eq = EqController()
    @Volatile var auto: AutoResult? = null
    private var appCtx: Context? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    fun updateAuto() {
        val ctx = appCtx ?: return
        val item = current()?.let { MusicTags.apply(it) } ?: return
        scope.launch {
            val g = MusicTags.genreOf(ctx, item) ?: item.genre.ifBlank { null }
            val r = AutoEq.forMusic(g, item.title, item.artist)
            auto = r
            eq.refresh(r.preset)
        }
    }

    fun player(ctx: Context): ExoPlayer = p ?: synchronized(this) {
        p ?: ExoPlayer.Builder(ctx.applicationContext)
            .setMediaSourceFactory(androidx.media3.exoplayer.source.DefaultMediaSourceFactory(
                androidx.media3.datasource.ResolvingDataSource.Factory(
                    androidx.media3.datasource.DefaultDataSource.Factory(ctx.applicationContext,
                        androidx.media3.datasource.DefaultHttpDataSource.Factory().setAllowCrossProtocolRedirects(true)),
                ) { spec -> spec.withAdditionalHeaders(WebMedia.headersFor(spec.uri.toString())) }))
            .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
            .setHandleAudioBecomingNoisy(true)
            .build().also { pl ->
                p = pl
                val app = ctx.applicationContext
                appCtx = app
                pl.addListener(object : Player.Listener {
                    override fun onAudioSessionIdChanged(audioSessionId: Int) { eq.attach(audioSessionId); updateAuto() }
                    override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) { updateAuto() }
                    override fun onPlayerError(error: PlaybackException) {
                        // A file that can't be decoded must not stop the queue: tell the user and move on.
                        Toast.makeText(app, "Can't play this file — skipped", Toast.LENGTH_SHORT).show()
                        if (pl.hasNextMediaItem()) { pl.seekToNextMediaItem(); pl.prepare(); pl.play() } else pl.stop()
                    }
                })
            }
    }

    /** Called when a video starts so the two players never talk over each other. */
    fun pause() { p?.pause() }

    val hasQueue: Boolean get() = queue.isNotEmpty() && p != null

    fun current(): AudioItem? {
        val pl = p ?: return null
        val id = pl.currentMediaItem?.mediaId
        return queue.firstOrNull { it.id.toString() == id }
    }

    fun togglePlay() { p?.let { if (it.isPlaying) it.pause() else it.play() } }

    private fun mediaItem(raw: AudioItem): MediaItem {
        val it = MusicTags.apply(raw)
        return MediaItem.Builder().setMediaId(it.id.toString()).setUri(it.uri).setMediaMetadata(
            MediaMetadata.Builder().setTitle(it.title).setArtist(it.artist).setAlbumTitle(it.album).build()
        ).build()
    }

    private fun indexOf(pl: ExoPlayer, id: Long) =
        (0 until pl.mediaItemCount).firstOrNull { pl.getMediaItemAt(it).mediaId == id.toString() } ?: -1

    /** Queue a song right after the current one. */
    fun playNext(ctx: Context, item: AudioItem) {
        val pl = p
        if (pl == null || pl.mediaItemCount == 0) { play(ctx, listOf(item), 0); return }
        if (current()?.id == item.id) return
        val old = indexOf(pl, item.id)
        if (old >= 0) pl.removeMediaItem(old)
        queue = queue.filter { it.id != item.id } + item
        pl.addMediaItem(pl.currentMediaItemIndex + 1, mediaItem(item))
        pl.shuffleModeEnabled = false
    }

    fun remove(id: Long): Boolean {
        val pl = p ?: return false
        val i = indexOf(pl, id)
        if (i < 0) return false
        pl.removeMediaItem(i)
        queue = queue.filter { it.id != id }
        return true
    }

    fun play(ctx: Context, items: List<AudioItem>, index: Int) {
        queue = items
        val pl = player(ctx)
        pl.setMediaItems(items.map { mediaItem(it) }, index, 0L)
        pl.prepare(); pl.play()
        if (pl.audioSessionId != C.AUDIO_SESSION_ID_UNSET) eq.attach(pl.audioSessionId)
        updateAuto()
        runCatching { ctx.startService(Intent(ctx, PlaybackService::class.java)) }
        ctx.startActivity(Intent(ctx, MusicPlayerActivity::class.java))
    }
}

class PlaybackService : MediaSessionService() {
    private var session: MediaSession? = null
    override fun onCreate() { super.onCreate(); session = MediaSession.Builder(this, MusicHub.player(this)).build() }
    override fun onGetSession(controllerInfo: MediaSession.ControllerInfo) = session
    override fun onTaskRemoved(rootIntent: Intent?) { if (!MusicHub.player(this).playWhenReady) stopSelf() }
    override fun onDestroy() { session?.release(); session = null; super.onDestroy() }
}

class MusicPlayerActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AColor.TRANSPARENT),
        )
        setContent { PjTheme { MusicScreen(MusicHub.player(this), onBack = { finish() }) } }
    }
}

private fun formatLabel(p: ExoPlayer): String {
    val f = p.audioFormat ?: return ""
    val parts = ArrayList<String>()
    if (f.sampleRate > 0) parts += "%.1f KHZ".format(f.sampleRate / 1000f)
    if (f.bitrate > 0) parts += "${f.bitrate / 1000} KBPS"
    f.sampleMimeType?.let {
        parts += when (it) {
            "audio/mpeg" -> "MP3"; "audio/mp4a-latm" -> when {
                (f.codecs ?: "").startsWith("mp4a.40.2") -> "AAC LC"
                (f.codecs ?: "").startsWith("mp4a.40.5") || (f.codecs ?: "").startsWith("mp4a.40.29") -> "HE-AAC"
                else -> "AAC"
            }; "audio/flac" -> "FLAC"
            else -> it.substringAfter('/').uppercase()
        }
    }
    return parts.joinToString("  ")
}

@Composable
private fun MusicScreen(player: ExoPlayer, onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var pos by remember { mutableLongStateOf(0L) }
    var dur by remember { mutableLongStateOf(0L) }
    var playing by remember { mutableStateOf(player.isPlaying) }
    var idx by remember { mutableIntStateOf(player.currentMediaItemIndex) }
    var repeat by remember { mutableIntStateOf(player.repeatMode) }
    var shuffle by remember { mutableStateOf(player.shuffleModeEnabled) }
    var fmt by remember { mutableStateOf("") }
    LaunchedEffect(player) {
        while (true) {
            pos = player.currentPosition; dur = player.duration.coerceAtLeast(0)
            playing = player.isPlaying; idx = player.currentMediaItemIndex
            repeat = player.repeatMode; shuffle = player.shuffleModeEnabled
            fmt = formatLabel(player)
            delay(250)
        }
    }
    val queue = MusicHub.queue
    val mediaId = player.currentMediaItem?.mediaId
    @Suppress("UNUSED_VARIABLE") val tagV = MusicTags.version   // re-read when song details are edited
    val item = (queue.firstOrNull { it.id.toString() == mediaId } ?: queue.getOrNull(idx))?.let { MusicTags.apply(it) }
    var art by remember(item?.id, tagV) { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(item?.id, tagV) { art = item?.let { withContext(Dispatchers.IO) { loadAudioArt(ctx, it) } } }
    val avg = remember(art) {
        art?.let { Color(Bitmap.createScaledBitmap(it, 1, 1, true).getPixel(0, 0)) } ?: Pj.folder
    }
    var dialog by remember { mutableStateOf(0) } // 1 songs, 2 search, 3 queue
    var sleepJob by remember { mutableStateOf<Job?>(null) }
    var showEq by remember { mutableStateOf(false) }
    var showTags by remember { mutableStateOf(false) }
    var menu by remember { mutableStateOf(false) }
    var sleepMenu by remember { mutableStateOf(false) }
    var customTimer by remember { mutableStateOf(false) }
    var showList by remember { mutableStateOf(false) }

    Column(
        Modifier.fillMaxSize()
            .background(Brush.verticalGradient(listOf(lerp(avg, Color.Black, 0.45f), Color(0xFF0B0D12))))
            .statusBarsPadding().navigationBarsPadding().padding(horizontal = 18.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onBack) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back") }
            Spacer(Modifier.weight(1f))
            Box {
                IconButton({ menu = true }) { Icon(Icons.Default.MoreVert, "More") }
                DropdownMenu(menu, { menu = false }) {
                    DropdownMenuItem(text = { Text("Equalizer") }, onClick = { menu = false; showEq = true })
                    DropdownMenuItem(text = { Text("Edit details & album art") }, onClick = { menu = false; showTags = true })
                    DropdownMenuItem(text = { Text("Sleep timer") }, onClick = { menu = false; sleepMenu = true })
                }
            }
        }
        Box(Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(28.dp)).background(Color(0x33000000))) {
            val b = art
            if (b != null) Image(b.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
            else AnimatedArt(playing)
        }
        if (item != null && item.id < 0) {
            Button({ DownloadService.start(ctx, item.uri.toString(), item.title, audio = true, artist = item.artist, trackId = item.id) },
                Modifier.align(Alignment.CenterHorizontally).padding(top = 8.dp)) {
                Icon(Icons.Default.Download, null); Spacer(Modifier.width(8.dp)); Text("Download M4A")
            }
        }
        Spacer(Modifier.height(16.dp))
        Pill(item?.title ?: "Nothing playing", 22, FontWeight.Bold)
        Spacer(Modifier.height(6.dp))
        Pill(item?.artist ?: "", 16, FontWeight.SemiBold)
        Spacer(Modifier.height(16.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ChipBtn(Icons.Default.GraphicEq, Prefs.eqAuto) { showEq = true }
                Box {
                    ChipBtn(Icons.Default.Timer, sleepJob?.isActive == true) { sleepMenu = true }
                    DropdownMenu(sleepMenu, { sleepMenu = false }) {
                        DropdownMenuItem(text = { Text("Custom…") }, onClick = { sleepMenu = false; customTimer = true })
                        listOf(0, 15, 30, 60).forEach { m ->
                            DropdownMenuItem(
                                text = { Text(if (m == 0) "Off" else "$m min") },
                                onClick = {
                                    sleepMenu = false; sleepJob?.cancel(); sleepJob = null
                                    if (m > 0) {
                                        sleepJob = scope.launch { delay(m * 60_000L); player.pause() }
                                        Toast.makeText(ctx, "Sleep timer: $m min", Toast.LENGTH_SHORT).show()
                                    }
                                },
                            )
                        }
                    }
                }
            }
            ChipBtn(Icons.Default.QueueMusic, showList) { showList = true }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                ChipBtn(if (repeat == Player.REPEAT_MODE_ONE) Icons.Default.RepeatOne else Icons.Default.Repeat, repeat != Player.REPEAT_MODE_OFF) {
                    player.repeatMode = when (repeat) {
                        Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
                        Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
                        else -> Player.REPEAT_MODE_OFF
                    }
                }
                ChipBtn(Icons.Default.Shuffle, shuffle) { player.shuffleModeEnabled = !shuffle }
            }
        }
        Spacer(Modifier.weight(1f))
        var scrub by remember { mutableStateOf<Float?>(null) }
        val frac = if (dur > 0) (pos.toFloat() / dur).coerceIn(0f, 1f) else 0f
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Text(fmtDur(scrub?.let { (it * dur).toLong() } ?: pos), fontSize = 12.sp)
            PjSeekBar(
                scrub ?: frac,
                { scrub = it },
                { scrub?.let { f -> if (dur > 0) player.seekTo((f * dur).toLong()) }; scrub = null },
                Modifier.weight(1f).padding(horizontal = 10.dp),
            )
            Text(fmtDur(dur), fontSize = 12.sp, color = Pj.dim)
        }
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
            RoundCtl(Icons.Default.SkipPrevious, 46.dp, 24.dp) { player.seekToPrevious() }
            RoundCtl(Icons.Default.FastRewind, 62.dp, 30.dp) { player.seekTo((player.currentPosition - 10_000).coerceAtLeast(0)) }
            RoundCtl(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow, 92.dp, 52.dp) { if (player.isPlaying) player.pause() else player.play() }
            RoundCtl(Icons.Default.FastForward, 62.dp, 30.dp) { player.seekTo(player.currentPosition + 10_000) }
            RoundCtl(Icons.Default.SkipNext, 46.dp, 24.dp) { player.seekToNext() }
        }
        if (fmt.isNotEmpty()) {
            Text(
                fmt, fontSize = 11.sp, fontWeight = FontWeight.Bold, color = Color.White.copy(alpha = 0.7f),
                modifier = Modifier.align(Alignment.CenterHorizontally).padding(top = 8.dp).clip(RoundedCornerShape(50))
                    .background(Color.White.copy(alpha = 0.07f)).padding(horizontal = 14.dp, vertical = 5.dp),
            )
        }
        Spacer(Modifier.height(8.dp))
    }

    if (customTimer) {
        var minutes by remember { mutableStateOf("") }
        val m = minutes.toLongOrNull() ?: 0L
        AlertDialog(
            onDismissRequest = { customTimer = false },
            title = { Text("Sleep timer") },
            text = {
                OutlinedTextField(minutes, { v -> minutes = v.filter { it.isDigit() }.take(4) }, singleLine = true, label = { Text("Minutes") },
                    keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(keyboardType = androidx.compose.ui.text.input.KeyboardType.Number))
            },
            confirmButton = {
                TextButton({
                    customTimer = false; sleepJob?.cancel()
                    sleepJob = scope.launch { delay(m * 60_000L); player.pause() }
                    Toast.makeText(ctx, "Sleep timer: $m min", Toast.LENGTH_SHORT).show()
                }, enabled = m > 0) { Text("Start") }
            },
            dismissButton = { TextButton({ customTimer = false }) { Text("Cancel") } },
        )
    }
    if (showList) PlaylistScreen(player) { showList = false }

    if (dialog != 0) {
        SongsDialog(
            title = when (dialog) { 3 -> "Queue"; 2 -> "Search"; else -> "All songs" },
            songs = queue, searchable = dialog == 2, current = idx,
            onPick = { i -> player.seekTo(i, 0L); player.play(); dialog = 0 },
            onDismiss = { dialog = 0 },
        )
    }
    if (showEq) EqualizerDialog(MusicHub.eq, MusicHub.auto) { showEq = false }
    if (showTags && item != null) TagEditorDialog(item) { showTags = false }
}

private fun openEq(ctx: Context, player: ExoPlayer) {
    val i = Intent(AudioEffect.ACTION_DISPLAY_AUDIO_EFFECT_CONTROL_PANEL)
        .putExtra(AudioEffect.EXTRA_AUDIO_SESSION, player.audioSessionId)
        .putExtra(AudioEffect.EXTRA_PACKAGE_NAME, ctx.packageName)
        .putExtra(AudioEffect.EXTRA_CONTENT_TYPE, AudioEffect.CONTENT_TYPE_MUSIC)
    try { ctx.startActivity(i) } catch (_: ActivityNotFoundException) {
        Toast.makeText(ctx, "No system equalizer found", Toast.LENGTH_SHORT).show()
    }
}

@Composable
private fun Pill(text: String, sp: Int, w: FontWeight) {
    Text(
        text, fontSize = sp.sp, fontWeight = w, maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.clip(RoundedCornerShape(18.dp)).background(Color.White.copy(alpha = 0.12f)).padding(horizontal = 16.dp, vertical = 6.dp),
    )
}

@Composable
private fun TimePill(t: String) {
    Text(
        t, fontSize = 13.sp, fontWeight = FontWeight.Bold,
        modifier = Modifier.clip(RoundedCornerShape(14.dp)).background(Color(0x99000000)).padding(horizontal = 12.dp, vertical = 5.dp),
    )
}

@Composable
private fun ChipBtn(icon: ImageVector, active: Boolean, onClick: () -> Unit) {
    Box(
        Modifier.clip(RoundedCornerShape(22.dp)).background(Color.White.copy(alpha = if (active) 0.25f else 0.1f))
            .clickable(onClick = onClick).padding(horizontal = 18.dp, vertical = 12.dp),
    ) { Icon(icon, null, tint = if (active) Pj.blue else Color.White.copy(alpha = 0.7f)) }
}

@Composable
private fun RoundCtl(icon: ImageVector, size: androidx.compose.ui.unit.Dp, iconSize: androidx.compose.ui.unit.Dp, onClick: () -> Unit) {
    Box(Modifier.size(size).clip(CircleShape).background(Color.Black).clickable(onClick = onClick), Alignment.Center) {
        Icon(icon, null, tint = Color.White, modifier = Modifier.size(iconSize))
    }
}

@Composable
private fun BarIcon(icon: ImageVector, onClick: () -> Unit) {
    IconButton(onClick) { Icon(icon, null, tint = Color(0xFF9E9E9E), modifier = Modifier.size(34.dp)) }
}

/** Waveform-style seek bar (bar heights are decorative; progress and seeking are real). */
@Composable
private fun WaveSeek(progress: Float, seed: Long, onSeek: (Float) -> Unit, modifier: Modifier) {
    val bars = remember(seed) { val r = java.util.Random(seed); List(56) { 0.22f + r.nextFloat() * 0.78f } }
    var drag by remember { mutableStateOf<Float?>(null) }
    val shown = drag ?: progress
    Canvas(
        modifier
            .pointerInput(Unit) { detectTapGestures { onSeek((it.x / size.width).coerceIn(0f, 1f)) } }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = { drag = (it.x / size.width).coerceIn(0f, 1f) },
                    onDragEnd = { drag?.let(onSeek); drag = null },
                    onDragCancel = { drag = null },
                    onHorizontalDrag = { change, _ -> drag = (change.position.x / size.width).coerceIn(0f, 1f) },
                )
            },
    ) {
        val w = size.width / bars.size
        bars.forEachIndexed { i, h ->
            val x = i * w + w / 2
            val played = (i + 0.5f) / bars.size <= shown
            drawLine(
                color = if (played) Color.White else Color.White.copy(alpha = 0.3f),
                start = Offset(x, size.height / 2 - h * size.height / 2),
                end = Offset(x, size.height / 2 + h * size.height / 2),
                strokeWidth = w * 0.55f, cap = StrokeCap.Round,
            )
        }
    }
}

@Composable
private fun SongsDialog(
    title: String, songs: List<AudioItem>, searchable: Boolean, current: Int,
    onPick: (Int) -> Unit, onDismiss: () -> Unit,
) {
    var q by remember { mutableStateOf("") }
    val shown = songs.withIndex().filter { q.isBlank() || it.value.title.contains(q, true) || it.value.artist.contains(q, true) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = {
            Column {
                if (searchable) OutlinedTextField(q, { q = it }, singleLine = true, placeholder = { Text("Title or artist") }, modifier = Modifier.fillMaxWidth())
                LazyColumn(Modifier.heightIn(max = 380.dp)) {
                    itemsIndexed(shown) { _, (i, s) ->
                        Row(Modifier.fillMaxWidth().clickable { onPick(i) }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                            AudioThumb(s, Modifier.size(44.dp).clip(RoundedCornerShape(8.dp)))
                            Spacer(Modifier.width(12.dp))
                            Column(Modifier.weight(1f)) {
                                Text(s.title, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (i == current) Pj.blue else Color.Unspecified)
                                Text(s.artist, fontSize = 12.sp, color = Pj.dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text("Close") } },
    )
}

/** Compact "now playing" bar shown under the Music list; tap to open the full player. */
@Composable
fun MusicMiniBar() {
    val ctx = LocalContext.current
    var item by remember { mutableStateOf<AudioItem?>(MusicHub.current()) }
    var playing by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) {
        while (true) {
            item = MusicHub.current()
            playing = MusicHub.hasQueue && MusicHub.player(ctx).isPlaying
            delay(500)
        }
    }
    val it = item ?: return
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp).clip(RoundedCornerShape(14.dp)).background(Pj.card)
            .clickable { ctx.startActivity(Intent(ctx, MusicPlayerActivity::class.java)) }.padding(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        AudioThumb(it, Modifier.size(40.dp).clip(RoundedCornerShape(8.dp)))
        Column(Modifier.weight(1f).padding(horizontal = 10.dp)) {
            Text(it.title, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(it.artist, fontSize = 11.sp, color = Pj.dim, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        IconButton({ MusicHub.togglePlay() }, Modifier.size(40.dp)) {
            Icon(if (playing) Icons.Default.Pause else Icons.Default.PlayArrow, "Play/Pause", Modifier.size(24.dp))
        }
    }
}
