package com.pj.player

import android.app.Application
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.DefaultLifecycleObserver
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.viewModelScope
import androidx.media3.exoplayer.ExoPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch

/*
 * SPEECH-TO-SPEECH (STS) DUBBING → Hindi
 *   OFFLINE : on-device cascade   (video audio → VAD → Vosk / Android on-device STT → ML Kit translation → Android TTS)
 *   ONLINE  : streaming STS API   (video audio → WebSocket → Gemini Live / OpenAI Realtime → Hindi speech back)
 * Both read the same 16 kHz mono PCM from ExoAudioCaptureProcessor and duck the original audio while dubbed speech plays.
 */

enum class DubMode { OFFLINE, ONLINE }
enum class OnlineProvider { GEMINI, OPENAI }
enum class DubStatus { OFF, LOADING, CONNECTING, LISTENING, DUBBING, VOICE_MISSING, ERROR }

data class DubUiState(val status: DubStatus = DubStatus.OFF, val detail: String = "", val detected: String? = null)

data class DubConfig(
    val mode: DubMode,
    val source: String,                 // auto | en | ja | zh | ko  (offline only; online models detect the language themselves)
    val useAndroidRecognizer: Boolean,  // offline: Android on-device SpeechRecognizer instead of Vosk
    val provider: OnlineProvider,
    val apiKey: String,
    val model: String,
)

/** What an engine can tell the manager (callable from any thread). */
interface StsHost {
    fun status(s: DubStatus, detail: String = "", detected: String? = null)
    fun speaking(on: Boolean)
    /** 0..1 loudness of the dubbed voice (balance slider). */
    fun dubVolume(): Float
}

interface StsEngine {
    suspend fun start(cfg: DubConfig): Boolean
    /** Continuous 16 kHz mono PCM from the video (playback thread — return quickly). */
    fun onAudio(pcm: ShortArray)
    /** Seek / pause: drop everything queued or half-heard. */
    fun flush()
    fun stop()
}

fun langName(code: String) = when (code) {
    "en" -> "English"; "ja" -> "Japanese"; "zh" -> "Chinese"; "ko" -> "Korean"; "hi" -> "Hindi"; else -> code
}

val DUB_SOURCES = listOf("auto" to "Auto-detect", "en" to "English", "ja" to "日本語", "zh" to "中文", "ko" to "한국어")

