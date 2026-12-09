package com.pj.player

import android.app.PictureInPictureParams
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.util.Rational
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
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
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.mediacodec.MediaCodecUtil
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.*
import java.io.File
import java.util.Locale
import kotlin.math.min

class PlayerUiState {
    var uri by mutableStateOf<Uri?>(null)
    var title by mutableStateOf("")
    var controlsVisible by mutableStateOf(true)
    var interaction by mutableIntStateOf(0)
    var locked by mutableStateOf(false)
    var unlockVisible by mutableStateOf(false)
    var softwareDecoder by mutableStateOf(false)
    var scale by mutableStateOf(VideoScale.FIT)
    var speed by mutableFloatStateOf(1f)
    var isPlaying by mutableStateOf(false)
    var buffering by mutableStateOf(false)
    var positionMs by mutableLongStateOf(0L)
    var durationMs by mutableLongStateOf(0L)
    var videoSize by mutableStateOf(IntSize.Zero)
    var expanded by mutableStateOf(false)
    var audioOnly by mutableStateOf(false)
    var repeat by mutableIntStateOf(Player.REPEAT_MODE_OFF)
    var muted by mutableStateOf(false)
    var inPip by mutableStateOf(false)
    var dubOn by mutableStateOf(false)
    var dubPreparing by mutableStateOf(false)
    var dubStatus by mutableStateOf(DubStatus())
    var dubSrc by mutableStateOf("zh")
    var packState by mutableStateOf(PackState())
    var showDubDialog by mutableStateOf(false)
    var showTracks by mutableIntStateOf(0) // 0 none, 1 audio, 2 subtitles
    var showInfo by mutableStateOf(false)
    var stereoFormat by mutableIntStateOf(Stereo.OFF)
    var stereoOutput by mutableIntStateOf(Stereo.VR)
    var stereoSwap by mutableStateOf(false)
    var showStereo by mutableStateOf(false)
    fun touch() { interaction++ }
}

interface PlayerActions {
    fun back()
    fun toggleDecoder()
    fun seekTo(ms: Long)
    fun seekBy(ms: Long)
    fun cycleSpeed()
    fun screenshot()
    fun rotate()
    fun toggleAudioOnly()
    fun enterPip()
    fun cycleRepeat()
    fun toggleMute()
    fun toggleDub()
    fun dubSkipWait()
    fun saveDubSrc(src: String)
    fun downloadPack(src: String)
    fun cancelDownload()
    fun isModelInstalled(lang: String): Boolean
    fun openUrl(url: String)
    fun openTtsSettings()
    fun clearDubCache()
    fun isFavorite(): Boolean
    fun toggleFavorite()
}

@OptIn(UnstableApi::class)
class VideoPlayerActivity : ComponentActivity(), PlayerActions {

