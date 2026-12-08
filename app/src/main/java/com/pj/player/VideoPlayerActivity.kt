package com.pj.player

import android.content.Intent
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.*
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlin.math.min

data class Lang(val code: String, val name: String)

val DUB_LANGS = listOf(
    Lang("en", "English"), Lang("hi", "Hindi"), Lang("bn", "Bengali"), Lang("es", "Spanish"),
    Lang("fr", "French"), Lang("de", "German"), Lang("ar", "Arabic"), Lang("ja", "Japanese"),
    Lang("zh", "Chinese"), Lang("ru", "Russian"), Lang("pt", "Portuguese"), Lang("ta", "Tamil"), Lang("ur", "Urdu"),
)

class PlayerUiState {
    var uri by mutableStateOf<Uri?>(null)
    var title by mutableStateOf("")
    var controlsVisible by mutableStateOf(true)
    var interaction by mutableIntStateOf(0)
    var locked by mutableStateOf(false)
    var unlockVisible by mutableStateOf(false)
    var softwareDecoder by mutableStateOf(false)
    var dubOn by mutableStateOf(false)
    var dubState by mutableStateOf(LiveDubbingManager.State.OFF)
    var srcLang by mutableStateOf("en")
    var tgtLang by mutableStateOf("hi")
    var scale by mutableStateOf(VideoScale.FIT)
    var speed by mutableFloatStateOf(1f)
    var isPlaying by mutableStateOf(false)
    var buffering by mutableStateOf(false)
    var positionMs by mutableLongStateOf(0L)
    var durationMs by mutableLongStateOf(0L)
    var videoSize by mutableStateOf(IntSize.Zero)
    var showLangDialog by mutableStateOf(false)
    var dubMode by mutableStateOf(DubMode.OFFLINE)
    var apiKey by mutableStateOf("")
    var apiModel by mutableStateOf("gemini-2.5-flash")
    var packState by mutableStateOf(PackState())
    fun touch() { interaction++ }
}

interface PlayerActions {
    fun back()
    fun toggleDecoder()
    fun setDubbing(on: Boolean)
    fun applyLanguages(src: String, tgt: String)
    fun seekTo(ms: Long)
    fun seekBy(ms: Long)
    fun saveDubSettings(mode: DubMode, apiKey: String, model: String)
    fun downloadPack(src: String, tgt: String)
    fun cancelDownload()
    fun isModelInstalled(lang: String): Boolean
    fun openUrl(url: String)
}

@OptIn(UnstableApi::class)
class VideoPlayerActivity : ComponentActivity(), PlayerActions {

