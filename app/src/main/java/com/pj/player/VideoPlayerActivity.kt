package com.pj.player

import android.Manifest
import android.app.PictureInPictureParams
import android.content.ContentUris
import android.content.ContentValues
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Bitmap
import android.media.AudioManager
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.provider.Settings
import android.speech.tts.TextToSpeech
import android.util.Rational
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.annotation.OptIn
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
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
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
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
import java.util.Locale
import kotlin.math.min
import kotlin.math.roundToInt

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
    var isLive by mutableStateOf(false)
    var positionMs by mutableLongStateOf(0L)
    var durationMs by mutableLongStateOf(0L)
    var videoSize by mutableStateOf(IntSize.Zero)
    var audioOnly by mutableStateOf(false)
    var repeat by mutableIntStateOf(Player.REPEAT_MODE_OFF)
    var muted by mutableStateOf(false)
    var inPip by mutableStateOf(false)

    // speech-to-speech dubbing
    var dubOn by mutableStateOf(false)
    var dubState by mutableStateOf(DubUiState())
    var dubMode by mutableStateOf(DubMode.OFFLINE)
    var dubSource by mutableStateOf("auto")
    var dubEngine by mutableIntStateOf(0)
    var provider by mutableStateOf(OnlineProvider.GEMINI)
    var apiKey by mutableStateOf("")
    var apiModel by mutableStateOf("")
    var dubBalance by mutableFloatStateOf(0.85f)
    var packState by mutableStateOf(PackState())

    // 3D
    var stereoMode by mutableIntStateOf(Stereo.OFF)
    var stereoSbs by mutableStateOf(false)
    var stereoDepth by mutableFloatStateOf(0.5f)
    var stereoSwap by mutableStateOf(false)

    // record
    var recording by mutableStateOf(false)
    var recordStartMs by mutableLongStateOf(0L)
    var recordBusy by mutableStateOf(false)
    var clipUri by mutableStateOf<Uri?>(null)
    var recordLive by mutableStateOf(false)
    var recordStartWall by mutableLongStateOf(0L)
    var recordSecs by mutableLongStateOf(0L)
    var showEq by mutableStateOf(false)
    var dubHold by mutableStateOf(false)
    var dubInitial by mutableStateOf(false)
    var dubRender by mutableStateOf(DubRenderer.State())

    // dialogs
    var showDubDialog by mutableStateOf(false)
    var showSettings by mutableStateOf(false)
    var showTracks by mutableIntStateOf(0) // 1 audio, 2 subtitles
    var showInfo by mutableStateOf(false)
    var showStereo by mutableStateOf(false)

    fun touch() { interaction++ }
}

interface PlayerActions {
    fun back()
    fun toggleDecoder()
    fun seekTo(ms: Long)
    fun seekBy(ms: Long)
    fun setSpeed(s: Float)
    fun screenshot()
    fun rotate()
    fun toggleAudioOnly()
    fun enterPip()
    fun cycleRepeat()
    fun toggleMute()
    fun cast()
    fun toggleRecord()
    fun shareClip()
    fun dismissClip()
    fun volumeLevel(): Float
    fun setVolume(frac: Float)
    fun brightnessLevel(): Float
    fun setBrightness(frac: Float)
    fun isFavorite(): Boolean
    fun toggleFavorite()
    fun currentVideo(): VideoItem
    fun equalizer(): EqController
    fun autoEq(): AutoResult

    // dubbing
    fun toggleDub()
    fun setDubMode(m: DubMode)
    fun setDubSource(s: String)
    fun setDubEngine(e: Int)
    fun setProvider(p: OnlineProvider)
    fun setApiKey(k: String)
    fun setApiModel(m: String)
    fun setBalance(b: Float)
    fun downloadPack()
    fun cancelDownload()
    fun isVoskInstalled(lang: String): Boolean
    fun installVoice()
    fun openUrl(url: String)
}

@OptIn(UnstableApi::class)
class VideoPlayerActivity : ComponentActivity(), PlayerActions {

    private val ui = PlayerUiState()
    private val vm: DubbingViewModel by viewModels()
    private var player by mutableStateOf<ExoPlayer?>(null)
    private var items: List<MediaItem> = emptyList()
    private var pendingAutoDub = false
    private var manualOrientation = false
    private var tickJob: Job? = null
    private val eq = EqController()
    private var liveRec: LiveRecorder? = null
    private var dubWasPlaying = false
    private var gapResume = false
    private val audio by lazy { getSystemService(AUDIO_SERVICE) as AudioManager }

