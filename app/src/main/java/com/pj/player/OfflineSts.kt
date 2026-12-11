package com.pj.player

import android.app.Application
import android.content.Context
import android.content.Intent
import android.media.AudioFormat
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentifier
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.tasks.await
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

// ------------------------------------------------------------------ speech recognition
/** Modular on-device STT. Input is one VAD-segmented sentence of 16 kHz / 16-bit / mono PCM. */
interface OfflineSpeechRecognizer {
    suspend fun prepare(lang: String)
    suspend fun recognize(pcm16k: ShortArray, lang: String): String
    fun release()
}

/** Vosk: raw PCM straight into Recognizer.acceptWaveForm() — works on any Android version, no microphone involved. */
class VoskSpeechRecognizer(private val models: OfflineModelManager) : OfflineSpeechRecognizer {
    private val loaded = HashMap<String, Model>()

    @Synchronized private fun model(lang: String): Model = loaded.getOrPut(lang) {
        val dir = models.voskDir(lang)
        check(models.isVoskInstalled(lang)) { "Speech model for ${langName(lang)} is not installed" }
        Model(dir.absolutePath)
    }

    override suspend fun prepare(lang: String) { withContext(Dispatchers.Default) { model(lang) } }

    override suspend fun recognize(pcm16k: ShortArray, lang: String): String = withContext(Dispatchers.Default) {
        val rec = Recognizer(model(lang), 16000f)
        try {
            var off = 0
            while (off < pcm16k.size) {
                val n = minOf(8000, pcm16k.size - off)
                rec.acceptWaveForm(pcm16k.copyOfRange(off, off + n), n)
                off += n
            }
            JSONObject(rec.finalResult).optString("text")
        } finally { rec.close() }
    }

    @Synchronized override fun release() {
        loaded.values.forEach { runCatching { it.close() } }
        loaded.clear()
    }
}

/**
 * Android's built-in on-device recognizer (API 31+). Feeding it PCM instead of the microphone needs the
 * EXTRA_AUDIO_SOURCE pipe added in Android 13 (API 33); on older versions [isSupported] is false and Vosk is used.
 * (startListening still requires the RECORD_AUDIO permission even when an audio source is supplied.)
 */
class AndroidOnDeviceRecognizer(private val ctx: Context) : OfflineSpeechRecognizer {
    companion object {
        fun isSupported(ctx: Context) =
            Build.VERSION.SDK_INT >= 33 && SpeechRecognizer.isOnDeviceRecognitionAvailable(ctx)

        private fun tag(lang: String) = when (lang) { "ja" -> "ja-JP"; "zh" -> "zh-CN"; "ko" -> "ko-KR"; else -> "en-US" }
    }

    private var rec: SpeechRecognizer? = null

    override suspend fun prepare(lang: String) {
        withContext(Dispatchers.Main) {
            if (rec == null && Build.VERSION.SDK_INT >= 31) rec = SpeechRecognizer.createOnDeviceSpeechRecognizer(ctx)
        }
    }

    override suspend fun recognize(pcm16k: ShortArray, lang: String): String {
        val r = rec ?: return ""
        if (Build.VERSION.SDK_INT < 33) return ""
        val bytes = ByteBuffer.allocate(pcm16k.size * 2).order(ByteOrder.LITTLE_ENDIAN).apply { asShortBuffer().put(pcm16k) }.array()
        val pipe = ParcelFileDescriptor.createPipe()
        val readFd = pipe[0]
        val writeFd = pipe[1]
        val done = CompletableDeferred<String>()
        withContext(Dispatchers.Main) {
            r.setRecognitionListener(object : RecognitionListener {
                override fun onReadyForSpeech(params: Bundle?) {}
                override fun onBeginningOfSpeech() {}
                override fun onRmsChanged(rmsdB: Float) {}
                override fun onBufferReceived(buffer: ByteArray?) {}
                override fun onEndOfSpeech() {}
                override fun onPartialResults(partialResults: Bundle?) {}
                override fun onEvent(eventType: Int, params: Bundle?) {}
                override fun onError(error: Int) { done.complete("") }
                override fun onResults(results: Bundle?) {
                    done.complete(results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: "")
                }
            })
            val i = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                .putExtra(RecognizerIntent.EXTRA_LANGUAGE, tag(lang))
                .putExtra(RecognizerIntent.EXTRA_PREFER_OFFLINE, true)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE, readFd)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_CHANNEL_COUNT, 1)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_ENCODING, AudioFormat.ENCODING_PCM_16BIT)
                .putExtra(RecognizerIntent.EXTRA_AUDIO_SOURCE_SAMPLING_RATE, 16000)
            r.startListening(i)
        }
        withContext(Dispatchers.IO) {
            runCatching { ParcelFileDescriptor.AutoCloseOutputStream(writeFd).use { it.write(bytes) } }
        }
        val text = withTimeoutOrNull(15_000) { done.await() }
        if (text == null) withContext(Dispatchers.Main) { runCatching { r.cancel() } }
        runCatching { readFd.close() }
        return text ?: ""
    }

    override fun release() {
        val r = rec; rec = null
        if (r != null) android.os.Handler(android.os.Looper.getMainLooper()).post { runCatching { r.destroy() } }
    }
}

