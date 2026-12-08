package com.pj.player

import android.content.Context
import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Android TTS with a backlog-aware speech rate (speeds up when >2 sentences are queued). */
class TtsQueue(private val context: Context) {
    private var tts: TextToSpeech? = null
    private val pending = AtomicInteger(0)
    private var seq = 0

    suspend fun init(lang: String) {
        tts = withContext(Dispatchers.Main) {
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
                        cont.resumeWithException(IllegalStateException("No TTS voice installed for '$lang' (install it in system TTS settings)")); return@TextToSpeech
                    }
                    e.setAudioAttributes(
                        AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
                    )
                    e.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(id: String?) {}
                        override fun onDone(id: String?) { pending.updateAndGet { (it - 1).coerceAtLeast(0) } }
                        @Deprecated("Deprecated in Java")
                        override fun onError(id: String?) { pending.updateAndGet { (it - 1).coerceAtLeast(0) } }
                    })
                    cont.resume(e)
                }
                cont.invokeOnCancellation { engine?.shutdown() }
            }
        }
    }

    fun speak(text: String) {
        val e = tts ?: return
        var backlog = pending.incrementAndGet()
        if (backlog > 8) { e.stop(); pending.set(1); backlog = 1 }
        e.setSpeechRate(if (backlog > 2) (1f + 0.15f * (backlog - 2)).coerceAtMost(1.8f) else 1f)
        e.speak(text, TextToSpeech.QUEUE_ADD, null, "dub-${seq++}")
    }

    fun silence() { tts?.stop(); pending.set(0) }
    fun release() { tts?.stop(); tts?.shutdown(); tts = null; pending.set(0) }
}

/** mono/stereo-agnostic helper: 16-bit LE mono bytes at any rate -> 16 kHz ShortArray. */
internal fun toMono16k(bytes: ByteArray, sampleRate: Int): ShortArray {
    val n = bytes.size / 2
    val s = ShortArray(n)
    ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(s)
    if (sampleRate == 16000) return s
    val ratio = sampleRate.toDouble() / 16000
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