    private val picker = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) { finish(); return@registerForActivityResult }
        runCatching { contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
        open(uri)
    }

    private val micPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (!granted) { toast("Microphone permission denied — using the Vosk engine"); ui.dubEngine = 0; Prefs.dubEngine = 0 }
        startDub()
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
        lifecycle.addObserver(vm)

        ui.softwareDecoder = Prefs.softwareDecoder
        ui.dubSource = Prefs.dubSource
        ui.dubEngine = Prefs.dubEngine
        ui.dubBalance = Prefs.dubBalance
        ui.dubMode = if (Prefs.dubMode == 1) DubMode.ONLINE else DubMode.OFFLINE
        ui.provider = if (Prefs.dubProvider == 1) OnlineProvider.OPENAI else OnlineProvider.GEMINI
        ui.apiKey = Prefs.apiKey
        ui.apiModel = Prefs.apiModel
        pendingAutoDub = intent?.getBooleanExtra("autodub", false) == true

        lifecycleScope.launch { vm.models.state.collect { ui.packState = it } }
        lifecycleScope.launch {
            vm.dubbing.renderer.state.collect { st ->
                ui.dubRender = st
                val ready = st.phase == DubRenderer.Phase.READY || st.phase == DubRenderer.Phase.COMPLETE
                if (ui.dubOn && vm.dubbing.batchActive && ready && ui.dubInitial) {
                    ui.dubInitial = false; ui.dubHold = false      // first minutes are dubbed → start playing
                    if (dubWasPlaying) player?.play()
                }
            }
        }
        lifecycleScope.launch {
            vm.dubbing.state.collect { st ->
                ui.dubState = st
                if (st.status == DubStatus.ERROR) { toast(st.detail.ifEmpty { "Dubbing failed" }); stopDub() }
                else if (st.status == DubStatus.VOICE_MISSING && vm.dubbing.batchActive) {
                    toast("Offline Hindi voice is missing — install it, then try again"); stopDub(); installVoice()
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

    private fun applyOrientation(w: Int, h: Int) {
        if (manualOrientation) return
        val target = when (Prefs.orientationMode) {
            1 -> ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR
            2 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            3 -> ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
            else -> {
                if (w <= 0 || h <= 0) return          // unknown yet — wait for the real video size
                if (h > w) ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
            }
        }
        if (requestedOrientation != target) requestedOrientation = target
    }

    private fun open(uri: Uri) {
        MusicHub.pause() // never play music and video together
        val title = intent?.getStringExtra("title") ?: displayName(uri) ?: uri.lastPathSegment ?: "Video"
        val queue = PlaybackQueue.items
        var start = 0
        var w = 0; var h = 0
        items = if (queue.any { it.uri == uri }) {
            start = queue.indexOfFirst { it.uri == uri }
            w = queue[start].width; h = queue[start].height
            queue.map { mediaItem(it.uri, it.name) }
        } else listOf(mediaItem(uri, title))
        ui.uri = uri
        ui.title = title
        Prefs.lastVideoId = idOf(uri)
        applyOrientation(w, h)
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
                    ui.isLive = p.isCurrentMediaItemLive || (p.playbackState == Player.STATE_READY && p.duration == C.TIME_UNSET)
                    if (ui.recording && ui.recordLive) {
                        ui.recordSecs = (System.currentTimeMillis() - ui.recordStartWall) / 1000
                        liveRec?.error?.let { e -> toast(e); stopLive() }
                    }
                    if (ui.dubOn && vm.dubbing.batchActive) {
                        val pos = p.currentPosition
                        vm.dubbing.tickBatch(pos, p.isPlaying, p.playbackParameters.speed)
                        // if playback catches up with dubbing that isn't finished, hold again so voice and picture never drift
                        if (!ui.dubInitial && ui.dubRender.phase == DubRenderer.Phase.READY) {
                            val covered = vm.dubbing.renderer.isCovered(pos + 1500)
                            if (!ui.dubHold && !covered) { gapResume = p.playWhenReady; p.pause(); ui.dubHold = true }
                            else if (ui.dubHold && covered) { ui.dubHold = false; if (gapResume) p.play() }
                        }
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
        val factory = DubbingRenderersFactory(this, vm.processor).apply {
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
                p.volume = desiredVolume()
                p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
                    .setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, ui.audioOnly).build()
                vm.dubbing.attach(p)
                if (p.audioSessionId != C.AUDIO_SESSION_ID_UNSET) { eq.attach(p.audioSessionId); eq.refresh(autoEq().preset) }
                p.addListener(object : Player.Listener {
                    override fun onAudioSessionIdChanged(audioSessionId: Int) {
                        eq.attach(audioSessionId); eq.refresh(autoEq().preset)
                    }
                    override fun onIsPlayingChanged(isPlaying: Boolean) {
                        ui.isPlaying = isPlaying
                        if (!isPlaying && ui.dubOn) vm.dubbing.flush()      // pause → stop speaking, clear buffers
                    }
                    override fun onPlaybackStateChanged(state: Int) {
                        ui.buffering = state == Player.STATE_BUFFERING
                        if (state == Player.STATE_READY && pendingAutoDub) { pendingAutoDub = false; toggleDub() }
                    }
                    override fun onPositionDiscontinuity(old: Player.PositionInfo, new: Player.PositionInfo, reason: Int) {
                        if (ui.dubOn && (reason == Player.DISCONTINUITY_REASON_SEEK || reason == Player.DISCONTINUITY_REASON_SEEK_ADJUSTMENT)) {
                            if (vm.dubbing.batchActive) vm.dubbing.flushBatch() else vm.dubbing.flush()
                        }
                    }
                    override fun onMediaItemTransition(item: MediaItem?, reason: Int) {
                        saveProgress()
                        item?.mediaMetadata?.title?.toString()?.let { ui.title = it }
                        item?.localConfiguration?.uri?.let { ui.uri = it; Prefs.lastVideoId = idOf(it) }
                        if (ui.recording) { if (ui.recordLive) stopLive() else ui.recording = false }
                        if (ui.dubOn) {
                            if (vm.dubbing.batchActive) { stopDub(); toast("Dubbing turned off for the next video") } else vm.dubbing.flush()
                        }
                        eq.refresh(autoEq().preset)
                    }
                    override fun onVideoSizeChanged(v: VideoSize) {
                        val turned = v.unappliedRotationDegrees % 180 != 0
                        val w = if (turned) v.height else v.width
                        val h = if (turned) v.width else v.height
                        ui.videoSize = IntSize(w, h)
                        applyOrientation(w, h)
                    }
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
        if (p.isCurrentMediaItemLive || p.duration <= 0) return
        Prefs.setPosition(u.toString(), if (p.currentPosition > p.duration - 5_000) 0L else p.currentPosition)
    }

    // ---------------------------------------------------------------- PlayerActions: playback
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
    override fun setSpeed(s: Float) { ui.speed = s; player?.setPlaybackSpeed(s) }

    override fun screenshot() {
        val u = ui.uri ?: return
        val pos = ui.positionMs
        if (Build.VERSION.SDK_INT < 29) { toast("Screenshot needs Android 10+"); return }
        if (ui.isLive) { toast("Screenshots work for local videos"); return }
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
        manualOrientation = true
        requestedOrientation = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    override fun toggleAudioOnly() {
        val p = player ?: return
        ui.audioOnly = !ui.audioOnly
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon().setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, ui.audioOnly).build()
    }

    override fun enterPip() {
        if (Build.VERSION.SDK_INT < 26 || !packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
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

    override fun toggleMute() {
        ui.muted = !ui.muted
        vm.dubbing.baseVolume = if (ui.muted) 0f else 1f
        applyVolume()
    }

    override fun cast() {
        runCatching { startActivity(Intent(Settings.ACTION_CAST_SETTINGS)) }
            .onFailure { toast("Open your phone's Cast / Smart View quick setting") }
    }

    override fun volumeLevel(): Float =
        audio.getStreamVolume(AudioManager.STREAM_MUSIC).toFloat() / audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC).coerceAtLeast(1)

    override fun setVolume(frac: Float) {
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, (frac * audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)).roundToInt(), 0)
    }

    override fun brightnessLevel(): Float {
        val b = window.attributes.screenBrightness
        if (b >= 0f) return b
        return runCatching { Settings.System.getInt(contentResolver, Settings.System.SCREEN_BRIGHTNESS) / 255f }.getOrDefault(0.5f)
    }

    override fun setBrightness(frac: Float) {
        window.attributes = window.attributes.apply { screenBrightness = frac.coerceIn(0.02f, 1f) }
    }

    override fun isFavorite() = idOf(ui.uri).let { it >= 0 && it in Prefs.favorites }
    override fun toggleFavorite() {
        val id = idOf(ui.uri)
        if (id < 0) toast("Only videos from your library can be favorited")
        else toast(if (Prefs.toggleFavorite(id)) "Added to favorites" else "Removed from favorites")
    }

    override fun currentVideo(): VideoItem {
        val u = ui.uri ?: Uri.EMPTY
        return PlaybackQueue.items.firstOrNull { it.uri == u } ?: VideoItem(-1, u, ui.title, ui.durationMs, 0, 0)
    }

    override fun equalizer() = eq
    override fun autoEq(): AutoResult = AutoEq.forVideo(ui.title, ui.dubOn)

    // ---------------------------------------------------------------- Record (local clip or live stream)
    override fun toggleRecord() {
        val u = ui.uri ?: return
        val p = player ?: return
        if (ui.recordBusy) return
        if (ui.recording && ui.recordLive) { stopLive(); return }
        val http = u.scheme == "http" || u.scheme == "https"
        if (!ui.recording && (ui.isLive || (http && p.duration <= 0))) {
            if (!http) { toast("Recording live streams needs an http(s) address"); return }
            val r = LiveRecorder(applicationContext, u.toString())
            liveRec = r
            ui.recording = true; ui.recordLive = true; ui.recordStartWall = System.currentTimeMillis(); ui.recordSecs = 0
            r.start(lifecycleScope)
            toast("Recording live… tap again to stop")
            return
        }
        if (!(u.scheme == "content" || u.scheme == "file")) { toast("Record works for local videos and live streams"); return }
        if (!ui.recording) { ui.recording = true; ui.recordLive = false; ui.recordStartMs = p.currentPosition; toast("Recording… tap again to stop"); return }
        ui.recording = false
        val start = ui.recordStartMs
        val end = p.currentPosition
        if (end - start < 1000) { toast("Clip too short"); return }
        ui.recordBusy = true
        lifecycleScope.launch {
            val clip = ClipRecorder.cut(applicationContext, u, start, end, ui.title)
            ui.recordBusy = false
            if (clip != null) ui.clipUri = clip else toast("Couldn't clip this video's format")
        }
    }

    private fun stopLive() {
        val r = liveRec ?: return
        liveRec = null
        ui.recording = false; ui.recordLive = false; ui.recordBusy = true
        lifecycleScope.launch {
            val saved = r.stop(ui.title)
            ui.recordBusy = false
            if (saved != null) ui.clipUri = saved else toast(r.error ?: "Nothing was recorded")
        }
    }

    override fun shareClip() {
        val c = ui.clipUri ?: return
        ui.clipUri = null
        startActivity(Intent.createChooser(
            Intent(Intent.ACTION_SEND).setType("video/mp4").putExtra(Intent.EXTRA_STREAM, c).addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION),
            "Share clip",
        ))
    }
    override fun dismissClip() { ui.clipUri = null }

    // ---------------------------------------------------------------- Dubbing (speech-to-speech)
    private fun dubConfig() = DubConfig(ui.dubMode, ui.dubSource, ui.dubEngine == 1, ui.provider, ui.apiKey, ui.apiModel)

    /** Original audio is MUTED (balance 1 = dub only) while a pre-rendered dub plays. */
    private fun desiredVolume(): Float = when {
        ui.muted -> 0f
        ui.dubOn && vm.dubbing.batchActive -> (1f - ui.dubBalance).coerceIn(0f, 0.7f)
        else -> 1f
    }

    private fun applyVolume() { player?.volume = desiredVolume() }

    /** Online (streaming) dubbing. */
    private fun startDub() {
        vm.dubbing.balance = ui.dubBalance
        vm.dubbing.baseVolume = if (ui.muted) 0f else 1f
        vm.dubbing.attach(player)
        ui.dubOn = true
        eq.refresh(autoEq().preset)
        vm.dubbing.start(dubConfig())
    }

    /** Offline dubbing: hold on a "please wait" screen while the first ~2½ minutes are dubbed, then play with the dub. */
    private fun startBatchDub() {
        val p = player ?: return
        val u = ui.uri ?: return
        val dur = p.duration
        if (dur <= 0 || dur == C.TIME_UNSET) { toast("Video isn't ready yet"); return }
        if (u.scheme == "http" || u.scheme == "https") { toast("Offline dubbing needs a local video file"); return }
        dubWasPlaying = p.playWhenReady
        p.pause()
        ui.dubOn = true; ui.dubHold = true; ui.dubInitial = true
        vm.dubbing.attach(p)
        vm.dubbing.startBatch(u, dur, p.currentPosition, ui.dubSource)
        applyVolume()
        eq.refresh(autoEq().preset)
    }

    private fun stopDub() {
        vm.dubbing.stop()
        ui.dubOn = false; ui.dubHold = false; ui.dubInitial = false
        applyVolume()
        eq.refresh(autoEq().preset)
    }

    override fun toggleDub() {
        if (ui.dubOn) { stopDub(); return }
        if (ui.dubMode == DubMode.ONLINE) {
            if (ui.apiKey.isBlank()) { toast("Enter your API key first"); ui.showDubDialog = true; return }
            startDub(); return
        }
        val need = if (ui.dubSource == "auto") listOf("en", "ja", "zh", "ko") else listOf(ui.dubSource)
        if (need.none { vm.models.isVoskInstalled(it) }) {
            toast("Download the offline language pack first"); ui.showDubDialog = true; return
        }
        startBatchDub()
    }

    override fun setDubMode(m: DubMode) { ui.dubMode = m; Prefs.dubMode = if (m == DubMode.ONLINE) 1 else 0 }
    override fun setDubSource(s: String) { ui.dubSource = s; Prefs.dubSource = s }
    override fun setDubEngine(e: Int) { ui.dubEngine = e; Prefs.dubEngine = e }
    override fun setProvider(p: OnlineProvider) { ui.provider = p; Prefs.dubProvider = if (p == OnlineProvider.OPENAI) 1 else 0 }
    override fun setApiKey(k: String) { ui.apiKey = k; Prefs.apiKey = k }
    override fun setApiModel(m: String) { ui.apiModel = m; Prefs.apiModel = m }
    override fun setBalance(b: Float) { ui.dubBalance = b; Prefs.dubBalance = b; vm.dubbing.updateBalance(b); applyVolume() }
    override fun downloadPack() {
        vm.downloadPack(if (ui.dubSource == "auto") listOf("en", "ja", "zh", "ko") else listOf(ui.dubSource))
    }
    override fun cancelDownload() { vm.cancelDownload() }
    override fun isVoskInstalled(lang: String) = vm.models.isVoskInstalled(lang)
    override fun installVoice() {
        runCatching { startActivity(Intent(TextToSpeech.Engine.ACTION_INSTALL_TTS_DATA)) }
            .onFailure { toast("Open Settings → Text-to-speech and install the Hindi voice data") }
    }
    override fun openUrl(url: String) { runCatching { startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url))) } }

    // ---------------------------------------------------------------- lifecycle
    private fun hideSystemBars() {
        WindowInsetsControllerCompat(window, window.decorView).apply {
            hide(WindowInsetsCompat.Type.systemBars())
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }
    }
    override fun onConfigurationChanged(newConfig: Configuration) { super.onConfigurationChanged(newConfig); hideSystemBars() }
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
        tickJob?.cancel()
        liveRec?.let { r -> kotlinx.coroutines.CoroutineScope(Dispatchers.IO).launch { r.stop(ui.title) } }  // keep what was recorded
        eq.release()
        if (isFinishing) vm.dubbing.stop()
        vm.dubbing.attach(null)
        player?.release(); player = null
        super.onDestroy()
    }
    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}

