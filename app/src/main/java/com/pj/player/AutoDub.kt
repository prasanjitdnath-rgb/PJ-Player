package com.pj.player

import android.content.Context
import android.media.*
import android.net.Uri
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.tasks.await
import org.json.JSONArray
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ConcurrentSkipListMap
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/*
 * AUTO DUB (offline): Chinese / Japanese / Korean  ->  Hindi
 *
 *  AudioDecoder (MediaExtractor+MediaCodec, faster than real time)
 *    -> Vosk STT with word timestamps -> pitch-based male/female tag per sentence
 *    -> ML Kit offline translation -> Android TTS (Hindi) rendered to WAV, time-fitted to the slot
 *    -> DubClip(startMs, ...) stored on a TIMELINE keyed by video time.
 *  DubController plays clips with AudioTrack against the ExoPlayer position, so dub and video stay in sync
 *  through pause / seek / speed changes.
 *  Order: the first ~2.5 min from the start position is dubbed first; the rest is dubbed in the background
 *  (window nearest to the playhead first). Finished windows are cached on disk.
 */

data class DubClip(val startMs: Long, val slotEndMs: Long, val path: String, val durMs: Long, val male: Boolean)

enum class DubPhase { IDLE, PREPARING, READY, COMPLETE, ERROR }

data class DubStatus(
    val phase: DubPhase = DubPhase.IDLE,
    val prepProgress: Float = 0f,
    val doneWindows: Int = 0,
    val totalWindows: Int = 0,
    val message: String = "",
    val error: String? = null,
) {
    val ready get() = phase == DubPhase.READY || phase == DubPhase.COMPLETE
    val percent get() = if (totalWindows == 0) 0 else doneWindows * 100 / totalWindows
}

private data class Seg(val startMs: Long, val endMs: Long, val text: String)

// ---------------------------------------------------------------- helpers
class Wav(val sampleRate: Int, val channels: Int, val pcm: ShortArray) {
    val durMs get() = pcm.size / channels * 1000L / sampleRate
}

fun readWav(f: File): Wav? {
    return runCatching {
        val b = f.readBytes()
        val bb = ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN)
        var p = 12; var sr = 22050; var ch = 1; var bits = 16; var off = -1; var len = 0
        while (p + 8 <= b.size) {
            val id = String(b, p, 4); val l = bb.getInt(p + 4)
            if (id == "fmt ") { ch = bb.getShort(p + 10).toInt(); sr = bb.getInt(p + 12); bits = bb.getShort(p + 22).toInt() }
            else if (id == "data") { off = p + 8; len = if (l <= 0 || off + l > b.size) b.size - off else l; break }
            p += 8 + l + (l and 1)
        }
        if (off < 0 || bits != 16) return@runCatching null
        val s = ShortArray(len / 2)
        bb.position(off); bb.asShortBuffer().get(s)
        Wav(sr, ch, s)
    }.getOrNull()
}

private class ShortBuf {
    var a = ShortArray(1 shl 16); var n = 0
    fun add(v: Short) { if (n == a.size) a = a.copyOf(n * 2); a[n++] = v }
    fun toArray() = a.copyOf(n)
}

fun resampleTo16k(s: ShortArray, sr: Int): ShortArray {
    if (sr == 16000) return s
    val ratio = sr / 16000.0
    val outN = (s.size / ratio).toInt()
    val out = ShortArray(outN)
    for (i in 0 until outN) {
        val from = (i * ratio).toInt()
        val to = maxOf(from + 1, minOf(s.size, ((i + 1) * ratio).toInt()))
        var sum = 0L
        for (j in from until to) sum += s[j]
        out[i] = (sum / (to - from)).toShort()
    }
    return out
}