    private val ui = PlayerUiState()
    private val processor = DubbingAudioProcessor()
    private lateinit var dub: DubController
    private lateinit var packs: OfflinePackManager
    private var player by mutableStateOf<ExoPlayer?>(null)
    private var items: List<MediaItem> = emptyList()
    private var dubWasPlaying = false
    private var pendingAutoDub = false
    private var dlJob: Job? = null
    private var tickJob: Job? = null

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) { finish(); return@registerForActivityResult }
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        open(uri)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        WindowCompat.setDecorFitsSystemWindows(window, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (Build.VERSION.SDK_INT >= 28) {
            window.attributes = window.attributes.apply {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
            }
        }
        hideSystemBars()

        dub = DubController(applicationContext, lifecycleScope)
        packs = OfflinePackManager(applicationContext)
        ui.softwareDecoder = Prefs.softwareDecoder
        ui.dubSrc = Prefs.dubSrc
        pendingAutoDub = intent?.getBooleanExtra("autodub", false) == true

        lifecycleScope.launch { packs.state.collect { ui.packState = it } }
        lifecycleScope.launch {
            dub.status.collect { st ->
                ui.dubStatus = st
                if (st.phase == DubPhase.ERROR) {
                    toast(st.error ?: "Auto Dub failed"); stopDub()
                } else if (ui.dubPreparing && st.ready) {
                    ui.dubPreparing = false
                    if (dubWasPlaying) player?.play()
                }
            }
        }

        setContent { PjTheme { player?.let { VideoPlayerScreen(it, ui, this@VideoPlayerActivity) } } }

        val uri = intent?.data
            ?: @Suppress("DEPRECATION") intent?.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
        if (uri != null) open(uri) else picker.launch(arrayOf("video/*"))
    }

    // ---------------------------------------------------------------- open / build
    private fun idOf(uri: Uri?): Long = runCatching { ContentUris.parseId(uri!!) }.getOrDefault(-1L)

    private fun mediaItem(uri: Uri, title: String) = MediaItem.Builder().setUri(uri)
        .setMediaMetadata(MediaMetadata.Builder().setTitle(title).build()).build()

    private fun displayName(uri: Uri): String? = runCatching {
        contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use {
            if (it.moveToFirst()) it.getString(0) else null
        }
    }.getOrNull()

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
        Prefs.lastVideoId = idOf(uri)
        val saved = if (Prefs.resume) Prefs.position(uri.toString()) else 0L
        player = buildPlayer(ui.softwareDecoder).also {
            it.setMediaItems(items, start, if (saved > 5_000) saved else 0L)
            it.prepare(); it.playWhenReady = true
        }
        startTicker()
    }

    private fun startTicker() {
        tickJob?.cancel()
        tickJob = lifecycleScope.launch {
            while (true) {
                player?.let { p ->
                    ui.positionMs = p.currentPosition
                    ui.durationMs = p.duration.coerceAtLeast(0)
                    if (ui.dubOn) {
                        dub.tick(p.currentPosition, p.isPlaying, p.playbackParameters.speed)
                        processor.duckingEnabled = dub.covered(p.currentPosition) // original audio -> 15 % under the dub
                    }
                }
                delay(100)
            }
        }
    }

    private fun buildPlayer(software: Boolean): ExoPlayer {
        val selector = MediaCodecSelector { mime, secure, tunneling ->
            val infos = MediaCodecUtil.getDecoderInfos(mime, secure, tunneling)
            if (software) infos.sortedBy { it.hardwareAccelerated } else infos.sortedByDescending { it.hardwareAccelerated }
        }
        val factory = DubbingRenderersFactory(this, processor).apply {
            setMediaCodecSelector(selector)
            setEnableDecoderFallback(true)
            setExtensionRendererMode(DefaultRenderersFactory.EXTENSION_RENDERER_MODE_PREFER) // uses an FFmpeg extension if one is added
        }
        return ExoPlayer.Builder(this, factory)
            .setAudioAttributes(AudioAttributes.DEFAULT, true)
            .setHandleAudioBecomingNoisy(true)
            .build()
            .also { p ->
                p.setPlaybackSpeed(ui.speed)
                p.repeatMode = ui.repeat
                p.volume = if (ui.muted) 0f else 1f
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, ui.audioOnly).build()
                p.addListener(object : Player.Listener {
                    override fun onIsPlayingChanged(isPlaying: Boolean) { ui.isPlaying = isPlaying }
                    override fun onPlaybackStateChanged(state: Int) {
                        ui.buffering = state == Player.STATE_BUFFERING
                        if (state == Player.STATE_READY && pendingAutoDub) { pendingAutoDub = false; toggleDub() }
                    }
                    override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
                        if (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT) dub.flush()
                    }
                    override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
                        saveProgress()
                        item?.mediaMetadata?.title?.toString()?.let { ui.title = it }
                        item?.localConfiguration?.uri?.let { ui.uri = it; Prefs.lastVideoId = idOf(it) }
                        if (ui.dubOn) { stopDub(); toast("Auto Dub turned off for the next video") }
                    }
                    override fun onVideoSizeChanged(v: VideoSize) { ui.videoSize = IntSize(v.width, v.height) }
                    override fun onPlayerError(error: PlaybackException) {
                        if (!ui.softwareDecoder && error.errorCode == PlaybackException.ERROR_CODE_DECODER_INIT_FAILED) toggleDecoder()
                        else toast("Playback error: ${error.errorCodeName}")
                    }
                })
            }
    }

    private fun saveProgress() {
        val p = player ?: return
        val u = ui.uri ?: return
        val dur = p.duration
        Prefs.setPosition(u.toString(), if (dur > 0 && p.currentPosition > dur - 5_000) 0L else p.currentPosition)
    }

    // ---------------------------------------------------------------- PlayerActions
    override fun back() = finish()

    override fun toggleDecoder() {
        val old = player ?: return
        val pos = old.currentPosition; val play = old.playWhenReady; val idx = old.currentMediaItemIndex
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

    override fun cycleSpeed() {
        val all = listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f)
        ui.speed = all[(all.indexOf(ui.speed).let { if (it < 0) 2 else it } + 1) % all.size]
        player?.setPlaybackSpeed(ui.speed)
    }

    override fun screenshot() {
        val u = ui.uri ?: return
        val pos = ui.positionMs
        if (Build.VERSION.SDK_INT < 29) { toast("Screenshot needs Android 10+"); return }
        lifecycleScope.launch(Dispatchers.IO) {
            val r = MediaMetadataRetriever()
            val ok = try {
                if (u.scheme == "http" || u.scheme == "https") r.setDataSource(u.toString(), emptyMap()) else r.setDataSource(this@VideoPlayerActivity, u)
                val bmp = r.getFrameAtTime(pos * 1000, MediaMetadataRetriever.OPTION_CLOSEST)
                if (bmp == null) false else {
                    val cv = ContentValues().apply {
                        put(MediaStore.Images.Media.DISPLAY_NAME, "PJ_${System.currentTimeMillis()}.jpg")
                        put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                        put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/PJ Player")
                    }
                    val out = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv)
                    if (out == null) false else {
                        contentResolver.openOutputStream(out)?.use { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
                        true
                    }
                }
            } catch (_: Throwable) { false } finally { runCatching { r.release() } }
            withContext(Dispatchers.Main) { toast(if (ok) "Screenshot saved to Pictures/PJ Player" else "Couldn't capture this frame") }
        }
    }

    override fun rotate() {
        requestedOrientation = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    override fun toggleAudioOnly() {
        val p = player ?: return
        ui.audioOnly = !ui.audioOnly
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, ui.audioOnly).build()
        toast(if (ui.audioOnly) "Audio only" else "Video on")
    }

    override fun enterPip() {
        if (Build.VERSION.SDK_INT < 26 || !packageManager.hasSystemFeature(android.content.pm.PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            toast("Pop-up play isn't supported on this device"); return
        }
        val v = ui.videoSize
        val ratio = if (v.width > 0 && v.height > 0) (v.width.toFloat() / v.height).coerceIn(0.42f, 2.39f) else 16f / 9f
        runCatching {
            enterPictureInPictureMode(PictureInPictureParams.Builder().setAspectRatio(Rational((ratio * 1000).toInt(), 1000)).build())
        }
    }

    override fun cycleRepeat() {
        ui.repeat = when (ui.repeat) {
            Player.REPEAT_MODE_OFF -> Player.REPEAT_MODE_ALL
            Player.REPEAT_MODE_ALL -> Player.REPEAT_MODE_ONE
            else -> Player.REPEAT_MODE_OFF
        }
        player?.repeatMode = ui.repeat
    }

    override fun toggleMute() { ui.muted = !ui.muted; player?.volume = if (ui.muted) 0f else 1f }

    override fun toggleDub() {
        if (ui.dubOn) { stopDub(); return }
        val p = player ?: return
        if (!packs.isInstalled(ui.dubSrc)) {
            toast("Download the offline dubbing pack first"); ui.showDubDialog = true; return
        }
        val dur = p.duration
        if (dur <= 0 || dur == C.TIME_UNSET) { toast("Video isn't ready yet"); return }
        val u = ui.uri ?: return
        dubWasPlaying = p.playWhenReady
        ui.dubOn = true; ui.dubPreparing = true
        p.pause()
        dub.enable(u, dur, p.currentPosition, ui.dubSrc)
    }

    private fun stopDub() {
        dub.disable()
        ui.dubOn = false; ui.dubPreparing = false
        processor.duckingEnabled = false
    }

    override fun dubSkipWait() {
        ui.dubPreparing = false
        if (dubWasPlaying) player?.play()
    }

    override fun saveDubSrc(src: String) { ui.dubSrc = src; Prefs.dubSrc = src }
    override fun downloadPack(src: String) { dlJob?.cancel(); dlJob = lifecycleScope.launch { packs.download(src, "hi") } }
    override fun cancelDownload() { dlJob?.cancel() }
    override fun isModelInstalled(lang: String) = packs.isInstalled(lang)
    override fun openUrl(url: String) { runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } }
    override fun openTtsSettings() {
        runCatching { startActivity(Intent("com.android.settings.TTS_SETTINGS")) }
            .onFailure { runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) } }
    }
    override fun clearDubCache() {
        File(cacheDir, "dub").deleteRecursively(); toast("Dub cache cleared")
    }
    override fun isFavorite() = idOf(ui.uri).let { it >= 0 && it in Prefs.favorites }
    override fun toggleFavorite() {
        val id = idOf(ui.uri)
        if (id < 0) toast("Only videos from your library can be favorited")
        else toast(if (Prefs.toggleFavorite(id)) "Added to favorites" else "Removed from favorites")
    }

    // ---------------------------------------------------------------- lifecycle
    private fun hideSystemBars() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus) hideSystemBars() }
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (Prefs.popupPlay && player?.isPlaying == true) enterPip()
    }
    override fun onPictureInPictureModeChanged(isInPictureInPictureMode: Boolean, newConfig: Configuration) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        ui.inPip = isInPictureInPictureMode
    }
    override fun onStop() {
        super.onStop()
        saveProgress()
        if (!ui.inPip) player?.pause()
    }
    override fun onDestroy() {
        tickJob?.cancel(); dub.disable(); player?.release(); player = null; super.onDestroy()
    }
    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}

