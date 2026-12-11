package com.pj.player

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.util.Base64
import kotlinx.coroutines.CoroutineScope
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

private const val DUB_INSTRUCTION =
    "You are a real-time dubbing interpreter. The audio you receive is the soundtrack of a video. " +
        "Whenever someone speaks in English, Japanese, Chinese or Korean, immediately say the Hindi translation of what they said, " +
        "in a natural, clear voice that matches their tone. Say nothing else: no greetings, no commentary, never repeat the original. " +
        "If there is only music or noise, stay silent."

val DEFAULT_GEMINI_MODEL = "gemini-2.0-flash-live-001"
val DEFAULT_OPENAI_MODEL = "gpt-4o-realtime-preview"

/** Plays the 24 kHz PCM the STS service sends back, with a tiny jitter queue and "speaking" notifications for ducking. */
class PcmOut(
    private val rate: Int,
    private val volume: () -> Float,
    private val onSpeaking: (Boolean) -> Unit,
) {
    private val queue = LinkedBlockingQueue<ByteArray>()
    private var track: AudioTrack? = null
    private var thread: Thread? = null
    @Volatile private var running = false
    @Volatile private var speaking = false
    @Volatile private var lastWrite = 0L

    fun start() {
        val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setBufferSizeInBytes(maxOf(min, rate)) // ≈ 0.5 s
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        t.play()
        track = t
        running = true
        thread = Thread {
            while (running) {
                val b = queue.poll(200, TimeUnit.MILLISECONDS)
                if (b == null) {
                    if (speaking && System.currentTimeMillis() - lastWrite > 700) { speaking = false; onSpeaking(false) }
                    continue
                }
                if (!speaking) { speaking = true; onSpeaking(true) }
                runCatching { t.setVolume(volume()); t.write(b, 0, b.size) }
                lastWrite = System.currentTimeMillis()
            }
        }.also { it.isDaemon = true; it.start() }
    }

    fun write(pcm16le: ByteArray) { if (running) queue.offer(pcm16le) }

    fun clear() {
        queue.clear()
        runCatching { track?.pause(); track?.flush(); track?.play() }
        if (speaking) { speaking = false; onSpeaking(false) }
    }

    fun release() {
        running = false
        queue.clear()
        runCatching { track?.stop() }
        runCatching { track?.release() }
        track = null
        if (speaking) { speaking = false; onSpeaking(false) }
    }
}

/**
 * ONLINE speech-to-speech: streams the video's audio over a WebSocket to Gemini Live or OpenAI Realtime and plays the Hindi
 * voice that comes back. Needs the user's own API key. NOTE: both APIs change (model names, event names) — if a connection
 * is rejected, check the model id in the dub dialog against the provider's current docs.
 */