object AudioDecoder {
    /** Decodes [startMs, endMs) of the video's audio to 16 kHz mono PCM. */
    fun decode(ctx: Context, uri: Uri, startMs: Long, endMs: Long): ShortArray {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            if (uri.scheme == "http" || uri.scheme == "https") ex.setDataSource(uri.toString()) else ex.setDataSource(ctx, uri, null)
            var track = -1
            for (i in 0 until ex.trackCount) {
                if (ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) { track = i; break }
            }
            require(track >= 0) { "This video has no audio track" }
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            ex.seekTo(startMs * 1000, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
            val audioMime = fmt.getString(MediaFormat.KEY_MIME)!!
            val c = try { MediaCodec.createDecoderByType(audioMime) } catch (e: Exception) {
                throw IllegalStateException("This phone can't decode the video's audio format ($audioMime) for dubbing — it plays fine only if the device supports it (DTS/AC-3 often aren't supported)")
            }
            codec = c
            c.configure(fmt, null, null, 0); c.start()
            var sr = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            val info = MediaCodec.BufferInfo()
            val out = ShortBuf()
            val startUs = startMs * 1000; val endUs = endMs * 1000
            var inDone = false; var outDone = false
            while (!outDone) {
                if (!inDone) {
                    val i = c.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val buf = c.getInputBuffer(i)!!
                        val n = ex.readSampleData(buf, 0)
                        if (n < 0 || ex.sampleTime > endUs) {
                            c.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true
                        } else { c.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val o = c.dequeueOutputBuffer(info, 10_000)
                if (o >= 0) {
                    val ob = c.getOutputBuffer(o)!!
                    ob.position(info.offset); ob.limit(info.offset + info.size)
                    val sb = ob.order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    val frames = sb.remaining() / ch
                    for (f in 0 until frames) {
                        val t = info.presentationTimeUs + f * 1_000_000L / sr
                        if (t < startUs) { sb.position(sb.position() + ch); continue }
                        if (t >= endUs) break
                        var sum = 0
                        for (k in 0 until ch) sum += sb.get().toInt()
                        out.add((sum / ch).toShort())
                    }
                    c.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                } else if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val f = c.outputFormat
                    sr = f.getInteger(MediaFormat.KEY_SAMPLE_RATE); ch = f.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                }
            }
            return resampleTo16k(out.toArray(), sr)
        } finally {
            runCatching { codec?.stop() }; runCatching { codec?.release() }; ex.release()
        }
    }
}

object PitchGender {
    /** Median F0 (Hz) of voiced frames in the segment, or null if too little voiced speech. */
    fun medianF0(pcm: ShortArray, startMs: Long, endMs: Long): Float? {
        val sr = 16000
        val from = (startMs * sr / 1000).toInt().coerceIn(0, pcm.size)
        val to = minOf((endMs * sr / 1000).toInt().coerceIn(from, pcm.size), from + 3 * sr)
        val frame = 640; val hop = 320; val minLag = sr / 400; val maxLag = sr / 70
        val f0s = ArrayList<Float>()
        var i = from
        while (i + frame + maxLag <= to) {
            var e = 0.0
            for (k in 0 until frame) { val v = pcm[i + k].toDouble(); e += v * v }
            if (e / frame > 250_000.0) {
                var best = 0.0; var bestLag = 0
                for (lag in minLag..maxLag) {
                    var s = 0.0
                    for (k in 0 until frame) s += pcm[i + k].toDouble() * pcm[i + k + lag]
                    if (s > best) { best = s; bestLag = lag }
                }
                if (bestLag > 0 && best / e > 0.35) f0s += sr.toFloat() / bestLag
            }
            i += hop
        }
        if (f0s.size < 3) return null
        f0s.sort()
        return f0s[f0s.size / 2]
    }
}

// ---------------------------------------------------------------- pipeline
class DubPipeline(
    private val ctx: Context,
    private val scope: CoroutineScope,
    private val uri: Uri,
    key: String,
    private val src: String,
    private val durationMs: Long,
    private val startPosMs: Long,
    private val onStatus: (DubStatus) -> Unit,
) {
    companion object {
        const val WIN_MS = 30_000L
        const val INITIAL_MS = 150_000L
        const val MALE_F0_MAX = 165f
    }

    val clips = ConcurrentSkipListMap<Long, DubClip>()
    private val done = ConcurrentHashMap.newKeySet<Int>()
    private val dir = File(ctx.cacheDir, "dub/$key-$src")
    private val nWin = ((durationMs + WIN_MS - 1) / WIN_MS).toInt().coerceAtLeast(1)
    @Volatile private var focusMs = startPosMs
    private var job: Job? = null
    private var model: Model? = null
    private var translator: Translator? = null
    private var tts: TextToSpeech? = null
    private var maleV: Voice? = null
    private var femaleV: Voice? = null
    private val waits = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private var seq = 0
    private var lastMale = true

    fun focus(ms: Long) { focusMs = ms }
    fun isWindowDone(posMs: Long) = done.contains((posMs / WIN_MS).toInt())
    fun stop() { job?.cancel() }

    private fun status(phase: DubPhase, prep: Float = 0f, msg: String = "", err: String? = null) =
        onStatus(DubStatus(phase, prep, done.size, nWin, msg, err))

    fun start() {
        job = scope.launch(Dispatchers.Default) {
            try {
                dir.mkdirs()
                status(DubPhase.PREPARING, 0f, "Loading offline models…")
                val mdir = File(ctx.filesDir, "vosk/model-$src")
                check(File(mdir, "am").exists()) { "Speech model for '$src' is not installed" }
                model = Model(mdir.absolutePath)
                val tr = Translation.getClient(
                    TranslatorOptions.Builder()
                        .setSourceLanguage(TranslateLanguage.fromLanguageTag(src) ?: error("Unsupported language $src"))
                        .setTargetLanguage(TranslateLanguage.HINDI).build()
                )
                translator = tr
                tr.downloadModelIfNeeded(DownloadConditions.Builder().build()).await()
                initTts()

                val first = (startPosMs / WIN_MS).toInt().coerceIn(0, nWin - 1)
                val lastInitial = ((startPosMs + INITIAL_MS - 1) / WIN_MS).toInt().coerceAtMost(nWin - 1)
                val total = lastInitial - first + 1
                for ((n, idx) in (first..lastInitial).withIndex()) {
                    status(DubPhase.PREPARING, n.toFloat() / total, "Dubbing first minutes… ${n + 1}/$total")
                    processWindow(idx)
                }
                status(DubPhase.READY, 1f, "Dubbing the rest in the background")
                while (isActive) {
                    val next = pickNext() ?: break
                    processWindow(next)
                    status(DubPhase.READY, 1f, "Dubbing the rest in the background")
                }
                status(DubPhase.COMPLETE, 1f, "Dub complete")
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                status(DubPhase.ERROR, 0f, "", t.message ?: "Auto Dub failed")
            } finally {
                tts?.shutdown(); tts = null
                translator?.close(); translator = null
                model?.close(); model = null
            }
        }
    }

    private fun pickNext(): Int? {
        val f = (focusMs / WIN_MS).toInt().coerceIn(0, nWin - 1)
        for (i in f until nWin) if (i !in done) return i
        for (i in 0 until f) if (i !in done) return i
        return null
    }

    private suspend fun processWindow(idx: Int) {
        if (idx in done) return
        val s = idx * WIN_MS
        val e = minOf(durationMs, s + WIN_MS)
        val jf = File(dir, "w$idx.json")
        if (jf.exists() && loadClips(jf)) { done += idx; return }

        val pcm = AudioDecoder.decode(ctx, uri, s, e)
        val segs = recognize(pcm)
        val list = ArrayList<DubClip>()
        for ((i, sg) in segs.withIndex()) {
            currentCoroutineContext().ensureActive()
            val f0 = PitchGender.medianF0(pcm, sg.startMs, sg.endMs)
            val male = f0?.let { it < MALE_F0_MAX } ?: lastMale
            lastMale = male
            val hindi = translator!!.translate(sg.text).await().trim()
            if (hindi.isBlank()) continue
            val slotEnd = if (i + 1 < segs.size) segs[i + 1].startMs else (e - s)
            val slot = (slotEnd - sg.startMs).coerceAtLeast(600)
            val f = File(dir, "c${idx}_$i.wav")
            if (!synth(hindi, male, 1f, f)) continue
            var dur = readWav(f)?.durMs ?: continue
            if (dur > slot) {
                val rate = (dur.toFloat() / slot).coerceIn(1.05f, 2.0f)
                if (synth(hindi, male, rate, f)) dur = readWav(f)?.durMs ?: dur
            }
            list += DubClip(s + sg.startMs, s + slotEnd, f.absolutePath, dur, male)
        }
        saveClips(jf, list)
        list.forEach { clips[it.startMs] = it }
        done += idx
    }

    private fun recognize(pcm: ShortArray): List<Seg> {
        val rec = Recognizer(model!!, 16000f)
        rec.setWords(true)
        val segs = ArrayList<Seg>()
        val joiner = if (src == "zh" || src == "ja") "" else " "
        fun take(json: String) {
            val arr = JSONObject(json).optJSONArray("result") ?: return
            if (arr.length() == 0) return
            val words = (0 until arr.length()).map { arr.getJSONObject(it) }
            val text = words.joinToString(joiner) { it.getString("word") }.trim()
            if (text.isNotEmpty()) segs += Seg(
                (words.first().getDouble("start") * 1000).toLong(),
                (words.last().getDouble("end") * 1000).toLong(), text,
            )
        }
        var off = 0
        while (off < pcm.size) {
            val n = minOf(4000, pcm.size - off)
            if (rec.acceptWaveForm(pcm.copyOfRange(off, off + n), n)) take(rec.result)
            off += n
        }
        take(rec.finalResult)
        rec.close()
        return segs
    }

    // ---- TTS (Hindi, male / female voices) ----
    private suspend fun initTts() {
        tts = withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                var engine: TextToSpeech? = null
                engine = TextToSpeech(ctx) { status ->
                    val e = engine
                    if (status != TextToSpeech.SUCCESS || e == null) {
                        cont.resumeWithException(IllegalStateException("Text-to-speech failed to start")); return@TextToSpeech
                    }
                    val r = e.setLanguage(Locale("hi", "IN"))
                    if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED) {
                        e.shutdown()
                        cont.resumeWithException(IllegalStateException("Hindi voice not installed — install it in system Text-to-speech settings")); return@TextToSpeech
                    }
                    val hi = e.voices.orEmpty().filter { it.locale.language == "hi" && !it.isNetworkConnectionRequired }.sortedBy { it.name }
                    femaleV = hi.firstOrNull()
                    maleV = hi.getOrNull(1) ?: femaleV
                    e.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
                        override fun onStart(id: String?) {}
                        override fun onDone(id: String?) { id?.let { waits.remove(it)?.complete(true) } }
                        @Deprecated("Deprecated in Java")
                        override fun onError(id: String?) { id?.let { waits.remove(it)?.complete(false) } }
                        override fun onError(id: String?, errorCode: Int) { id?.let { waits.remove(it)?.complete(false) } }
                    })
                    cont.resume(e)
                }
                cont.invokeOnCancellation { engine?.shutdown() }
            }
        }
    }

    private suspend fun synth(text: String, male: Boolean, rate: Float, out: File): Boolean {
        val e = tts ?: return false
        (if (male) maleV else femaleV)?.let { e.voice = it }
        e.setPitch(if (male) 0.82f else 1.12f)   // extra separation between the two voices
        e.setSpeechRate(rate)
        val id = "u${seq++}"
        val d = CompletableDeferred<Boolean>()
        waits[id] = d
        out.delete()
        if (e.synthesizeToFile(text, null, out, id) != TextToSpeech.SUCCESS) { waits.remove(id); return false }
        return withTimeoutOrNull(20_000) { d.await() } == true && out.length() > 44
    }

    // ---- disk cache ----
    private fun saveClips(f: File, list: List<DubClip>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("s", it.startMs).put("e", it.slotEndMs).put("p", it.path).put("d", it.durMs).put("m", it.male)) }
        f.writeText(arr.toString())
    }

    private fun loadClips(f: File): Boolean = runCatching {
        val arr = JSONArray(f.readText())
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            if (!File(o.getString("p")).exists()) return@runCatching false
        }
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val c = DubClip(o.getLong("s"), o.getLong("e"), o.getString("p"), o.getLong("d"), o.getBoolean("m"))
            clips[c.startMs] = c
        }
        true
    }.getOrDefault(false)
}

