package com.pj.player

import android.content.Context
import android.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import kotlin.math.sqrt

/**
 * ONLINE mode. Every ~5 s of speech is sent to the Gemini API (generateContent, audio input) which
 * transcribes + translates in ONE request; the returned text is spoken with Android TTS.
 * Get a key at https://aistudio.google.com/apikey . Model id is user-editable (default gemini-2.5-flash).
 */
class OnlineApiDubbingEngine(
    private val context: Context,
    private val scope: CoroutineScope,
    private val apiKey: String,
    private val model: String,
    private val onReady: () -> Unit,
    private val onError: (String) -> Unit,
) : LiveDubbingEngine {

    private companion object {
        const val RATE = 16000
        const val CHUNK_SAMPLES = RATE * 5
        const val SILENCE_RMS = 250.0
    }

    private val chunks = Channel<ShortArray>(3, BufferOverflow.DROP_OLDEST)
    private val lock = Any()
    private val acc = ShortArray(CHUNK_SAMPLES)
    private var accLen = 0
    @Volatile private var paused = false
    private val tts = TtsQueue(context)
    private var job: Job? = null
    private var src = "en"
    private var tgt = "hi"

    override fun start(sourceLang: String, targetLang: String) {
        job?.cancel()
        src = sourceLang; tgt = targetLang
        paused = false
        clearBuffers()
        job = scope.launch(Dispatchers.IO) {
            try {
                require(apiKey.isNotBlank()) { "API key is empty" }
                tts.init(targetLang)
                onReady()
                for (c in chunks) {
                    if (paused || rms(c) < SILENCE_RMS) continue
                    val text = translateAudio(c)
                    if (!paused && text.isNotBlank() && !text.startsWith("[") && !text.startsWith("(")) tts.speak(text)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                onError(t.message ?: "Online dubbing failed")
            } finally {
                tts.release()
            }
        }
    }

    override fun feedPcmAudio(bytes: ByteArray, sampleRate: Int) {
        if (paused) return
        val s = toMono16k(bytes, sampleRate)
        synchronized(lock) {
            var i = 0
            while (i < s.size) {
                val n = minOf(s.size - i, acc.size - accLen)
                System.arraycopy(s, i, acc, accLen, n)
                accLen += n; i += n
                if (accLen == acc.size) { chunks.trySend(acc.copyOf()); accLen = 0 }
            }
        }
    }

    override fun pause() { paused = true; tts.silence(); clearBuffers() }
    override fun resume() { clearBuffers(); paused = false }
    override fun flush() { tts.silence(); clearBuffers() }
    override fun stop() { job?.cancel(); job = null; tts.silence(); clearBuffers() }

    private fun clearBuffers() {
        synchronized(lock) { accLen = 0 }
        while (chunks.tryReceive().isSuccess) { /* discard */ }
    }

    private fun rms(a: ShortArray): Double {
        var sum = 0.0
        for (v in a) sum += v.toDouble() * v
        return sqrt(sum / a.size)
    }

    private fun langName(code: String) = Locale.forLanguageTag(code).getDisplayLanguage(Locale.ENGLISH)

    private fun translateAudio(pcm: ShortArray): String {
        val prompt = "The audio is from a video and contains speech in ${langName(src)}. " +
            "Transcribe the speech and translate it into ${langName(tgt)}. " +
            "Output ONLY the translated spoken text — no quotes, labels, or notes. If nobody is speaking, output nothing."
        val parts = JSONArray()
            .put(JSONObject().put("text", prompt))
            .put(JSONObject().put("inline_data", JSONObject()
                .put("mime_type", "audio/wav")
                .put("data", Base64.encodeToString(wav16k(pcm), Base64.NO_WRAP))))
        val body = JSONObject().put("contents", JSONArray().put(JSONObject().put("parts", parts)))

        val url = "https://generativelanguage.googleapis.com/v1beta/models/${model.trim()}:generateContent"
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"; connectTimeout = 15_000; readTimeout = 30_000; doOutput = true
            setRequestProperty("Content-Type", "application/json")
            setRequestProperty("x-goog-api-key", apiKey)
        }
        try {
            conn.outputStream.use { it.write(body.toString().toByteArray()) }
            val code = conn.responseCode
            if (code !in 200..299) {
                if (code == 400 || code == 401 || code == 403 || code == 404)
                    error("API error $code — check API key / model name")
                return "" // 429 / 5xx: skip this chunk
            }
            val resp = conn.inputStream.bufferedReader().readText()
            return runCatching {
                JSONObject(resp).getJSONArray("candidates").getJSONObject(0)
                    .getJSONObject("content").getJSONArray("parts").getJSONObject(0)
                    .optString("text").trim()
            }.getOrDefault("")
        } finally {
            conn.disconnect()
        }
    }

    private fun wav16k(pcm: ShortArray): ByteArray {
        val dataLen = pcm.size * 2
        val b = ByteBuffer.allocate(44 + dataLen).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + dataLen).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(RATE).putInt(RATE * 2).putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(dataLen)
        for (s in pcm) b.putShort(s)
        return b.array()
    }
}