// =====================================================================================
// Compose UI — purple / navy "Sportem-style" layout, compact controls
// =====================================================================================
private fun speedLabel(s: Float) = (if (s % 1f == 0f) s.toInt().toString() else s.toString()) + "x"

@OptIn(UnstableApi::class)
@Composable
fun VideoPlayerScreen(player: ExoPlayer, ui: PlayerUiState, actions: PlayerActions) {
    var pinch by remember { mutableFloatStateOf(1f) }
    var container by remember { mutableStateOf(IntSize.Zero) }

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
        if (ui.stereoMode != Stereo.OFF) {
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
            durationMs = { if (ui.isLive) 0L else player.duration.coerceAtLeast(0) },
            onSeekTo = { if (!ui.isLive) actions.seekTo(it); ui.touch() },
            onTap = {
                if (ui.locked) ui.unlockVisible = !ui.unlockVisible else ui.controlsVisible = !ui.controlsVisible
                ui.touch()
            },
            onDoubleTapSeek = { fwd -> if (!ui.isLive) actions.seekBy(if (fwd) 10_000 else -10_000) },
            onPinchProgress = { pinch = it },
            onScaleChange = { ui.scale = it },
        )

        if (ui.audioOnly) Icon(Icons.Default.Headphones, null, Modifier.align(Alignment.Center).size(80.dp), tint = Color.White.copy(alpha = 0.3f))

        AnimatedVisibility(ui.controlsVisible && !ui.locked && !ui.inPip, Modifier.fillMaxSize(), enter = fadeIn(), exit = fadeOut()) {
            ControlsLayer(player, ui, actions)
        }

        if (ui.buffering && !ui.inPip) CircularProgressIndicator(Modifier.align(Alignment.Center).size(36.dp), color = Pj.blue, strokeWidth = 3.dp)

        AnimatedVisibility(ui.locked && ui.unlockVisible, Modifier.align(Alignment.BottomStart).padding(24.dp)) {
            Box(
                Modifier.size(44.dp).clip(CircleShape).background(Pj.circle)
                    .clickable { ui.locked = false; ui.unlockVisible = false; ui.controlsVisible = true; ui.touch() },
                Alignment.Center,
            ) { Icon(Icons.Default.LockOpen, "Unlock", tint = Color.White, modifier = Modifier.size(22.dp)) }
        }

        if (ui.dubOn && ui.dubHold) DubHoldOverlay(ui, actions)
        if (ui.showSettings) PlayerSettingsDialog(ui, actions)
        if (ui.showDubDialog) DubDialog(ui, actions)
        if (ui.showStereo) StereoDialog(ui)
        if (ui.showEq) EqualizerDialog(actions.equalizer(), actions.autoEq()) { ui.showEq = false }
        if (ui.showTracks != 0) TrackDialog(player, if (ui.showTracks == 1) C.TRACK_TYPE_AUDIO else C.TRACK_TYPE_TEXT) { ui.showTracks = 0 }
        if (ui.showInfo) VideoDetailsDialog(actions.currentVideo()) { ui.showInfo = false }
        if (ui.clipUri != null) AlertDialog(
            onDismissRequest = { actions.dismissClip() },
            title = { Text("Clip saved") },
            text = { Text("Saved to Movies/PJ Records.") },
            confirmButton = { TextButton({ actions.shareClip() }) { Text("Share") } },
            dismissButton = { TextButton({ actions.dismissClip() }) { Text("Close") } },
        )
    }
}

