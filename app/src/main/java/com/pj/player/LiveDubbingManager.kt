package com.pj.player

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.common.model.DownloadConditions
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.tasks.await
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Pluggable dubbing backend. Input is MONO 16-bit little-endian PCM at [sampleRate]. */
interface LiveDubbingEngine {
    fun start(sourceLang: String, targetLang: String)
    fun feedPcmAudio(bytes: ByteArray, sampleRate: Int)
    fun stop()
    fun pause() {}   // video paused: silence TTS + ignore input
    fun resume() {}  // video playing again
    fun flush() {}   // seek: drop all queued audio/speech
}

/**
 * Offline default: PCM -> Vosk (streaming STT) -> ML Kit Translate -> Android TTS.
 * Vosk models: unzip to  <filesDir>/vosk/model-<lang>  (e.g. model-en, model-hi) — see alphacephei.com/vosk/models
 */
class OfflineLiveDubbingEngine(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onReady: () -> Unit,
    private val onError: (String) -> Unit,
    private val voskModelDir: (String) -> File = { File(context.filesDir, "vosk/model-$it") },
) : LiveDubbingEngine {

    private companion object {
        const val STT_RATE = 16000
        const val MAX_UTTERANCE_SAMPLES = STT_RATE * 8 // force-finalise long run-on speech
        const val SLOW_QUEUE = 2        // speed up TTS when more than this many sentences are queued
        const val DROP_QUEUE = 8        // hopeless backlog: drop it and resync
    }

    private val pcm = Channel<ShortArray>(48, BufferOverflow.DROP_OLDEST)
    private var job: Job? = null
    @Volatile private var tts: TextToSpeech? = null
    @Volatile private var paused = false
    @Volatile private var flushRequested = false
    private val pending = AtomicInteger(0)
    private var seq = 0

    override fun start(sourceLang: String, targetLang: String) {
        job?.cancel()
        paused = false
        flushRequested = true
        drain()
        job = scope.launch(Dispatchers.Default) {
            var model: Model? = null
            var rec: Recognizer? = null
            var translator: Translator? = null
            try {
                val dir = voskModelDir(sourceLang)
                check(dir.isDirectory) { "Vosk model not found: ${dir.path}" }
                model = Model(dir.absolutePath)
                rec = Recognizer(model, STT_RATE.toFloat())

                val sameLang = sourceLang == targetLang
                if (!sameLang) {
                    translator = Translation.getClient(
                        TranslatorOptions.Builder()
                            .setSourceLanguage(TranslateLanguage.fromLanguageTag(sourceLang) ?: error("Unsupported: $sourceLang"))
                            .setTargetLanguage(TranslateLanguage.fromLanguageTag(targetLang) ?: error("Unsupported: $targetLang"))
                            .build()
                    )
                    translator.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
                }
                val engine = initTts(targetLang).also { tts = it }
                onReady()

                var samples = 0
                for (chunk in pcm) {
                    if (paused) continue
                    if (flushRequested) { rec.reset(); samples = 0; flushRequested = false }
                    samples += chunk.size
                    var text: String? = null
                    if (rec.acceptWaveForm(chunk, chunk.size)) {
                        text = JSONObject(rec.result).optString("text"); samples = 0
                    } else if (samples > MAX_UTTERANCE_SAMPLES) {
                        text = JSONObject(rec.finalResult).optString("text"); samples = 0
                    }
                    if (text.isNullOrBlank()) continue
                    val out = if (translator == null) text else translator.translate(text).await()
                    if (!paused && !flushRequested) speak(engine, out)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                onError(t.message ?: "Live dubbing failed")
            } finally {
                tts?.stop(); tts?.shutdown(); tts = null
                translator?.close(); rec?.close(); model?.close()
            }
        }
    }

    override fun feedPcmAudio(bytes: ByteArray, sampleRate: Int) {
        if (paused) return
        pcm.trySend(toMono16k(bytes, sampleRate))
    }

    override fun pause() { paused = true; silence(); drain() }
    override fun resume() { flushRequested = true; paused = false }
    override fun flush() { flushRequested = true; silence(); drain() }
    override fun stop() { job?.cancel(); job = null; silence(); drain() }

    // ---- TTS with queue-aware speed ------------------------------------------------------
    private fun speak(engine: TextToSpeech, text: String) {
        var backlog = pending.incrementAndGet()
        if (backlog > DROP_QUEUE) { engine.stop(); pending.set(1); backlog = 1 }
        val rate = if (backlog > SLOW_QUEUE) (1f + 0.15f * (backlog - SLOW_QUEUE)).coerceAtMost(1.8f) else 1f
        engine.setSpeechRate(rate)
        engine.speak(text, TextToSpeech.QUEUE_ADD, null, "dub-${seq++}")
    }

    private fun silence() { tts?.stop(); pending.set(0) }

    private fun drain() { while (pcm.tryReceive().isSuccess) { /* discard */ } }

    private suspend fun initTts(lang: String): TextToSpeech = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            var engine: TextToSpeech? = null
            engine = TextToSpeech(context) { status ->
                val e = engine
                if (status != TextToSpeech.SUCCESS || e == null) {
                    cont.resumeWithException(IllegalStateException("TextToSpeech init failed")); return@TextToSpeech
                }
                val r = e.setLanguage(Locale.forLanguageTag(lang))
                if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                    e.shutdown()
                    cont.resumeWithException(IllegalStateException("No TTS voice installed for '$lang'")); return@TextToSpeech
                }
                e.setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
                )
                e.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                    override fun onStart(id: String?) {}
                    override fun onDone(id: String?) { pending.updateAndGet { (it - 1).coerceAtLeast(0) } }
                    @Deprecated("Deprecated in Java")
                    override fun onError(id: String?) { pending.updateAndGet { (it - 1).coerceAtLeast(0) } }
                    override fun onStop(id: String?, interrupted: Boolean) {}
                })
                cont.resume(e)
            }
            cont.invokeOnCancellation { engine?.shutdown() }
        }
    }

    private fun toMono16k(bytes: ByteArray, sampleRate: Int): ShortArray {
        val n = bytes.size / 2
        val s = ShortArray(n)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(s)
        if (sampleRate == STT_RATE) return s
        val ratio = sampleRate.toDouble() / STT_RATE
        val outN = (n / ratio).toInt()
        val out = ShortArray(outN)
        for (i in 0 until outN) {
            val from = (i * ratio).toInt()
            val to = maxOf(from + 1, minOf(n, ((i + 1) * ratio).toInt()))
            var sum = 0L
            for (j in from until to) sum += s[j]
            out[i] = (sum / (to - from)).toShort()
        }
        return out
    }
}