// =====================================================================================
// Compose UI — MX-style layout
// =====================================================================================
private fun speedLabel(s: Float) = (if (s % 1f == 0f) s.toInt().toString() else s.toString()) + "X"

@OptIn(UnstableApi::class)
@Composable
fun VideoPlayerScreen(player: ExoPlayer, ui: PlayerUiState, actions: PlayerActions) {
    var pinch by remember { mutableFloatStateOf(1f) }
    var container by remember { mutableStateOf(IntSize.Zero) }
    val ctx = LocalContext.current

    LaunchedEffect(ui.controlsVisible, ui.isPlaying, ui.interaction) {
        if (ui.controlsVisible && ui.isPlaying) { delay(4000); ui.controlsVisible = false }
    }
    LaunchedEffect(ui.unlockVisible, ui.interaction) {
        if (ui.unlockVisible) { delay(3000); ui.unlockVisible = false }
    }

    val nativeScale = remember(ui.videoSize, container) {
        val v = ui.videoSize
        if (v.width == 0 || container.width == 0) 1f
        else 1f / min(container.width.toFloat() / v.width, container.height.toFloat() / v.height)
    }
    val baseScale = if (ui.scale == VideoScale.ORIGINAL) nativeScale else 1f
    val animatedPinch by animateFloatAsState(pinch, label = "pinch")
    val liveScale = baseScale * animatedPinch.coerceIn(0.5f, 4f)

    Box(Modifier.fillMaxSize().background(Color.Black).onSizeChanged { container = it }) {
        if (ui.stereoFormat != Stereo.OFF) {
            StereoVideo(player, ui)
        } else AndroidView(
            modifier = Modifier.fillMaxSize().graphicsLayer { scaleX = liveScale; scaleY = liveScale },
            factory = { c ->
                PlayerView(c).apply {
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

        if (!ui.inPip) MxPlayerGestureOverlay(
            locked = ui.locked,
            videoScale = ui.scale,
            positionMs = { player.currentPosition },
            durationMs = { player.duration.coerceAtLeast(0) },
            onSeekTo = { actions.seekTo(it); ui.touch() },
            onTap = {
                if (ui.locked) ui.unlockVisible = !ui.unlockVisible else ui.controlsVisible = !ui.controlsVisible
                ui.touch()
            },
            onDoubleTapSeek = { fwd -> actions.seekBy(if (fwd) 10_000 else -10_000) },
            onPinchProgress = { pinch = it },
            onScaleChange = { ui.scale = it },
        )

        if (ui.audioOnly) Icon(Icons.Default.Headphones, null, Modifier.align(Alignment.Center).size(96.dp), tint = Color.White.copy(alpha = 0.3f))

        AnimatedVisibility(
            ui.controlsVisible && !ui.locked && !ui.inPip, Modifier.fillMaxSize(), enter = fadeIn(), exit = fadeOut(),
        ) { ControlsLayer(player, ui, actions) }

        if (ui.buffering && !ui.inPip) CircularProgressIndicator(Modifier.align(Alignment.Center), color = Pj.blue)

        AnimatedVisibility(ui.locked && ui.unlockVisible, Modifier.align(Alignment.BottomStart).padding(24.dp)) {
            Box(
                Modifier.size(52.dp).clip(CircleShape).background(Pj.circle)
                    .clickable { ui.locked = false; ui.unlockVisible = false; ui.controlsVisible = true; ui.touch() },
                Alignment.Center,
            ) { Icon(Icons.Default.LockOpen, "Unlock", tint = Color.White) }
        }

        if (ui.dubPreparing) {
            Column(
                Modifier.align(Alignment.Center).clip(RoundedCornerShape(22.dp)).background(Color(0xEE101419)).padding(24.dp).widthIn(max = 360.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Text("Preparing Hindi dub", fontSize = 18.sp, fontWeight = FontWeight.Bold)
                Text(ui.dubStatus.message.ifEmpty { "Starting…" }, fontSize = 13.sp, color = Pj.dim, modifier = Modifier.padding(top = 4.dp, bottom = 12.dp))
                LinearProgressIndicator(progress = { ui.dubStatus.prepProgress }, modifier = Modifier.fillMaxWidth(), color = Pj.blue)
                Row(Modifier.padding(top = 8.dp)) {
                    TextButton({ actions.dubSkipWait() }) { Text("Play without waiting") }
                    TextButton({ actions.toggleDub() }) { Text("Cancel") }
                }
            }
        }

        if (ui.showDubDialog) DubDialog(ui, actions)
        if (ui.showStereo) StereoDialog(ui)
        if (ui.showTracks != 0) TrackDialog(player, if (ui.showTracks == 1) C.TRACK_TYPE_AUDIO else C.TRACK_TYPE_TEXT) { ui.showTracks = 0 }
        if (ui.showInfo) AlertDialog(
            onDismissRequest = { ui.showInfo = false },
            title = { Text(ui.title, maxLines = 2, overflow = TextOverflow.Ellipsis) },
            text = {
                Text(
                    "Resolution: ${ui.videoSize.width}×${ui.videoSize.height}\nDuration: ${fmtDur(ui.durationMs)}\n" +
                        "Decoder: ${if (ui.softwareDecoder) "Software" else "Hardware"}\nSpeed: ${speedLabel(ui.speed)}"
                )
            },
            confirmButton = { TextButton({ ui.showInfo = false }) { Text("Close") } },
        )
    }
}

@Composable
private fun RoundBtn(icon: ImageVector, desc: String, active: Boolean = false, size: Dp = 52.dp, onClick: () -> Unit) {
    Box(
        Modifier.size(size).clip(CircleShape).background(if (active) Pj.blue else Pj.circle).clickable(onClick = onClick),
        Alignment.Center,
    ) { Icon(icon, desc, tint = Color.White, modifier = Modifier.size(size * 0.48f)) }
}

@Composable
private fun ControlsLayer(player: ExoPlayer, ui: PlayerUiState, actions: PlayerActions) {
    val ctx = LocalContext.current
    var menu by remember { mutableStateOf(false) }
    var scrub by remember { mutableStateOf<Float?>(null) }
    val dur = ui.durationMs
    val frac = if (dur > 0) (ui.positionMs.toFloat() / dur).coerceIn(0f, 1f) else 0f
    val scrubMs = scrub?.let { (it * dur).toLong() }
    val thumb = rememberThumbnail(ui.uri, scrubMs)

    Box(
        Modifier.fillMaxSize().background(
            Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.55f), Color.Transparent, Color.Transparent, Color.Black.copy(alpha = 0.65f)))
        )
    ) {
        // ---- top ----
        Column(Modifier.align(Alignment.TopStart).fillMaxWidth().statusBarsPadding().padding(horizontal = 16.dp, vertical = 6.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton({ actions.back() }) { Icon(Icons.AutoMirrored.Filled.ArrowBack, "Back", tint = Color.White) }
                Text(
                    ui.title.uppercase(), fontSize = 20.sp, fontWeight = FontWeight.Bold, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(start = 8.dp),
                )
                IconButton({ ui.showTracks = 1; ui.touch() }) { Icon(Icons.Default.MusicNote, "Audio track", tint = Color.White) }
                IconButton({ ui.showTracks = 2; ui.touch() }) { Icon(Icons.Default.Subtitles, "Subtitles", tint = Color.White) }
                Text(
                    if (ui.softwareDecoder) "SW" else "HW", fontSize = 16.sp, fontWeight = FontWeight.Bold,
                    modifier = Modifier.clip(RoundedCornerShape(8.dp)).clickable { actions.toggleDecoder(); ui.touch() }.padding(horizontal = 12.dp, vertical = 8.dp),
                )
                Box {
                    IconButton({ menu = true }) { Icon(Icons.Default.MoreVert, "More", tint = Color.White) }
                    DropdownMenu(menu, { menu = false }) {
                        DropdownMenuItem(text = { Text("Auto Dub settings") }, onClick = { menu = false; ui.showDubDialog = true })
                        DropdownMenuItem(text = { Text("3D View") }, onClick = { menu = false; ui.showStereo = true })
                        DropdownMenuItem(
                            text = { Text(if (actions.isFavorite()) "Remove from favorites" else "Add to favorites") },
                            onClick = { menu = false; actions.toggleFavorite() },
                        )
                        DropdownMenuItem(text = { Text("Video info") }, onClick = { menu = false; ui.showInfo = true })
                    }
                }
            }
            Spacer(Modifier.height(10.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(14.dp), modifier = Modifier.padding(start = 8.dp)) {
                RoundBtn(Icons.Default.Translate, "Auto Dub", active = ui.dubOn) {
                    if (ui.dubOn) actions.toggleDub() else ui.showDubDialog = true; ui.touch()
                }
                Box(
                    Modifier.size(52.dp).clip(CircleShape).background(Pj.circle).clickable { actions.cycleSpeed(); ui.touch() },
                    Alignment.Center,
                ) { Text(speedLabel(ui.speed), fontSize = 17.sp, fontWeight = FontWeight.Bold) }
                RoundBtn(Icons.Default.CameraAlt, "Screenshot") { actions.screenshot() }
                RoundBtn(Icons.Default.Headphones, "Audio only", active = ui.audioOnly) { actions.toggleAudioOnly(); ui.touch() }
                RoundBtn(Icons.Default.ScreenRotation, "Rotate") { actions.rotate() }
                RoundBtn(if (ui.expanded) Icons.Default.ChevronLeft else Icons.Default.ChevronRight, "More", size = 40.dp) {
                    ui.expanded = !ui.expanded; ui.touch()
                }
                if (ui.expanded) {
                    RoundBtn(
                        if (ui.repeat == Player.REPEAT_MODE_ONE) Icons.Default.RepeatOne else Icons.Default.Repeat, "Repeat",
                        active = ui.repeat != Player.REPEAT_MODE_OFF,
                    ) { actions.cycleRepeat(); ui.touch() }
                    RoundBtn(if (ui.muted) Icons.Default.VolumeOff else Icons.Default.VolumeUp, "Mute", active = ui.muted) { actions.toggleMute(); ui.touch() }
                    RoundBtn(Icons.Default.Tune, "Auto Dub settings") { ui.showDubDialog = true }
                    Box(
                        Modifier.size(52.dp).clip(CircleShape)
                            .background(if (ui.stereoFormat != Stereo.OFF) Pj.blue else Pj.circle)
                            .clickable { ui.showStereo = true },
                        Alignment.Center,
                    ) { Text("3D", fontSize = 17.sp, fontWeight = FontWeight.Bold) }
                }
                if (ui.dubOn && !ui.dubPreparing) {
                    Text(
                        if (ui.dubStatus.phase == DubPhase.COMPLETE) "Dub 100%" else "Dub ${ui.dubStatus.percent}%",
                        fontSize = 13.sp, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.clip(RoundedCornerShape(14.dp)).background(Pj.circle).padding(horizontal = 12.dp, vertical = 8.dp),
                    )
                }
            }
        }

        // ---- bottom ----
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().navigationBarsPadding().padding(horizontal = 24.dp, vertical = 8.dp)) {
            BoxWithConstraints(Modifier.fillMaxWidth().height(if (scrub != null) 104.dp else 0.dp)) {
                if (scrub != null) {
                    val bw = 132.dp
                    Column(Modifier.offset(x = (maxWidth - bw) * scrub!!.coerceIn(0f, 1f)).width(bw), horizontalAlignment = Alignment.CenterHorizontally) {
                        thumb?.let { Image(it.asImageBitmap(), null, Modifier.width(bw).height(74.dp).clip(RoundedCornerShape(10.dp))) }
                        Text(formatTime(scrubMs ?: 0), fontSize = 13.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(formatTime(scrubMs ?: ui.positionMs).removePrefix("00:"), fontSize = 16.sp)
                Slider(
                    value = scrub ?: frac,
                    onValueChange = { scrub = it; ui.touch() },
                    onValueChangeFinished = { scrub?.let { actions.seekTo((it * dur).toLong()) }; scrub = null },
                    colors = SliderDefaults.colors(thumbColor = Pj.blue, activeTrackColor = Pj.blue, inactiveTrackColor = Color.White.copy(alpha = 0.3f)),
                    modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                )
                Text(formatTime(dur).removePrefix("00:"), fontSize = 16.sp)
            }
            Box(Modifier.fillMaxWidth()) {
                IconButton(
                    { ui.locked = true; ui.unlockVisible = true; ui.controlsVisible = false; ui.touch() },
                    Modifier.align(Alignment.CenterStart),
                ) { Icon(Icons.Default.Lock, "Lock", tint = Color.White, modifier = Modifier.size(30.dp)) }
                Row(Modifier.align(Alignment.Center), horizontalArrangement = Arrangement.spacedBy(40.dp), verticalAlignment = Alignment.CenterVertically) {
                    IconButton({ player.seekToPrevious(); ui.touch() }, Modifier.size(52.dp)) { Icon(Icons.Default.SkipPrevious, "Previous", tint = Color.White, modifier = Modifier.size(38.dp)) }
                    IconButton({ if (player.isPlaying) player.pause() else player.play(); ui.touch() }, Modifier.size(64.dp)) {
                        Icon(if (ui.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, "Play/Pause", tint = Color.White, modifier = Modifier.size(56.dp))
                    }
                    IconButton({ player.seekToNext(); ui.touch() }, Modifier.size(52.dp)) { Icon(Icons.Default.SkipNext, "Next", tint = Color.White, modifier = Modifier.size(38.dp)) }
                }
                Row(Modifier.align(Alignment.CenterEnd), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    IconButton({
                        val all = VideoScale.entries
                        ui.scale = all[(all.indexOf(ui.scale) + 1) % all.size]; ui.touch()
                        Toast.makeText(ctx, ui.scale.label, Toast.LENGTH_SHORT).show()
                    }) { Icon(Icons.Default.AspectRatio, "Aspect", tint = Color.White, modifier = Modifier.size(30.dp)) }
                    IconButton({ actions.enterPip() }) { Icon(Icons.Default.PictureInPictureAlt, "Pop-up play", tint = Color.White, modifier = Modifier.size(30.dp)) }
                }
            }
        }
    }
}

@Composable
private fun DubDialog(ui: PlayerUiState, actions: PlayerActions) {
    var src by remember { mutableStateOf(ui.dubSrc) }
    val pack = ui.packState
    val installed = remember(src, pack) { actions.isModelInstalled(src) }
    AlertDialog(
        onDismissRequest = { ui.showDubDialog = false },
        title = { Text("Auto Dub → Hindi") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Text(
                    "Fully offline. Dubs Chinese, Japanese or Korean speech into Hindi with separate male and female voices. " +
                        "The first ~2½ minutes are dubbed first; the rest keeps dubbing in the background and stays in sync with the video.",
                    fontSize = 13.sp, color = Pj.dim,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf("zh" to "中文", "ja" to "日本語", "ko" to "한국어").forEach { (c, l) ->
                        FilterChip(src == c, { src = c; actions.saveDubSrc(c) }, { Text(l) })
                    }
                }
                Text(
                    if (installed) "✓ Offline pack installed" else "Offline pack not installed (speech model ~50 MB + translation models)",
                    color = if (installed) Color(0xFF66BB6A) else MaterialTheme.colorScheme.error, fontSize = 14.sp,
                )
                if (pack.running) {
                    LinearProgressIndicator(progress = { pack.progress }, modifier = Modifier.fillMaxWidth())
                    Text(pack.label, fontSize = 12.sp)
                    TextButton({ actions.cancelDownload() }) { Text("Cancel download") }
                } else {
                    Button({ actions.downloadPack(src) }, Modifier.fillMaxWidth()) {
                        Icon(Icons.Default.Download, null); Spacer(Modifier.width(8.dp))
                        Text(if (installed) "Update translation models" else "Download offline pack")
                    }
                    pack.error?.let { Text(it, color = MaterialTheme.colorScheme.error, fontSize = 12.sp) }
                    if (pack.label.isNotEmpty() && pack.error == null) Text(pack.label, fontSize = 12.sp)
                }
                Row {
                    TextButton({ actions.openUrl(voskModelUrl(src)) }) { Text("Direct link (.zip)") }
                    TextButton({ actions.openUrl(VOSK_MODELS_PAGE) }) { Text("All models") }
                }
                TextButton({ actions.openTtsSettings() }) { Text("Hindi voice settings") }
                TextButton({ actions.clearDubCache() }) { Text("Clear dub cache") }
            }
        },
        confirmButton = {
            Button({ ui.showDubDialog = false; actions.toggleDub() }) { Text(if (ui.dubOn) "Turn off" else "Turn on") }
        },
        dismissButton = { TextButton({ ui.showDubDialog = false }) { Text("Close") } },
    )
}

@Composable
private fun TrackDialog(player: ExoPlayer, type: Int, onDismiss: () -> Unit) {
    val groups = player.currentTracks.groups.filter { it.type == type }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (type == C.TRACK_TYPE_AUDIO) "Audio track" else "Subtitles") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                if (type == C.TRACK_TYPE_TEXT) {
                    Row(
                        Modifier.fillMaxWidth().clickable {
                            player.trackSelectionParameters = player.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true).build(); onDismiss()
                        }.padding(vertical = 10.dp),
                    ) { Text("Off") }
                }
                if (groups.isEmpty()) Text("No tracks available", color = Pj.dim)
                groups.forEach { g ->
                    for (ti in 0 until g.length) {
                        val f = g.getTrackFormat(ti)
                        val lang = f.language?.let { Locale(it).displayLanguage } ?: "Track ${ti + 1}"
                        val label = listOfNotNull(
                            f.label ?: lang,
                            f.channelCount.takeIf { it > 0 }?.let { "${it}ch" },
                            f.sampleMimeType?.substringAfter('/')?.uppercase(),
                        ).joinToString("  •  ")
                        Row(
                            Modifier.fillMaxWidth().clickable {
                                player.trackSelectionParameters = player.trackSelectionParameters.buildUpon()
                                    .setTrackTypeDisabled(type, false)
                                    .setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, ti)).build()
                                onDismiss()
                            }.padding(vertical = 6.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            RadioButton(g.isTrackSelected(ti), null)
                            Text(label, modifier = Modifier.padding(start = 10.dp))
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onDismiss) { Text("Close") } },
    )
}

/** Debounced frame grab for the scrub preview (local files / http). */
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
                if (uri.scheme == "http" || uri.scheme == "https") r.setDataSource(uri.toString(), emptyMap()) else r.setDataSource(ctx, uri)
                r.getFrameAtTime(posMs * 1000, MediaMetadataRetriever.OPTION_CLOSEST_SYNC)
                    ?.let { Bitmap.createScaledBitmap(it, 256, (256f * it.height / it.width).toInt().coerceAtLeast(1), true) }
            } catch (_: Throwable) { null } finally { runCatching { r.release() } }
        } ?: bmp
    }
    return bmp
}