@Composable
private fun TopIcon(icon: ImageVector, desc: String, tint: Color = Color.White, onClick: () -> Unit) {
    IconButton(onClick, Modifier.size(40.dp)) { Icon(icon, desc, tint = tint, modifier = Modifier.size(22.dp)) }
}

@Composable
private fun LiveBadge() {
    Text(
        "LIVE", fontSize = 10.sp, fontWeight = FontWeight.Bold, color = Color.White,
        modifier = Modifier.padding(end = 8.dp).clip(RoundedCornerShape(4.dp)).background(Pj.red).padding(horizontal = 6.dp, vertical = 2.dp),
    )
}

/** Thin purple seek bar with a small round thumb (replaces the Material slider). */
@Composable
internal fun PjSeekBar(progress: Float, onChange: (Float) -> Unit, onFinish: () -> Unit, modifier: Modifier) {
    val change by rememberUpdatedState(onChange)
    val finish by rememberUpdatedState(onFinish)
    Canvas(
        modifier.height(28.dp)
            .pointerInput(Unit) { detectTapGestures { change((it.x / size.width).coerceIn(0f, 1f)); finish() } }
            .pointerInput(Unit) {
                detectHorizontalDragGestures(
                    onDragStart = { change((it.x / size.width).coerceIn(0f, 1f)) },
                    onDragEnd = { finish() },
                    onDragCancel = { finish() },
                    onHorizontalDrag = { c, _ -> change((c.position.x / size.width).coerceIn(0f, 1f)) },
                )
            },
    ) {
        val h = 3.dp.toPx()
        val y = size.height / 2
        val r = CornerRadius(h / 2)
        drawRoundRect(Color.White.copy(alpha = 0.3f), Offset(0f, y - h / 2), Size(size.width, h), r)
        drawRoundRect(Pj.blue, Offset(0f, y - h / 2), Size(size.width * progress, h), r)
        drawCircle(Pj.blue, 7.dp.toPx(), Offset(size.width * progress, y))
    }
}