    private val ui = PlayerUiState()
    private val processor = DubbingAudioProcessor()
    private lateinit var manager: LiveDubbingManager
    private var player by mutableStateOf<ExoPlayer?>(null)
    private var dubJob: Job? = null
    private var dlJob: Job? = null
    private lateinit var packs: OfflinePackManager
    private val prefs by lazy { getSharedPreferences("pj_player", MODE_PRIVATE) }
    @Volatile private var holdingForDub = false

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) { finish(); return@registerForActivityResult }
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        open(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        hideSystemBars()

        manager = LiveDubbingManager(applicationContext, lifecycleScope)
        packs = OfflinePackManager(applicationContext)
        lifecycleScope.launch { packs.state.collect { ui.packState = it } }
        ui.dubMode = runCatching { DubMode.valueOf(prefs.getString("mode", "OFFLINE")!!) }.getOrDefault(DubMode.OFFLINE)
        ui.apiKey = prefs.getString("apiKey", "") ?: ""
        ui.apiModel = prefs.getString("apiModel", "gemini-2.5-flash") ?: "gemini-2.5-flash"
        ui.srcLang = prefs.getString("src", "en") ?: "en"
        ui.tgtLang = prefs.getString("tgt", "hi") ?: "hi"
        processor.pcmListener = DubbingAudioProcessor.PcmListener { pcm, sr -> manager.onPcm(pcm, sr) }
        processor.flushListener = Runnable { manager.flush() }
        lifecycleScope.launch { manager.state.collect { ui.dubState = it } }
        lifecycleScope.launch {
            manager.error.collect { e ->
                if (e != null) {
                    toast(e); ui.dubOn = false; processor.duckingEnabled = false
                }
            }
        }

        setContent {
            MaterialTheme(colorScheme = darkColorScheme()) {
                player?.let { VideoPlayerScreen(it, ui, this) }
            }
        }

        val uri = intent?.data
            ?: @Suppress("DEPRECATION") intent?.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        if (uri != null) open(uri) else picker.launch(arrayOf("video/*"))
    }

    private var items: List<MediaItem> = emptyList()

    private fun mediaItem(uri: Uri, title: String) = MediaItem.Builder().setUri(uri)
        .setMediaMetadata(MediaMetadata.Builder().setTitle(title).build()).build()

    private fun open(uri: Uri) {
        val title = intent?.getStringExtra("title") ?: displayName(uri) ?: uri.lastPathSegment ?: "Video"
        val queue = PlaybackQueue.items
        var start = 0
        items = if (queue.any { it.uri == uri }) {
            start = queue.indexOfFirst { it.uri == uri }
            queue.map { mediaItem(it.uri, it.name) }
        } else listOf(mediaItem(uri, title))
        ui.uri = uri
        ui.title = title
        player = buildPlayer(ui.softwareDecoder).also {
            it.setMediaItems(items, start, 0L); it.prepare(); it.playWhenReady = true
        }
    }

    private fun displayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull()

    private fun buildPlayer(software: Boolean): ExoPlayer {
        val selector = MediaCodecSelector { mime, secure, tunneling ->
            val infos = MediaCodecUtil.getDecoderInfos(mime, secure, tunneling)
            if (software) infos.sortedBy { it.hardwareAccelerated } // software codecs first
            else infos.sortedByDescending { it.hardwareAccelerated }
        }
        val factory = DubbingRenderersFactory(this, processor).apply {
            setMediaCodecSelector(selector)
            setEnableDecoderFallback(true)
        }
        return ExoPlayer.Builder(this, factory)
            .setAudioAttributes(AudioAttributes.DEFAULT, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
            .also { p ->
                p.setPlaybackSpeed(ui.speed)
                p.addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        ui.isPlaying = isPlaying
                        if (!ui.dubOn || holdingForDub) return
                        if (isPlaying) manager.resume() else manager.pause() // pause/buffer => stop TTS
                    }
                    override fun onPositionDiscontinuity(
                        oldPosition: Player.PositionInfo, newPosition: Player.PositionInfo, reason: Int,
                    ) {
                        if (reason == Player.DISCONTINUITY_REASON_SEEK ||
                            reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT
                        ) manager.flush()
                    }
                    override fun onPlaybackStateChanged(state: Int) {
                        ui.buffering = state == Player.STATE_BUFFERING
                    }
                    override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
                        item?.mediaMetadata?.title?.toString()?.let { ui.title = it }
                        item?.localConfiguration?.uri?.let { ui.uri = it }
                        if (ui.dubOn) manager.flush()
                    }
                    override fun onVideoSizeChanged(v: VideoSize) {
                        ui.videoSize = IntSize(v.width, v.height)
                    }
                    override fun onPlayerError(error: PlaybackException) {
                        if (!ui.softwareDecoder && error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED) {
                            toggleDecoder()
                        } else toast("Playback error: ${error.errorCodeName}")
                    }
                })
            }
    }

    // ---------------- PlayerActions ----------------
    override fun back() = finish()

    override fun toggleDecoder() {
        val old = player ?: return
        val pos = old.currentPosition
        val play = old.playWhenReady
        val idx = old.currentMediaItemIndex
        ui.softwareDecoder = !ui.softwareDecoder
        old.release()
        player = buildPlayer(ui.softwareDecoder).also {
            it.setMediaItems(items, idx, pos); it.prepare(); it.playWhenReady = play
        }
        toast(if (ui.softwareDecoder) "Software decoder" else "Hardware decoder")
    }

    override fun seekTo(ms: Long) { player?.seekTo(ms) }
    override fun seekBy(ms: Long) {
        val p = player ?: return
        p.seekTo((p.currentPosition + ms).coerceIn(0, if (p.duration > 0) p.duration else Long.MAX_VALUE))
    }

    override fun applyLanguages(src: String, tgt: String) {
        ui.srcLang = src; ui.tgtLang = tgt
        prefs.edit().putString("src", src).putString("tgt", tgt).apply()
        if (ui.dubOn) setDubbing(true) // restart with new pair
    }

    override fun setDubbing(on: Boolean) {
        dubJob?.cancel()
        if (!on) {
            holdingForDub = false
            ui.dubOn = false
            processor.duckingEnabled = false
            manager.disable()
            return
        }
        if (ui.dubMode == DubMode.ONLINE && ui.apiKey.isBlank()) {
            toast("Enter your API key first"); ui.dubOn = false; ui.showLangDialog = true; return
        }
        if (ui.dubMode == DubMode.OFFLINE && !packs.isInstalled(ui.srcLang)) {
            toast("Download the offline pack first"); ui.dubOn = false; ui.showLangDialog = true; return
        }
        val p = player ?: return
        ui.dubOn = true
        dubJob = lifecycleScope.launch {
            val wasPlaying = p.playWhenReady
            holdingForDub = true
            try {
                p.pause()
                processor.duckingEnabled = true
                manager.enable(ui.srcLang, ui.tgtLang, ui.dubMode, ui.apiKey, ui.apiModel)
                delay(2000) // 2.0 s sync hold while models/TTS spin up
                withTimeoutOrNull(4000) { manager.state.first { it != LiveDubbingManager.State.STARTING } }
            } finally {
                holdingForDub = false
            }
            if (manager.state.value == LiveDubbingManager.State.ERROR) {
                ui.dubOn = false; processor.duckingEnabled = false
            }
            if (wasPlaying) p.play()
        }
    }

    override fun saveDubSettings(mode: DubMode, apiKey: String, model: String) {
        ui.dubMode = mode; ui.apiKey = apiKey; ui.apiModel = model.ifBlank { "gemini-2.5-flash" }
        // NOTE: for release builds consider EncryptedSharedPreferences for the API key.
        prefs.edit().putString("mode", mode.name).putString("apiKey", apiKey).putString("apiModel", ui.apiModel).apply()
    }
    override fun downloadPack(src: String, tgt: String) {
        dlJob?.cancel(); dlJob = lifecycleScope.launch { packs.download(src, tgt) }
    }
    override fun cancelDownload() { dlJob?.cancel() }
    override fun isModelInstalled(lang: String) = packs.isInstalled(lang)
    override fun openUrl(url: String) {
        runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) }
    }

    // ---------------- lifecycle ----------------
    private fun hideSystemBars() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus); if (hasFocus) hideSystemBars()
    }
    override fun onStop() { super.onStop(); player?.pause() }
    override fun onDestroy() {
        manager.disable(); player?.release(); player = null; super.onDestroy()
    }
    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}