class StreamingStsEngine(
    @Suppress("unused") private val scope: CoroutineScope,
    private val host: StsHost,
) : StsEngine {
    private val client = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).pingInterval(20, TimeUnit.SECONDS).build()
    private var ws: WebSocket? = null
    private var out: PcmOut? = null
    private lateinit var cfg: DubConfig
    @Volatile private var ready = false
    @Volatile private var turnInProgress = false
    @Volatile private var dropping = false
    private val sendBuf = ShortArray(1600) // 100 ms @ 16 kHz
    private var sendLen = 0

    private val gemini get() = cfg.provider == OnlineProvider.GEMINI

    override suspend fun start(cfg: DubConfig): Boolean {
        this.cfg = cfg
        if (cfg.apiKey.isBlank()) { host.status(DubStatus.ERROR, "Enter your API key in the dub settings"); return false }
        host.status(DubStatus.CONNECTING, "Connecting…")
        out = PcmOut(24000, { host.dubVolume() }) { on ->
            host.speaking(on)
            host.status(if (on) DubStatus.DUBBING else DubStatus.LISTENING, "")
        }.also { it.start() }

        val model = cfg.model.ifBlank { if (gemini) DEFAULT_GEMINI_MODEL else DEFAULT_OPENAI_MODEL }.trim()
        val req = if (gemini) {
            Request.Builder().url(
                "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=${cfg.apiKey}"
            ).build()
        } else {
            Request.Builder().url("wss://api.openai.com/v1/realtime?model=$model")
                .header("Authorization", "Bearer ${cfg.apiKey}").header("OpenAI-Beta", "realtime=v1").build()
        }
        ws = client.newWebSocket(req, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (gemini) webSocket.send(geminiSetup(model).toString())
                // OpenAI: wait for session.created, then send session.update
            }
            override fun onMessage(webSocket: WebSocket, text: String) = handle(webSocket, text)
            override fun onMessage(webSocket: WebSocket, bytes: ByteString) = handle(webSocket, bytes.utf8())
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                ready = false
                val code = response?.code
                host.status(DubStatus.ERROR, if (code != null) "Server refused the connection ($code) — check the API key and model" else "Connection failed: ${t.message}")
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                if (ready) { ready = false; host.status(DubStatus.ERROR, "Disconnected${if (reason.isNotBlank()) ": $reason" else ""}") }
            }
        })
        return true
    }

    private fun geminiSetup(model: String) = JSONObject().put(
        "setup", JSONObject()
            .put("model", if (model.startsWith("models/")) model else "models/$model")
            .put("generationConfig", JSONObject().put("responseModalities", JSONArray().put("AUDIO")))
            .put("systemInstruction", JSONObject().put("parts", JSONArray().put(JSONObject().put("text", DUB_INSTRUCTION))))
    )

    private fun openAiSession() = JSONObject().put("type", "session.update").put(
        "session", JSONObject()
            .put("modalities", JSONArray().put("audio").put("text"))
            .put("instructions", DUB_INSTRUCTION)
            .put("voice", "alloy")
            .put("input_audio_format", "pcm16")
            .put("output_audio_format", "pcm16")
            .put("turn_detection", JSONObject().put("type", "server_vad"))
    )

    private fun handle(socket: WebSocket, text: String) {
        val o = runCatching { JSONObject(text) }.getOrNull() ?: return
        if (gemini) {
            if (o.has("setupComplete")) { ready = true; host.status(DubStatus.LISTENING, "Listening") }
            val sc = o.optJSONObject("serverContent") ?: return
            sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                for (i in 0 until parts.length()) {
                    val d = parts.optJSONObject(i)?.let { it.optJSONObject("inlineData") ?: it.optJSONObject("inline_data") }
                    val b64 = d?.optString("data").orEmpty()
                    if (b64.isNotEmpty()) audioIn(Base64.decode(b64, Base64.DEFAULT))
                }
            }
            if (sc.optBoolean("interrupted")) { out?.clear(); endTurn() }
            if (sc.optBoolean("turnComplete")) endTurn()
        } else {
            when (o.optString("type")) {
                "session.created" -> socket.send(openAiSession().toString())
                "session.updated" -> { ready = true; host.status(DubStatus.LISTENING, "Listening") }
                "response.audio.delta" -> audioIn(Base64.decode(o.optString("delta"), Base64.DEFAULT))
                "input_audio_buffer.speech_started" -> { out?.clear(); endTurn() }
                "response.done", "response.audio.done" -> endTurn()
                "error" -> host.status(DubStatus.ERROR, o.optJSONObject("error")?.optString("message") ?: "Server error")
            }
        }
    }

    private fun audioIn(pcm: ByteArray) {
        turnInProgress = true
        if (!dropping) out?.write(pcm)
    }

    private fun endTurn() { turnInProgress = false; dropping = false }

    override fun onAudio(pcm: ShortArray) {
        if (!ready) return
        var i = 0
        while (i < pcm.size) {
            val n = minOf(sendBuf.size - sendLen, pcm.size - i)
            System.arraycopy(pcm, i, sendBuf, sendLen, n)
            sendLen += n; i += n
            if (sendLen == sendBuf.size) { sendFrame(sendBuf.copyOf()); sendLen = 0 }
        }
    }

    private fun sendFrame(frame16k: ShortArray) {
        val s = ws ?: return
        if (gemini) {
            val msg = JSONObject().put(
                "realtimeInput", JSONObject().put(
                    "audio", JSONObject().put("data", b64(frame16k)).put("mimeType", "audio/pcm;rate=16000")
                )
            )
            s.send(msg.toString())
        } else {
            // OpenAI Realtime expects 24 kHz PCM16
            s.send(JSONObject().put("type", "input_audio_buffer.append").put("audio", b64(upTo24k(frame16k))).toString())
        }
    }

    private fun b64(s: ShortArray): String {
        val bb = ByteBuffer.allocate(s.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        bb.asShortBuffer().put(s)
        return Base64.encodeToString(bb.array(), Base64.NO_WRAP)
    }

    private fun upTo24k(s: ShortArray): ShortArray {
        val n = s.size * 3 / 2
        val o = ShortArray(n)
        for (i in 0 until n) {
            val p = i * 2f / 3f
            val i0 = p.toInt().coerceAtMost(s.size - 1)
            val i1 = (i0 + 1).coerceAtMost(s.size - 1)
            o[i] = (s[i0] + (s[i1] - s[i0]) * (p - i0)).toInt().toShort()
        }
        return o
    }

    override fun flush() {
        sendLen = 0
        dropping = turnInProgress   // ignore the rest of a turn that was generated before the seek / pause
        out?.clear()
    }

    override fun stop() {
        ready = false
        runCatching { ws?.close(1000, "bye") }
        ws = null
        out?.release(); out = null
        client.dispatcher.executorService.shutdown()
    }
}