/** Vertical volume / brightness bar (as in the Sportem mock-ups). */
@Composable
private fun LevelBar(initial: Float, icon: ImageVector, onChange: (Float) -> Unit, modifier: Modifier) {
    var level by remember { mutableFloatStateOf(initial.coerceIn(0f, 1f)) }
    val change by rememberUpdatedState(onChange)
    Column(modifier, horizontalAlignment = Alignment.CenterHorizontally) {
        Box(
            Modifier.width(28.dp).height(110.dp)
                .pointerInput(Unit) { detectTapGestures { level = (1f - it.y / size.height).coerceIn(0f, 1f); change(level) } }
                .pointerInput(Unit) {
                    detectVerticalDragGestures { c, _ -> level = (1f - c.position.y / size.height).coerceIn(0f, 1f); change(level) }
                },
            Alignment.Center,
        ) {
            Canvas(Modifier.width(4.dp).fillMaxHeight()) {
                val r = CornerRadius(2.dp.toPx())
                drawRoundRect(Color.White.copy(alpha = 0.3f), Offset.Zero, size, r)
                drawRoundRect(Pj.blue, Offset(0f, size.height * (1f - level)), Size(size.width, size.height * level), r)
            }
        }
        Icon(icon, null, tint = Color.White, modifier = Modifier.padding(top = 4.dp).size(16.dp))
    }
}

@Composable
private fun RecordPill(ui: PlayerUiState, actions: PlayerActions) {
    val rec = ui.recording
    val secs = when { !rec -> 0L; ui.recordLive -> ui.recordSecs; else -> ((ui.positionMs - ui.recordStartMs) / 1000).coerceAtLeast(0) }
    Row(
        Modifier.clip(RoundedCornerShape(50)).background(if (rec) Pj.red else Color.White.copy(alpha = 0.16f))
            .clickable { actions.toggleRecord(); ui.touch() }.padding(horizontal = 8.dp, vertical = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(if (rec) Color.White else Pj.red))
        Spacer(Modifier.width(5.dp))
        Text(
            when { ui.recordBusy -> "Saving…"; rec -> "%d:%02d".format(secs / 60, secs % 60); else -> "Record" },
            fontSize = 11.sp, fontWeight = FontWeight.Medium, maxLines = 1,
        )
    }
}

@Composable
private fun DubChip(ui: PlayerUiState, actions: PlayerActions) {
    val st = ui.dubState
    val text = when {
        ui.packState.running -> "Downloading model…"
        !ui.dubOn -> return
        st.status == DubStatus.VOICE_MISSING -> "Offline Voice Missing"
        st.status == DubStatus.LOADING -> "Loading…"
        st.status == DubStatus.CONNECTING -> "Connecting…"
        st.status == DubStatus.LISTENING -> "Listening"
        st.status == DubStatus.DUBBING -> "Dubbing: " + (st.detected?.let { langName(it) + " → " } ?: "") + "Hindi"
        st.status == DubStatus.ERROR -> st.detail
        else -> "Dubbing…"
    }
    val missing = st.status == DubStatus.VOICE_MISSING
    Text(
        text, fontSize = 11.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(start = 48.dp, top = 2.dp).clip(RoundedCornerShape(50))
            .background(if (missing) Pj.red else Pj.blue.copy(alpha = 0.85f))
            .clickable(enabled = missing) { actions.installVoice() }.padding(horizontal = 10.dp, vertical = 3.dp),
    )
}