// =====================================================================================
// Compose UI
// =====================================================================================
@OptIn(UnstableApi::class)
@Composable
fun VideoPlayerScreen(player: ExoPlayer, ui: PlayerUiState, actions: PlayerActions) {
    var pinch by remember { mutableFloatStateOf(1f) }
    var container by remember { mutableStateOf(IntSize.Zero) }

    // Poll position.
    LaunchedEffect(player) {
        while (true) {
            ui.positionMs = player.currentPosition
            ui.durationMs = player.duration.coerceAtLeast(0)
            delay(250)
        }
    }
    // Auto-hide controls / unlock icon.
    LaunchedEffect(ui.controlsVisible, ui.isPlaying, ui.interaction) {
        if (ui.controlsVisible && ui.isPlaying) { delay(4000); ui.controlsVisible = false }
    }
    LaunchedEffect(ui.unlockVisible, ui.interaction) {
        if (ui.unlockVisible) { delay(3000); ui.unlockVisible = false }
    }

    // 100% native-pixel scale when fitted.
    val nativeScale = remember(ui.videoSize, container) {
        val v = ui.videoSize
        if (v.width == 0 || container.width == 0) 1f
        else 1f / min(container.width.toFloat() / v.width, container.height.toFloat() / v.height)
    }
    val baseScale = if (ui.scale == VideoScale.ORIGINAL) nativeScale else 1f
    val animatedPinch by animateFloatAsState(pinch, label = "pinch")
    val liveScale = baseScale * animatedPinch.coerceIn(0.5f, 4f)

    Box(Modifier.fillMaxSize().background(Color.Black).onSizeChanged { container = it }) {

        AndroidView(
            modifier = Modifier.fillMaxSize().graphicsLayer { scaleX = liveScale; scaleY = liveScale },
            factory = { ctx ->
                PlayerView(ctx).apply {
                    useController = false
                    setShutterBackgroundColor(android.graphics.Color.BLACK)
                    setKeepContentOnPlayerReset(true)
                }
            },
            update = {
                it.player = player
                it.resizeMode = when (ui.scale) {
                    VideoScale.STRETCH -> AspectRatioFrameLayout.RESIZE_MODE_FILL
                    VideoScale.CROP -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
                    else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
                }
            },
        )

        MxPlayerGestureOverlay(
            locked = ui.locked,
            videoScale = ui.scale,
            positionMs = { player.currentPosition },
            durationMs = { player.duration.coerceAtLeast(0) },
            onSeekTo = { actions.seekTo(it); ui.touch() },
            onTap = {
                if (ui.locked) { ui.unlockVisible = !ui.unlockVisible; ui.touch() }
                else { ui.controlsVisible = !ui.controlsVisible; ui.touch() }
            },
            onDoubleTapSeek = { fwd -> actions.seekBy(if (fwd) 10_000 else -10_000) },
            onPinchProgress = { pinch = it },
            onScaleChange = { ui.scale = it },
        )

        // ---- Controls ----
        AnimatedVisibility(ui.controlsVisible && !ui.locked, Modifier.align(Alignment.TopCenter), enter = fadeIn(), exit = fadeOut()) {
            TopBar(ui, actions)
        }
        AnimatedVisibility(ui.controlsVisible && !ui.locked, Modifier.align(Alignment.BottomCenter), enter = fadeIn(), exit = fadeOut()) {
            BottomBar(player, ui, actions)
        }

        AnimatedVisibility(
            ui.controlsVisible && !ui.locked && !ui.buffering, Modifier.align(Alignment.Center),
            enter = fadeIn(), exit = fadeOut(),
        ) { CenterControls(player, ui, actions) }
        if (ui.buffering) CircularProgressIndicator(Modifier.align(Alignment.Center), color = Pj.accent)

        // Locked: only an unlock icon, top-left.
        AnimatedVisibility(ui.locked && ui.unlockVisible, Modifier.align(Alignment.TopStart).padding(24.dp)) {
            IconButton(
                onClick = { ui.locked = false; ui.unlockVisible = false; ui.controlsVisible = true; ui.touch() },
                modifier = Modifier.clip(RoundedCornerShape(50)).background(Color.Black.copy(alpha = 0.6f)),
            ) { Icon(Icons.Default.LockOpen, "Unlock", tint = Color.White) }
        }

        // Dub sync indicator
        if (ui.dubState == LiveDubbingManager.State.STARTING) {
            Row(
                Modifier.align(Alignment.TopCenter).padding(top = 84.dp).clip(RoundedCornerShape(16.dp))
                    .background(Color.Black.copy(alpha = 0.7f)).padding(horizontal = 20.dp, vertical = 14.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp, color = Color.White)
                Text("Syncing auto dub…", color = Color.White)
            }
        }

        if (ui.showLangDialog) LanguageDialog(ui, actions)
    }
}