/** 3D playback: the video is drawn by our own GL surface so the two eye images can be split / merged. */
@Composable
private fun StereoVideo(player: ExoPlayer, ui: PlayerUiState) {
    val holder = remember { arrayOfNulls<android.view.Surface>(1) }
    var view by remember { mutableStateOf<StereoGlView?>(null) }
    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { c ->
            StereoGlView(c).apply {
                onSurface = { sf -> holder[0] = sf; player.setVideoSurface(sf) }
                view = this
            }
        },
        update = {
            it.configure(ui.stereoFormat, ui.stereoOutput, ui.stereoSwap, ui.videoSize.width, ui.videoSize.height)
        },
    )
    DisposableEffect(Unit) {
        onDispose {
            holder[0]?.let { player.clearVideoSurface(it) }
            view?.release()
        }
    }
}

@Composable
private fun StereoDialog(ui: PlayerUiState) {
    AlertDialog(
        onDismissRequest = { ui.showStereo = false },
        title = { Text("3D View") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("Source format", fontSize = 12.sp, color = Pj.dim)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(ui.stereoFormat == Stereo.OFF, { ui.stereoFormat = Stereo.OFF }, { Text("Off (2D)") })
                    FilterChip(ui.stereoFormat == Stereo.SBS, { ui.stereoFormat = Stereo.SBS }, { Text("Side by Side") })
                    FilterChip(ui.stereoFormat == Stereo.TB, { ui.stereoFormat = Stereo.TB }, { Text("Top & Bottom") })
                }
                Text("View as", fontSize = 12.sp, color = Pj.dim, modifier = Modifier.padding(top = 6.dp))
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(ui.stereoOutput == Stereo.VR, { ui.stereoOutput = Stereo.VR }, { Text("VR split") })
                    FilterChip(ui.stereoOutput == Stereo.ANAGLYPH, { ui.stereoOutput = Stereo.ANAGLYPH }, { Text("Anaglyph red/cyan") })
                }
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(ui.stereoOutput == Stereo.LEFT, { ui.stereoOutput = Stereo.LEFT }, { Text("Left eye only") })
                    FilterChip(ui.stereoOutput == Stereo.RIGHT, { ui.stereoOutput = Stereo.RIGHT }, { Text("Right eye only") })
                }
                Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 6.dp)) {
                    Text("Swap eyes", Modifier.weight(1f))
                    Switch(ui.stereoSwap, { ui.stereoSwap = it })
                }
                Text(
                    "VR split: one eye per half of the screen, for a Cardboard-style viewer. Anaglyph: red/cyan glasses. " +
                        "Half- and full-width/height 3D files are detected automatically. Subtitles and zoom are off in 3D mode.",
                    fontSize = 12.sp, color = Pj.dim,
                )
            }
        },
        confirmButton = { TextButton({ ui.showStereo = false }) { Text("Done") } },
    )
}