@Composable
private fun ControlsLayer(player: ExoPlayer, ui: PlayerUiState, actions: PlayerActions) {
    val ctx = LocalContext.current
    var speedMenu by remember { mutableStateOf(false) }
    var scrub by remember { mutableStateOf<Float?>(null) }
    val dur = ui.durationMs
    val frac = if (dur > 0) (ui.positionMs.toFloat() / dur).coerceIn(0f, 1f) else 0f
    val scrubMs = scrub?.let { (it * dur).toLong() }
    val thumb = rememberThumbnail(ui.uri, scrubMs)

    Box(
        Modifier.fillMaxSize().background(
            Brush.verticalGradient(listOf(Color.Black.copy(alpha = 0.6f), Color.Transparent, Color.Transparent, Color.Black.copy(alpha = 0.7f)))
        )
    ) {
        // ---- top bar: back · title · 1x · cast · lock · settings ----
        Column(Modifier.align(Alignment.TopStart).fillMaxWidth().statusBarsPadding().padding(horizontal = 8.dp, vertical = 2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                TopIcon(Icons.AutoMirrored.Filled.ArrowBack, "Back") { actions.back() }
                Text(
                    ui.title, fontSize = 15.sp, fontWeight = FontWeight.Medium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
                )
                if (ui.isLive) LiveBadge()
                Box {
                    Box(
                        Modifier.size(32.dp).clip(RoundedCornerShape(8.dp))
                            .clickable { speedMenu = true; ui.touch() },
                        Alignment.Center,
                    ) { Text(speedLabel(ui.speed), fontSize = 11.sp, fontWeight = FontWeight.Bold) }
                    DropdownMenu(speedMenu, { speedMenu = false }) {
                        listOf(0.5f, 0.75f, 1f, 1.25f, 1.5f, 2f).forEach { sp ->
                            DropdownMenuItem(text = { Text(speedLabel(sp)) }, onClick = { actions.setSpeed(sp); speedMenu = false })
                        }
                    }
                }
                TopIcon(Icons.Default.Cast, "Cast") { actions.cast() }
                TopIcon(Icons.Default.Lock, "Lock") { ui.locked = true; ui.unlockVisible = true; ui.controlsVisible = false; ui.touch() }
                TopIcon(Icons.Default.Settings, "Player settings") { ui.showSettings = true; ui.touch() }
            }
            DubChip(ui, actions)
        }

        // ---- centre: previous · play/pause · next (one tap to pause; volume/brightness bars appear only while swiping) ----
        if (!ui.buffering) Row(
            Modifier.align(Alignment.Center), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(28.dp),
        ) {
            Box(Modifier.size(44.dp).clip(CircleShape).background(Pj.circle).clickable { player.seekToPrevious(); ui.touch() }, Alignment.Center) {
                Icon(Icons.Default.SkipPrevious, "Previous", Modifier.size(24.dp))
            }
            Box(
                Modifier.size(64.dp).clip(CircleShape).background(Pj.circle)
                    .clickable { if (player.isPlaying) player.pause() else player.play(); ui.touch() },
                Alignment.Center,
            ) { Icon(if (ui.isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow, "Play/Pause", Modifier.size(40.dp)) }
            Box(Modifier.size(44.dp).clip(CircleShape).background(Pj.circle).clickable { player.seekToNext(); ui.touch() }, Alignment.Center) {
                Icon(Icons.Default.SkipNext, "Next", Modifier.size(24.dp))
            }
        }

        // ---- bottom: seek bar, then transport ----
        Column(Modifier.align(Alignment.BottomCenter).fillMaxWidth().navigationBarsPadding().padding(horizontal = 16.dp, vertical = 4.dp)) {
            BoxWithConstraints(Modifier.fillMaxWidth().height(if (scrub != null) 100.dp else 0.dp)) {
                if (scrub != null) {
                    val bw = 120.dp
                    Column(Modifier.offset(x = (maxWidth - bw) * scrub!!.coerceIn(0f, 1f)).width(bw), horizontalAlignment = Alignment.CenterHorizontally) {
                        thumb?.let { Image(it.asImageBitmap(), null, Modifier.width(bw).height(68.dp).clip(RoundedCornerShape(8.dp))) }
                        Text(formatTime(scrubMs ?: 0), fontSize = 12.sp, fontWeight = FontWeight.Medium)
                    }
                }
            }
            if (!ui.isLive) Row(verticalAlignment = Alignment.CenterVertically) {
                Text(formatTime(scrubMs ?: ui.positionMs).removePrefix("00:"), fontSize = 12.sp)
                PjSeekBar(
                    scrub ?: frac,
                    onChange = { scrub = it; ui.touch() },
                    onFinish = { scrub?.let { actions.seekTo((it * dur).toLong()) }; scrub = null },
                    modifier = Modifier.weight(1f).padding(horizontal = 10.dp),
                )
                Text(formatTime(dur).removePrefix("00:"), fontSize = 12.sp)
            }
            Box(Modifier.fillMaxWidth()) {
                Row(Modifier.align(Alignment.CenterStart), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TopIcon(if (ui.muted) Icons.Default.VolumeOff else Icons.Default.VolumeUp, "Mute") { actions.toggleMute(); ui.touch() }
                    RecordPill(ui, actions)
                }
                Row(Modifier.align(Alignment.CenterEnd), verticalAlignment = Alignment.CenterVertically) {
                    TopIcon(Icons.Default.AspectRatio, "Aspect") {
                        val all = VideoScale.entries
                        ui.scale = all[(all.indexOf(ui.scale) + 1) % all.size]; ui.touch()
                        Toast.makeText(ctx, ui.scale.label, Toast.LENGTH_SHORT).show()
                    }
                    TopIcon(Icons.Default.PictureInPictureAlt, "Pop-up play") { actions.enterPip() }
                    TopIcon(Icons.Default.Fullscreen, "Rotate") { actions.rotate() }
                }
            }
        }
    }
}

// ------------------------------------------------------------------ dialogs
@Composable
private fun SettingRow(icon: ImageVector, label: String, value: String = "", onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable(onClick = onClick).padding(horizontal = 6.dp, vertical = 11.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(icon, null, tint = Pj.blue, modifier = Modifier.size(22.dp))
        Text(label, Modifier.weight(1f).padding(start = 14.dp), fontSize = 15.sp)
        if (value.isNotEmpty()) Text(value, fontSize = 13.sp, color = Pj.dim)
    }
}

@Composable
private fun PlayerSettingsDialog(ui: PlayerUiState, actions: PlayerActions) {
    fun close() { ui.showSettings = false }
    AlertDialog(
        onDismissRequest = ::close,
        title = { Text("Player settings") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                SettingRow(Icons.Default.MusicNote, "Audio track") { close(); ui.showTracks = 1 }
                SettingRow(Icons.Default.Subtitles, "Subtitles") { close(); ui.showTracks = 2 }
                SettingRow(Icons.Default.Translate, "Speech-to-Speech dub → Hindi", if (ui.dubOn) "On" else "Off") { close(); ui.showDubDialog = true }
                SettingRow(Icons.Default.Visibility, "3D View", when (ui.stereoMode) { Stereo.TWO_SIDE -> "2 Side"; Stereo.ANAGLYPH -> "Red/Blue"; else -> "Off" }) { close(); ui.showStereo = true }
                SettingRow(Icons.Default.GraphicEq, "Equalizer", if (Prefs.eqAuto) "Smart Auto" else "Manual") { close(); ui.showEq = true }
                SettingRow(Icons.Default.Settings, "Decoder", if (ui.softwareDecoder) "Software" else "Hardware") { actions.toggleDecoder() }
                SettingRow(Icons.Default.Headphones, "Audio only", if (ui.audioOnly) "On" else "Off") { actions.toggleAudioOnly() }
                SettingRow(Icons.Default.CameraAlt, "Screenshot") { close(); actions.screenshot() }
                SettingRow(
                    if (ui.repeat == Player.REPEAT_MODE_ONE) Icons.Default.RepeatOne else Icons.Default.Repeat, "Repeat",
                    when (ui.repeat) { Player.REPEAT_MODE_ONE -> "One"; Player.REPEAT_MODE_ALL -> "All"; else -> "Off" },
                ) { actions.cycleRepeat() }
                SettingRow(Icons.Default.Favorite, if (actions.isFavorite()) "Remove from favorites" else "Add to favorites") { close(); actions.toggleFavorite() }
                SettingRow(Icons.Default.Info, "Video details") { close(); ui.showInfo = true }
            }
        },
        confirmButton = { TextButton(::close) { Text("Close") } },
    )
}