private object Pj {
    val accent = Color(0xFF22D3EE)
    val accent2 = Color(0xFF6366F1)
    val glass = Color(0xA00B0F14)
    val dim = Color(0xB3FFFFFF)
    val brand get() = Brush.linearGradient(listOf(accent, accent2))
}

@Composable
private fun GlassButton(icon: ImageVector, desc: String, size: Dp = 40.dp, iconSize: Dp = 22.dp, onClick: () -> Unit) {
    Box(Modifier.size(size).clip(CircleShape).background(Pj.glass).clickable(onClick = onClick), Alignment.Center) {
        Icon(icon, desc, tint = Color.White, modifier = Modifier.size(iconSize))
    }
}

@Composable
private fun ToolButton(icon: ImageVector, label: String, onClick: () -> Unit) {
    Column(
        Modifier.clip(RoundedCornerShape(12.dp)).clickable(onClick = onClick).padding(horizontal = 14.dp, vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Icon(icon, label, tint = Color.White, modifier = Modifier.size(22.dp))
        Text(label, color = Pj.dim, fontSize = 11.sp)
    }
}

@Composable
private fun TopBar(ui: PlayerUiState, actions: PlayerActions) {
    Row(
        Modifier.fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.8f), Color.Transparent)))
            .statusBarsPadding().padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        GlassButton(Icons.AutoMirrored.Filled.ArrowBack, "Back") { actions.back() }
        Column(Modifier.weight(1f)) {
            Text(ui.title, color = Color.White, fontSize = 15.sp, fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            val res = if (ui.videoSize.height > 0) "${ui.videoSize.height}p  •  " else ""
            Text("$res${if (ui.softwareDecoder) "Software" else "Hardware"} decoder", color = Pj.dim, fontSize = 11.sp)
        }
        Text(
            if (ui.softwareDecoder) "SW" else "HW", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold,
            modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(Pj.glass)
                .clickable { actions.toggleDecoder(); ui.touch() }.padding(horizontal = 10.dp, vertical = 8.dp),
        )
        val on = ui.dubOn
        Row(
            Modifier.clip(RoundedCornerShape(50))
                .background(if (on) Pj.brand else Brush.linearGradient(listOf(Pj.glass, Pj.glass)))
                .clickable { actions.setDubbing(!ui.dubOn); ui.touch() }.padding(horizontal = 14.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Icon(Icons.Default.GraphicEq, null, tint = Color.White, modifier = Modifier.size(18.dp))
            Text("Auto Dub", color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        }
        Text(
            "${ui.srcLang.uppercase()} → ${ui.tgtLang.uppercase()}", color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium,
            modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(Pj.glass)
                .clickable { ui.showLangDialog = true; ui.touch() }.padding(horizontal = 10.dp, vertical = 8.dp),
        )
    }
}

@Composable
private fun CenterControls(player: ExoPlayer, ui: PlayerUiState, actions: PlayerActions) {
    Row(horizontalArrangement = Arrangement.spacedBy(26.dp), verticalAlignment = Alignment.CenterVertically) {
        GlassButton(Icons.Default.Replay10, "Back 10 seconds", 52.dp, 28.dp) { actions.seekBy(-10_000); ui.touch() }
        GlassButton(Icons.Default.SkipPrevious, "Previous", 52.dp, 28.dp) { player.seekToPrevious(); ui.touch() }
        Box(
            Modifier.size(78.dp).clip(CircleShape).background(Pj.brand)
                .clickable { if (player.isPlaying) player.pause() else player.play(); ui.touch() },
            Alignment.Center,
        ) {
            Icon(if (ui.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, "Play/Pause", tint = Color.White, modifier = Modifier.size(46.dp))
        }
        GlassButton(Icons.Default.SkipNext, "Next", 52.dp, 28.dp) { player.seekToNext(); ui.touch() }
        GlassButton(Icons.Default.Forward10, "Forward 10 seconds", 52.dp, 28.dp) { actions.seekBy(10_000); ui.touch() }
    }
}

@Composable
private fun BottomBar(player: ExoPlayer, ui: PlayerUiState, actions: PlayerActions) {
    var scrub by remember { mutableStateOf<Float?>(null) }
    val dur = ui.durationMs
    val frac = if (dur > 0) (ui.positionMs.toFloat() / dur).coerceIn(0f, 1f) else 0f
    val scrubMs = scrub?.let { (it * dur).toLong() }
    val thumb = rememberThumbnail(ui.uri, scrubMs)
    var speedMenu by remember { mutableStateOf(false) }

    Column(
        Modifier.fillMaxWidth()
            .background(Brush.verticalGradient(listOf(Color.Transparent, Color.Black.copy(alpha = 0.7f))))
            .navigationBarsPadding().padding(horizontal = 24.dp, vertical = 12.dp)
    ) {
        // Scrub preview bubble
        BoxWithConstraints(Modifier.fillMaxWidth().height(if (scrub != null) 104.dp else 0.dp)) {
            if (scrub != null) {
                val bubbleW = 132.dp
                Column(
                    Modifier.offset(x = (maxWidth - bubbleW) * scrub!!.coerceIn(0f, 1f)).width(bubbleW),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    thumb?.let {
                        Image(it.asImageBitmap(), null, Modifier.width(bubbleW).height(74.dp).clip(RoundedCornerShape(10.dp)))
                    }
                    Text(formatTime(scrubMs ?: 0), color = Color.White, fontSize = 13.sp, fontWeight = FontWeight.Medium)
                }
            }
        }
        Column(Modifier.clip(RoundedCornerShape(24.dp)).background(Pj.glass).padding(horizontal = 18.dp, vertical = 8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(formatTime(scrubMs ?: ui.positionMs), color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.Medium)
                Slider(
                    value = scrub ?: frac,
                    onValueChange = { scrub = it; ui.touch() },
                    onValueChangeFinished = { scrub?.let { actions.seekTo((it * dur).toLong()) }; scrub = null },
                    colors = SliderDefaults.colors(
                        thumbColor = Pj.accent, activeTrackColor = Pj.accent,
                        inactiveTrackColor = Color.White.copy(alpha = 0.25f),
                    ),
                    modifier = Modifier.weight(1f).padding(horizontal = 8.dp),
                )
                Text(formatTime(dur), color = Pj.dim, fontSize = 12.sp)
            }
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly, verticalAlignment = Alignment.CenterVertically) {
                ToolButton(Icons.Default.Lock, "Lock") { ui.locked = true; ui.unlockVisible = true; ui.controlsVisible = false; ui.touch() }
                ToolButton(Icons.Default.AspectRatio, ui.scale.label) {
                    val all = VideoScale.entries
                    ui.scale = all[(all.indexOf(ui.scale) + 1) % all.size]; ui.touch()
                }
                Box {
                    ToolButton(Icons.Default.Speed, "${ui.speed}x") { speedMenu = true; ui.touch() }
                    DropdownMenu(speedMenu, { speedMenu = false }) {
                        listOf(0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f).forEach { sp ->
                            DropdownMenuItem(
                                text = { Text("${sp}x") },
                                onClick = { ui.speed = sp; player.setPlaybackSpeed(sp); speedMenu = false },
                            )
                        }
                    }
                }
                ToolButton(Icons.Default.Tune, "Dub setup") { ui.showLangDialog = true; ui.touch() }
            }
        }
    }
}

@Composable
private fun LanguageDialog(ui: PlayerUiState, actions: PlayerActions) {
    var mode by remember { mutableStateOf(ui.dubMode) }
    var src by remember { mutableStateOf(ui.srcLang) }
    var tgt by remember { mutableStateOf(ui.tgtLang) }
    var key by remember { mutableStateOf(ui.apiKey) }
    var model by remember { mutableStateOf(ui.apiModel) }

    val srcLangs = if (mode == DubMode.OFFLINE) DUB_LANGS.filter { it.code in VOSK_MODELS } else DUB_LANGS
    val srcSel = if (srcLangs.any { it.code == src }) src else srcLangs.first().code
    val pack = ui.packState
    val installed = remember(srcSel, pack) { actions.isModelInstalled(srcSel) }

    AlertDialog(
        onDismissRequest = { ui.showLangDialog = false },
        title = { Text("Auto Dub") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(mode == DubMode.OFFLINE, { mode = DubMode.OFFLINE }, { Text("Offline (free)") })
                    FilterChip(mode == DubMode.ONLINE, { mode = DubMode.ONLINE }, { Text("Online API") })
                }
                Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                    LangColumn("Video language", srcLangs, srcSel, Modifier.weight(1f)) { src = it }
                    LangColumn("Dub into", DUB_LANGS, tgt, Modifier.weight(1f)) { tgt = it }
                }
                if (mode == DubMode.ONLINE) {
                    OutlinedTextField(key, { key = it }, label = { Text("Gemini API key") }, singleLine = true,
                        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth())
                    OutlinedTextField(model, { model = it }, label = { Text("Model") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                    TextButton({ actions.openUrl("https://aistudio.google.com/apikey") }) { Text("Get a free API key") }
                } else {
                    Text(
                        if (installed) "✓ Speech model installed" else "Speech model not installed (~50 MB)",
                        color = if (installed) Color(0xFF66BB6A) else MaterialTheme.colorScheme.error,
                    )
                    if (pack.running) {
                        LinearProgressIndicator(progress = { pack.progress }, modifier = Modifier.fillMaxWidth())
                        Text(pack.label, fontSize = 12.sp)
                        TextButton({ actions.cancelDownload() }) { Text("Cancel download") }
                    } else {
                        Button({ actions.downloadPack(srcSel, tgt) }, Modifier.fillMaxWidth()) {
                            Icon(Icons.Default.Download, null); Spacer(Modifier.width(8.dp))
                            Text(if (installed) "Download translation models" else "Download offline pack")
                        }
                        pack.error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
                        if (pack.label.isNotEmpty() && pack.error == null) Text(pack.label, fontSize = 12.sp)
                    }
                    Row {
                        TextButton({ actions.openUrl(voskModelUrl(srcSel)) }) { Text("Direct link (.zip)") }
                        TextButton({ actions.openUrl(VOSK_MODELS_PAGE) }) { Text("All models") }
                    }
                }
            }
        },
        confirmButton = {
            TextButton({
                ui.showLangDialog = false
                actions.saveDubSettings(mode, key.trim(), model.trim())
                actions.applyLanguages(srcSel, tgt)
            }) { Text("Apply") }
        },
        dismissButton = { TextButton({ ui.showLangDialog = false }) { Text("Cancel") } },
    )
}