// ---------------------------------------------------------------- controller + timeline player
class DubController(private val ctx: Context, private val scope: CoroutineScope) {
    private val _status = MutableStateFlow(DubStatus())
    val status: StateFlow<DubStatus> = _status

    private var pipeline: DubPipeline? = null
    private val active = HashMap<Long, Pair<AudioTrack, DubClip>>()
    private val started = HashSet<Long>()
    private val loaded = ConcurrentHashMap<Long, Wav>()
    private val loading = ConcurrentHashMap.newKeySet<Long>()
    private var wasPlaying = false

    fun enable(uri: Uri, durationMs: Long, startPosMs: Long, src: String) {
        disable()
        val key = "${uri.toString().hashCode()}_$durationMs"
        pipeline = DubPipeline(ctx, scope, uri, key, src, durationMs, startPosMs) { _status.value = it }.also { it.start() }
    }

    fun disable() {
        pipeline?.stop(); pipeline = null
        flush(); loaded.clear(); loading.clear()
        _status.value = DubStatus()
    }

    /** Call on seek: silence everything and re-schedule from the new position. */
    fun flush() { active.values.forEach { release(it.first) }; active.clear(); started.clear() }

    /** True when the window under the playhead is dubbed (original audio is ducked there). */
    fun covered(posMs: Long) = pipeline?.isWindowDone(posMs) == true