@Composable
private fun DubDialog(ui: PlayerUiState, actions: PlayerActions) {
    val pack = ui.packState
    val langs = if (ui.dubSource == "auto") listOf("en", "ja", "zh", "ko") else listOf(ui.dubSource)
    val installed = remember(ui.dubSource, pack) { langs.associateWith { actions.isVoskInstalled(it) } }
    var key by remember { mutableStateOf(ui.apiKey) }
    var model by remember { mutableStateOf(ui.apiModel) }
    AlertDialog(
        onDismissRequest = { ui.showDubDialog = false },
        title = { Text("Speech-to-Speech dub → हिन्दी") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Dub this video", Modifier.weight(1f), fontSize = 15.sp)
                    Switch(ui.dubOn, { actions.toggleDub() })
                }
                Text("Mode", fontSize = 12.sp, color = Pj.dim)
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(ui.dubMode == DubMode.OFFLINE, { actions.setDubMode(DubMode.OFFLINE) }, { Text("Offline (on-device)") })
                    FilterChip(ui.dubMode == DubMode.ONLINE, { actions.setDubMode(DubMode.ONLINE) }, { Text("Online (streaming)") })
                }
                if (ui.dubMode == DubMode.OFFLINE) {
                    Text("Source language", fontSize = 12.sp, color = Pj.dim)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        DUB_SOURCES.forEach { (c, l) -> FilterChip(ui.dubSource == c, { actions.setDubSource(c) }, { Text(l) }) }
                    }
                    Text("Target language: हिन्दी (Hindi)", fontSize = 13.sp)
                    Text(
                        "Offline dubbing is prepared before playback (about 2–3 minutes), then the video plays with the Hindi voice and the original audio muted. " +
                            "It uses Vosk speech recognition, so it works on any Android version.",
                        fontSize = 11.sp, color = Pj.dim,
                    )
                    installed.forEach { (l, ok) ->
                        Text(
                            (if (ok) "✓ " else "✗ ") + langName(l) + " speech model" + if (ok) " installed" else " not installed",
                            fontSize = 13.sp, color = if (ok) Color(0xFF66BB6A) else Pj.red,
                        )
                    }
                    if (pack.running) {
                        LinearProgressIndicator(progress = { pack.progress }, modifier = Modifier.fillMaxWidth(), color = Pj.blue)
                        Text(pack.label, fontSize = 12.sp)
                        TextButton({ actions.cancelDownload() }) { Text("Cancel download") }
                    } else {
                        Button({ actions.downloadPack() }, Modifier.fillMaxWidth()) {
                            Icon(Icons.Default.Download, null); Spacer(Modifier.width(8.dp)); Text("Download offline pack")
                        }
                        pack.error?.let { Text(it, color = Pj.red, fontSize = 12.sp) }
                        if (pack.label.isNotEmpty() && pack.error == null) Text(pack.label, fontSize = 12.sp)
                    }
                    Row(Modifier.horizontalScroll(rememberScrollState())) {
                        langs.firstOrNull { it in VOSK_MODELS }?.let { l -> TextButton({ actions.openUrl(voskModelUrl(l)) }) { Text("Direct link (.zip)") } }
                        TextButton({ actions.openUrl(VOSK_MODELS_PAGE) }) { Text("All models") }
                        TextButton({ actions.installVoice() }) { Text("Install Hindi voice") }
                    }
                } else {
                    Text("Provider", fontSize = 12.sp, color = Pj.dim)
                    Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        FilterChip(ui.provider == OnlineProvider.GEMINI, { actions.setProvider(OnlineProvider.GEMINI) }, { Text("Gemini Live") })
                        FilterChip(ui.provider == OnlineProvider.OPENAI, { actions.setProvider(OnlineProvider.OPENAI) }, { Text("OpenAI Realtime") })
                    }
                    OutlinedTextField(
                        key, { key = it; actions.setApiKey(it.trim()) }, singleLine = true, label = { Text("API key") },
                        visualTransformation = PasswordVisualTransformation(), modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        model, { model = it; actions.setApiModel(it.trim()) }, singleLine = true,
                        label = { Text("Model (blank = ${if (ui.provider == OnlineProvider.GEMINI) DEFAULT_GEMINI_MODEL else DEFAULT_OPENAI_MODEL})") },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    TextButton({ actions.openUrl(if (ui.provider == OnlineProvider.GEMINI) "https://aistudio.google.com/apikey" else "https://platform.openai.com/api-keys") }) { Text("Get an API key") }
                    Text(
                        "Streams the video's audio to the provider and plays the Hindi voice it returns. Uses your key and data; " +
                            "model names change, so update the Model field if the connection is refused.",
                        fontSize = 11.sp, color = Pj.dim,
                    )
                }
                Text("Original ↔ Dubbed volume", fontSize = 12.sp, color = Pj.dim)
                Slider(ui.dubBalance, { actions.setBalance(it) }, valueRange = 0.3f..1f)
            }
        },
        confirmButton = { TextButton({ ui.showDubDialog = false }) { Text("Done") } },
    )
}