@Composable
private fun LangColumn(label: String, langs: List<Lang>, selected: String, modifier: Modifier, onPick: (String) -> Unit) {
    Column(modifier) {
        Text(label, fontSize = 12.sp, color = MaterialTheme.colorScheme.primary)
        Column(Modifier.heightIn(max = 200.dp).verticalScroll(rememberScrollState())) {
            langs.forEach { l ->
                Row(Modifier.fillMaxWidth().clickable { onPick(l.code) }.padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                    RadioButton(l.code == selected, { onPick(l.code) })
                    Text(l.name, fontSize = 14.sp)
                }
            }
        }
    }
}

/** Debounced frame grab for local/remote files; null for streams that can't be scrubbed this way. */
@Composable
private fun rememberThumbnail(uri: Uri?, posMs: Long?): Bitmap? {
    val ctx = LocalContext.current
    var bmp by remember { mutableStateOf<Bitmap?>(null) }
    LaunchedEffect(posMs) {
        if (posMs == null || uri == null) return@LaunchedEffect
        delay(80)
        bmp = withContext(Dispatchers.IO) {
            val r = MediaMetadataRetriever()
            try {
                if (uri.scheme == "http" || uri.scheme == "https") r.setDataSource(uri.toString(), emptyMap())
                else r.setDataSource(ctx, uri)
                r.getFrameAtTime(posMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?.let { Bitmap.createScaledBitmap(it, 256, (256f * it.height / it.width).toInt().coerceAtLeast(1), true) }
            } catch (_: Throwable) { null } finally { runCatching { r.release() } }
        } ?: bmp
    }
    return bmp
}