class DubbingManager(
    private val app: Application,
    private val scope: CoroutineScope,
    private val models: OfflineModelManager,
    private val processor: ExoAudioCaptureProcessor,
) : StsHost {
    private val _state = MutableStateFlow(DubUiState())
    val state: StateFlow<DubUiState> = _state

    private val main = Handler(Looper.getMainLooper())
    private val translator = MlKitOfflineTranslator()
    private val langId = LanguageDetector()

    /** Pre-rendered offline dubbing (see DubRender.kt). */
    val renderer = DubRenderer(app, scope, models, translator, langId)
    private val playback = DubPlayback(scope)
    @Volatile var batchActive = false
        private set

    private var player: ExoPlayer? = null
    @Volatile private var engine: StsEngine? = null
    private var startJob: Job? = null
    private var duckJob: Job? = null
    @Volatile private var startToken = 0
    @Volatile private var speakingNow = false

    /** 0 = original only … 1 = dubbed only. */
    @Volatile var balance = 0.85f
    @Volatile var baseVolume = 1f

    init {
        scope.launch {
            renderer.state.collect { st ->
                if (!batchActive) return@collect
                when (st.phase) {
                    DubRenderer.Phase.PREPARING -> status(DubStatus.LOADING, st.message, st.lang)
                    DubRenderer.Phase.READY, DubRenderer.Phase.COMPLETE -> status(DubStatus.DUBBING, "", st.lang)
                    DubRenderer.Phase.ERROR -> status(if (st.voiceMissing) DubStatus.VOICE_MISSING else DubStatus.ERROR, st.error ?: "Dubbing failed", st.lang)
                    DubRenderer.Phase.IDLE -> {}
                }
            }
        }
    }

    fun attach(p: ExoPlayer?) { player = p }

    /** NOTE: not named setBalance — the `balance` property already generates that JVM setter. */
    fun updateBalance(b: Float) { balance = b; if (speakingNow) main.post { duck(true) } }

    // ---- StsHost ----
    override fun status(s: DubStatus, detail: String, detected: String?) {
        _state.value = DubUiState(s, detail, detected ?: _state.value.detected)
    }

    override fun speaking(on: Boolean) { speakingNow = on; main.post { duck(on) } }
    override fun dubVolume(): Float = (0.5f + 0.5f * balance).coerceIn(0.5f, 1f)

    private fun duckLevel() = baseVolume   // original voice is removed by the processor; music stays

    private fun duck(on: Boolean) {
        duckJob?.cancel()
        duckJob = scope.launch(Dispatchers.Main) {
            val p = player ?: return@launch
            val from = p.volume
            val to = if (on) duckLevel() else baseVolume
            val steps = 8
            for (i in 1..steps) { p.volume = from + (to - from) * i / steps; delay(25) }
        }
    }

    // ---- control ----
    fun start(cfg: DubConfig) {
        stop()
        processor.removeVocals = true
        status(DubStatus.LOADING, "Preparing…")
        val token = ++startToken
        startJob = scope.launch(Dispatchers.Default) {
            try {
                val e: StsEngine = when (cfg.mode) {
                    DubMode.OFFLINE -> OfflineStsEngine(app, scope, models, translator, langId, this@DubbingManager)
                    DubMode.ONLINE -> StreamingStsEngine(scope, this@DubbingManager)
                }
                val ok = e.start(cfg)
                if (!ok || token != startToken) { e.stop(); return@launch }
                engine = e
                processor.clearBuffers()
                processor.rawSink = { pcm -> engine?.onAudio(pcm) }
            } catch (c: CancellationException) {
                throw c
            } catch (t: Throwable) {
                status(DubStatus.ERROR, t.message ?: "Dubbing failed")
            }
        }
    }

    // ---- offline: pre-rendered dub ----
    fun startBatch(uri: Uri, durationMs: Long, startPosMs: Long, source: String) {
        stop()
        batchActive = true
        processor.removeVocals = true
        status(DubStatus.LOADING, "Dubbing in process…")
        renderer.start(uri, durationMs, startPosMs, source)
    }

    /** Call ~10×/second with the ExoPlayer position. */
    fun tickBatch(posMs: Long, playing: Boolean, speed: Float) {
        if (!batchActive) return
        renderer.focus(posMs)
        playback.tick(posMs, playing, speed, renderer.clips)
    }

    fun flushBatch() { playback.flush() }

    /** Call on seek, pause and track changes (live / streaming mode). */
    fun flush() {
        if (batchActive) return
        engine?.flush()
        processor.clearBuffers()
        speakingNow = false
        main.post { duck(false) }
    }

    fun stop() {
        startToken++
        batchActive = false
        processor.removeVocals = false
        renderer.stop()
        playback.release()
        processor.rawSink = null
        startJob?.cancel(); startJob = null
        engine?.stop(); engine = null
        speakingNow = false
        main.post { duckJob?.cancel(); player?.volume = baseVolume }
        _state.value = DubUiState()
    }

    fun release() {
        stop()
        translator.close()
        langId.close()
    }
}

/** Owns the dubbing stack so TextToSpeech / Translator / Recognizer / WebSocket are always released (onCleared + lifecycle). */
class DubbingViewModel(app: Application) : AndroidViewModel(app), DefaultLifecycleObserver {
    val models = OfflineModelManager(app)
    val processor = ExoAudioCaptureProcessor()
    val dubbing = DubbingManager(app, viewModelScope, models, processor)
    private var dlJob: Job? = null

    fun downloadPack(langs: Collection<String>) {
        dlJob?.cancel()
        dlJob = viewModelScope.launch { models.downloadPack(langs) }
    }
    fun cancelDownload() { dlJob?.cancel() }

    override fun onStop(owner: LifecycleOwner) { dubbing.flush() }

    override fun onCleared() {
        dlJob?.cancel()
        dubbing.release()
        super.onCleared()
    }
}