/** 3D playback: the video is drawn by our own GL surface (see StereoView.kt). */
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
        update = { it.configure(ui.stereoMode, ui.stereoSbs, ui.stereoDepth, ui.stereoSwap, ui.videoSize.width, ui.videoSize.height) },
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
                Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilterChip(ui.stereoMode == Stereo.OFF, { ui.stereoMode = Stereo.OFF }, { Text("Off") })
                    FilterChip(ui.stereoMode == Stereo.TWO_SIDE, { ui.stereoMode = Stereo.TWO_SIDE }, { Text("2 Side (side by side)") })
                    FilterChip(ui.stereoMode == Stereo.ANAGLYPH, { ui.stereoMode = Stereo.ANAGLYPH }, { Text("Red / Blue overlay") })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("Video is already 3D (Side-by-Side)", fontSize = 14.sp)
                        Text("Off = normal 2D video: both eyes get the picture", fontSize = 11.sp, color = Pj.dim)
                    }
                    Switch(ui.stereoSbs, { ui.stereoSbs = it })
                }
                if (!ui.stereoSbs) {
                    Text("Depth (2D videos)", fontSize = 12.sp, color = Pj.dim)
                    Slider(ui.stereoDepth, { ui.stereoDepth = it })
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("Swap eyes", Modifier.weight(1f), fontSize = 14.sp)
                    Switch(ui.stereoSwap, { ui.stereoSwap = it })
                }
                Text(
                    "2 Side: left and right picture next to each other for a VR / Cardboard viewer. Red / Blue: overlay for red-blue (red-cyan) glasses. " +
                        "Zoom and subtitles are off in 3D mode.",
                    fontSize = 11.sp, color = Pj.dim,
                )
            }
        },
        confirmButton = { TextButton({ ui.showStereo = false }) { Text("Done") } },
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


/** Full-screen hold while the dub is being prepared (and again if playback ever catches up with it). */
@Composable
private fun DubHoldOverlay(ui: PlayerUiState, actions: PlayerActions) {
    val r = ui.dubRender
    val initial = ui.dubInitial
    Box(
        Modifier.fillMaxSize().background(Color(0xF007041A)).pointerInput(Unit) { detectTapGestures { } },
        Alignment.Center,
    ) {
        Column(Modifier.padding(32.dp).widthIn(max = 380.dp), horizontalAlignment = Alignment.CenterHorizontally) {
            CircularProgressIndicator(color = Pj.blue)
            Spacer(Modifier.height(18.dp))
            Text("Please wait — Dubbing in process…", fontSize = 18.sp, fontWeight = FontWeight.Bold, textAlign = TextAlign.Center)
            Text(
                if (initial) r.message.ifEmpty { "Starting…" } else "Catching up with the picture…",
                fontSize = 13.sp, color = Pj.dim, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 6.dp, bottom = 14.dp),
            )
            LinearProgressIndicator(
                progress = { if (initial) r.progress else if (r.totalWindows > 0) r.doneWindows.toFloat() / r.totalWindows else 0f },
                modifier = Modifier.fillMaxWidth(), color = Pj.blue,
            )
            Text("Dubbed ${r.percent}%", fontSize = 12.sp, color = Pj.dim, modifier = Modifier.padding(top = 6.dp))
            Text(
                "The Hindi dub is prepared first so the voice always matches the video. This usually takes 2–3 minutes; " +
                    "the video then plays with the original audio muted.",
                fontSize = 11.sp, color = Pj.dim, textAlign = TextAlign.Center, modifier = Modifier.padding(top = 14.dp),
            )
            TextButton({ actions.toggleDub() }, Modifier.padding(top = 8.dp)) { Text("Cancel") }
        }
    }
}