// ------------------------------------------------------------------ language ID + translation
/** ML Kit Language Identification — used when the source is "Auto". */
class LanguageDetector {
    private val client: LanguageIdentifier by lazy { LanguageIdentification.getClient() }

    suspend fun confidenceFor(text: String, lang: String): Float = runCatching {
        client.identifyPossibleLanguages(text).await().firstOrNull { it.languageTag == lang }?.confidence ?: 0f
    }.getOrDefault(0f)

    fun close() { runCatching { client.close() } }
}

/** ML Kit on-device translation. Translators are cached per language pair and closed in [close] (onCleared) to avoid native leaks. */
class MlKitOfflineTranslator {
    private val cache = HashMap<String, Translator>()
    private val ready = HashSet<String>()

    @Synchronized private fun translator(src: String, tgt: String): Translator = cache.getOrPut("$src>$tgt") {
        Translation.getClient(
            TranslatorOptions.Builder()
                .setSourceLanguage(TranslateLanguage.fromLanguageTag(src) ?: error("Unsupported language $src"))
                .setTargetLanguage(TranslateLanguage.fromLanguageTag(tgt) ?: error("Unsupported language $tgt"))
                .build()
        )
    }

    suspend fun translate(text: String, src: String, tgt: String): String {
        if (src == tgt) return text
        val t = translator(src, tgt)
        val key = "$src>$tgt"
        val needs = synchronized(this) { key !in ready }
        if (needs) { t.downloadModelIfNeeded(DownloadConditions.Builder().build()).await(); synchronized(this) { ready.add(key) } }
        return t.translate(text).await()
    }

    @Synchronized fun close() {
        cache.values.forEach { runCatching { it.close() } }
        cache.clear(); ready.clear()
    }
}