/**
 * Skeleton for ultra-low-latency voice-to-voice dubbing (e.g. Gemini Multimodal Live API).
 * Plan: open a WebSocket (OkHttp) in start(); send setup message (target language / voice);
 * stream feedPcmAudio() as base64 realtime-input chunks (16 kHz PCM); play returned 24 kHz PCM
 * with an AudioTrack; on flush()/pause() close the turn and clear the AudioTrack.
 */
class StreamingApiDubbingEngine(
    @Suppress("unused") private val apiKey: String,
    private val onError: (String) -> Unit,
) : LiveDubbingEngine {
    override fun start(sourceLang: String, targetLang: String) {
        onError("StreamingApiDubbingEngine is a stub — implement the WebSocket session here.")
    }
    override fun feedPcmAudio(bytes: ByteArray, sampleRate: Int) { /* TODO: send realtime audio frame */ }
    override fun stop() { /* TODO: close socket + AudioTrack */ }
}

enum class DubMode { OFFLINE, ONLINE }

/** Coroutine-friendly façade used by the UI. */
class LiveDubbingManager(
    private val context: Context,
    private val scope: CoroutineScope,
) {
    enum class State { OFF, STARTING, ACTIVE, ERROR }

    private val _state = MutableStateFlow(State.OFF)
    val state: StateFlow<State> = _state
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    private var engine: LiveDubbingEngine? = null

    fun enable(
        sourceLang: String, targetLang: String, mode: DubMode,
        apiKey: String = "", apiModel: String = "gemini-2.5-flash",
    ) {
        disable()
        _error.value = null
        _state.value = State.STARTING
        val ready = { _state.value = State.ACTIVE }
        val err = { m: String -> _error.value = m; _state.value = State.ERROR }
        engine = when (mode) {
            DubMode.OFFLINE -> OfflineLiveDubbingEngine(context, scope, ready, err)
            DubMode.ONLINE -> OnlineApiDubbingEngine(context, scope, apiKey, apiModel, ready, err)
        }.also { it.start(sourceLang, targetLang) }
    }

    fun disable() { engine?.stop(); engine = null; _state.value = State.OFF }

    /** Hook this to DubbingAudioProcessor.pcmListener. */
    fun onPcm(monoPcm: ByteArray, sampleRate: Int) { engine?.feedPcmAudio(monoPcm, sampleRate) }

    fun pause() { engine?.pause() }
    fun resume() { engine?.resume() }
    fun flush() { engine?.flush() }
}