    /** Call ~10x/second from the main thread with the ExoPlayer position. */
    fun tick(posMs: Long, playing: Boolean, speed: Float) {
        val p = pipeline ?: return
        p.focus(posMs)
        if (playing != wasPlaying) {
            active.values.forEach { (t, _) -> runCatching { if (playing) t.play() else t.pause() } }
            wasPlaying = playing
        }
        val it = active.entries.iterator()
        while (it.hasNext()) {
            val (_, pair) = it.next()
            val c = pair.second
            if (posMs >= c.startMs + c.durMs + 250 || posMs < c.startMs - 150) { release(pair.first); it.remove() }
        }
        for (c in p.clips.subMap(posMs - 15_000, true, posMs + 20_000, true).values) {
            if (!loaded.containsKey(c.startMs) && loading.add(c.startMs)) {
                scope.launch(Dispatchers.IO) {
                    readWav(File(c.path))?.let { loaded[c.startMs] = it }
                    loading.remove(c.startMs)
                }
            }
        }
        loaded.keys.removeIf { it < posMs - 30_000 }
        if (!playing) return
        for (c in p.clips.subMap(posMs - 15_000, true, posMs + 150, true).values) {
            if (c.startMs in started) continue
            if (posMs >= c.startMs + c.durMs - 150) { started += c.startMs; continue }
            val w = loaded[c.startMs] ?: continue
            started += c.startMs
            startClip(c, w, posMs - c.startMs, speed)
        }
    }

    private fun startClip(c: DubClip, w: Wav, offsetMs: Long, speed: Float) {
        runCatching {
            val mask = if (w.channels == 1) AudioFormat.CHANNEL_OUT_MONO else AudioFormat.CHANNEL_OUT_STEREO
            val t = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(w.sampleRate).setChannelMask(mask).build())
                .setBufferSizeInBytes(w.pcm.size * 2)
                .setTransferMode(AudioTrack.MODE_STATIC).build()
            t.write(w.pcm, 0, w.pcm.size)
            if (speed != 1f) runCatching { t.playbackParams = PlaybackParams().setSpeed(speed) }
            val skip = (offsetMs.coerceAtLeast(0) * w.sampleRate / 1000).toInt()
            if (skip > 0 && skip < w.pcm.size / w.channels) t.setPlaybackHeadPosition(skip)
            t.play()
            active[c.startMs] = t to c
        }
    }

    private fun release(t: AudioTrack) { runCatching { t.stop() }; runCatching { t.release() } }
}