// ------------------------------------------------------------------ offline STS engine (on-device cascade)
class OfflineStsEngine(
    private val app: Application,
    private val scope: CoroutineScope,
    private val models: OfflineModelManager,
    private val translator: MlKitOfflineTranslator,
    private val langId: LanguageDetector,
    private val host: StsHost,
) : StsEngine {
    private val vadLock = Any()
    private val segments = Channel<ShortArray>(4, BufferOverflow.DROP_OLDEST)
    private val vad = VadSegmenter { chunk -> segments.trySend(chunk) }

    private var recognizer: OfflineSpeechRecognizer? = null
    private var tts: TextToSpeech? = null
    private var worker: Job? = null
    private var candidates: List<String> = emptyList()
    private var locked: String? = null
    private val votes = ArrayList<String>()
    private var seq = 0
    @Volatile private var generation = 0
    private val pending = AtomicInteger(0)
    private val pendingChars = AtomicInteger(0)
    private val charsById = ConcurrentHashMap<String, Int>()

    override suspend fun start(cfg: DubConfig): Boolean {
        host.status(DubStatus.LOADING, "Loading offline models…")
        val source = cfg.source
        locked = if (source == "auto") null else source
        candidates = if (source == "auto") listOf("en", "ja", "zh", "ko").filter { models.isVoskInstalled(it) } else listOf(source)
        if (candidates.isEmpty() || candidates.any { !models.isVoskInstalled(it) }) {
            host.status(DubStatus.ERROR, "Download the offline language pack first"); return false
        }
        val useAndroid = cfg.useAndroidRecognizer && source != "auto" && AndroidOnDeviceRecognizer.isSupported(app)
        val rec: OfflineSpeechRecognizer = if (useAndroid) AndroidOnDeviceRecognizer(app) else VoskSpeechRecognizer(models)
        recognizer = rec
        candidates.forEach { rec.prepare(it) }
        if (!initTts()) return false
        worker = scope.launch(Dispatchers.Default) {
            for (chunk in segments) {
                try { process(chunk) } catch (c: CancellationException) { throw c } catch (_: Throwable) { /* skip this sentence */ }
            }
        }
        host.status(DubStatus.LISTENING, "Listening")
        return true
    }

    override fun onAudio(pcm: ShortArray) { synchronized(vadLock) { vad.push(pcm) } }

    private suspend fun process(chunk: ShortArray) {
        val gen = generation
        val (lang, text) = transcribe(chunk) ?: return
        if (gen != generation) return
        val clean = if (lang == "zh" || lang == "ja") text.replace(" ", "") else text.trim()
        if (clean.isBlank()) return
        val hindi = translator.translate(clean, lang, "hi").trim()
        if (gen != generation || hindi.isBlank()) return
        host.status(DubStatus.LISTENING, "", lang)
        speak(hindi, gen)
    }

    private suspend fun transcribe(chunk: ShortArray): Pair<String, String>? {
        val rec = recognizer ?: return null
        locked?.let { return it to rec.recognize(chunk, it) }
        var best: Pair<String, String>? = null
        var bestScore = 0f
        for (lang in candidates) {
            val t = rec.recognize(chunk, lang)
            val flat = if (lang == "zh" || lang == "ja") t.replace(" ", "") else t
            val len = flat.replace(" ", "").length
            if (len == 0) continue
            val score = langId.confidenceFor(flat, lang) * minOf(1f, len / (if (lang == "en") 12f else 4f))
            if (score > bestScore) { bestScore = score; best = lang to t }
        }
        best?.first?.let { l ->
            votes.add(l)
            if (votes.size >= 2 && votes.takeLast(2).all { it == l }) locked = l // two agreeing sentences → stop re-detecting
        }
        return best
    }

    // ---- Android TTS (offline Hindi voice) ----
    private suspend fun initTts(): Boolean {
        val e: TextToSpeech? = withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                var engine: TextToSpeech? = null
                engine = TextToSpeech(app) { status ->
                    if (status == TextToSpeech.SUCCESS) cont.resume(engine) else cont.resume(null)
                }
                cont.invokeOnCancellation { engine?.shutdown() }
            }
        }
        if (e == null) { host.status(DubStatus.ERROR, "Text-to-speech failed to start"); return false }
        val r = e.setLanguage(Locale("hi", "IN"))
        // Only voices that don't need the network (Engine.KEY_FEATURE_NETWORK_SYNTHESIS is never requested).
        val offline = e.voices.orEmpty().filter { it.locale.language == "hi" && !it.isNetworkConnectionRequired }
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED || offline.isEmpty()) {
            e.shutdown()
            host.status(DubStatus.VOICE_MISSING, "Offline Voice Missing")
            return false
        }
        e.voice = offline.firstOrNull { it.name.contains("local", true) } ?: offline.first()
        e.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) { host.speaking(true); host.status(DubStatus.DUBBING, "") }
            override fun onDone(id: String?) = finished(id)
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) = finished(id)
            override fun onError(id: String?, errorCode: Int) = finished(id)
        })
        tts = e
        return true
    }

    private fun finished(id: String?) {
        val chars = id?.let { charsById.remove(it) } ?: 0
        pendingChars.updateAndGet { (it - chars).coerceAtLeast(0) }
        val left = pending.updateAndGet { (it - 1).coerceAtLeast(0) }
        if (left == 0) { host.speaking(false); host.status(DubStatus.LISTENING, "Listening") }
    }

    private fun speak(text: String, gen: Int) {
        val e = tts ?: return
        if (gen != generation) return
        val depth = pending.incrementAndGet()
        val total = pendingChars.addAndGet(text.length)
        val id = "dub-${seq++}"
        charsById[id] = text.length
        // Pacing 1.00–1.35×: faster when sentences queue up or are long, so speech finishes before the next scene.
        val rate = (1f + minOf(0.35f, 0.10f * (depth - 1) + 0.10f * (total / 300f))).coerceIn(1f, 1.35f)
        e.setSpeechRate(rate)
        val params = Bundle().apply { putFloat(TextToSpeech.Engine.KEY_PARAM_VOLUME, host.dubVolume()) }
        e.speak(text, TextToSpeech.QUEUE_ADD, params, id)
    }

    override fun flush() {
        generation++
        tts?.stop()
        pending.set(0); pendingChars.set(0); charsById.clear()
        while (segments.tryReceive().isSuccess) { /* drop */ }
        synchronized(vadLock) { vad.reset() }
        host.speaking(false)
    }

    override fun stop() {
        generation++
        worker?.cancel(); worker = null
        runCatching { tts?.stop(); tts?.shutdown() }; tts = null
        recognizer?.release(); recognizer = null
        synchronized(vadLock) { vad.reset() }
        host.speaking(false)
    }
}
