package com.pj.player

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.PlaybackParams
import android.net.Uri
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.speech.tts.Voice
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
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

/*
 * OFFLINE DUBBING, PRE-RENDERED.
 * Instead of dubbing "live" (which trails the picture), the audio is decoded faster than real time, recognised with word
 * timestamps (Vosk), translated (ML Kit) and spoken (Android TTS, male / female voice by pitch) into short clips that are
 * placed on a TIMELINE at their video timestamps. The player waits on a "Please wait — Dubbing in process" screen until the
 * first ~2.5 minutes are ready, plays with the original audio muted, and keeps dubbing the rest in the background; if
 * playback ever catches up with unfinished dubbing the player holds again, so voice and picture always match.
 */

data class DubClip(val startMs: Long, val slotEndMs: Long, val path: String, val durMs: Long, val male: Boolean)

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
    /** Decodes [startMs, endMs) of the video's audio to 16 kHz mono PCM (much faster than real time). */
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
                throw IllegalStateException("This phone can't decode the video's audio format ($audioMime) for dubbing (DTS / AC-3 often aren't supported)")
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
    /** Median F0 (Hz) of the voiced frames of a segment, or null when there is too little voiced speech. */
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

private class Seg(val startMs: Long, val endMs: Long, val text: String)

class DubRenderer(
    private val ctx: Context,
    private val scope: CoroutineScope,
    private val models: OfflineModelManager,
    private val translator: MlKitOfflineTranslator,
    private val langId: LanguageDetector,
) {
    enum class Phase { IDLE, PREPARING, READY, COMPLETE, ERROR }

    data class State(
        val phase: Phase = Phase.IDLE,
        val progress: Float = 0f,
        val doneWindows: Int = 0,
        val totalWindows: Int = 0,
        val message: String = "",
        val error: String? = null,
        val voiceMissing: Boolean = false,
        val lang: String? = null,
    ) { val percent get() = if (totalWindows == 0) 0 else doneWindows * 100 / totalWindows }

    companion object {
        const val WIN_MS = 30_000L
        const val INITIAL_MS = 60_000L    // start after about one minute is dubbed; the rest continues in the background
        const val MALE_F0_MAX = 165f
    }

    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state

    val clips = ConcurrentSkipListMap<Long, DubClip>()
    private val done = ConcurrentHashMap.newKeySet<Int>()
    private var job: Job? = null
    private var uri: Uri = Uri.EMPTY
    private var durationMs = 0L
    @Volatile private var nWin = 1
    @Volatile private var focusMs = 0L
    private var lang = "en"
    private var dir = File(ctx.cacheDir, "dub")
    private val voskModels = HashMap<String, Model>()
    private var tts: TextToSpeech? = null
    private var maleV: Voice? = null
    private var femaleV: Voice? = null
    private val waits = ConcurrentHashMap<String, CompletableDeferred<Boolean>>()
    private var seq = 0
    private var lastMale = true

    fun focus(ms: Long) { focusMs = ms }

    /** True when the 30 s window containing [posMs] has been dubbed. */
    fun isCovered(posMs: Long): Boolean {
        val idx = (posMs / WIN_MS).toInt()
        return idx >= nWin || done.contains(idx)
    }

    fun stop() {
        job?.cancel(); job = null
        _state.value = State()
    }

    private fun emit(phase: Phase, progress: Float, msg: String, err: String? = null, voiceMissing: Boolean = false) {
        _state.value = State(phase, progress, done.size, nWin, msg, err, voiceMissing, lang)
    }

    fun start(video: Uri, durationMs: Long, startPosMs: Long, source: String) {
        stop()
        uri = video
        this.durationMs = durationMs
        nWin = ((durationMs + WIN_MS - 1) / WIN_MS).toInt().coerceAtLeast(1)
        focusMs = startPosMs
        done.clear(); clips.clear()
        job = scope.launch(Dispatchers.Default) {
            try {
                emit(Phase.PREPARING, 0f, "Loading offline models…")
                lang = if (source == "auto") detectLanguage(startPosMs) else source
                check(models.isVoskInstalled(lang)) { "Speech model for ${langName(lang)} is not installed" }
                val key = "${uri.toString().hashCode()}_$durationMs"
                dir = File(ctx.cacheDir, "dub/$key-$lang-v2").apply { mkdirs() }
                if (!initTts()) return@launch
                emit(Phase.PREPARING, 0f, "Preparing ${langName(lang)} → Hindi…")

                val first = (startPosMs / WIN_MS).toInt().coerceIn(0, nWin - 1)
                val lastInitial = ((startPosMs + INITIAL_MS - 1) / WIN_MS).toInt().coerceAtMost(nWin - 1)
                val total = lastInitial - first + 1
                for ((n, idx) in (first..lastInitial).withIndex()) {
                    emit(Phase.PREPARING, n.toFloat() / total, "Dubbing the first minutes… ${n + 1}/$total")
                    processWindow(idx)
                }
                emit(Phase.READY, 1f, "Dubbing the rest in the background")
                while (isActive) {
                    val next = pickNext() ?: break
                    processWindow(next)
                    emit(Phase.READY, 1f, "Dubbing the rest in the background")
                }
                emit(Phase.COMPLETE, 1f, "Dub complete")
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                emit(Phase.ERROR, 0f, "", t.message ?: "Dubbing failed", voiceMissing = false)
            } finally {
                runCatching { tts?.stop(); tts?.shutdown() }; tts = null
                voskModels.values.forEach { runCatching { it.close() } }; voskModels.clear()
            }
        }
    }

    private fun pickNext(): Int? {
        val f = (focusMs / WIN_MS).toInt().coerceIn(0, nWin - 1)
        for (i in f until nWin) if (i !in done) return i
        for (i in 0 until f) if (i !in done) return i
        return null
    }

    // ---- language (Auto) ----
    private fun vosk(l: String): Model = voskModels.getOrPut(l) {
        check(models.isVoskInstalled(l)) { "Speech model for ${langName(l)} is not installed" }
        Model(models.voskDir(l).absolutePath)
    }

    private suspend fun detectLanguage(startMs: Long): String {
        val cands = listOf("en", "ja", "zh", "ko").filter { models.isVoskInstalled(it) }
        require(cands.isNotEmpty()) { "Download the offline language pack first" }
        if (cands.size == 1) return cands[0]
        emit(Phase.PREPARING, 0f, "Detecting the language…")
        val pcm = AudioDecoder.decode(ctx, uri, startMs, minOf(durationMs, startMs + 25_000))
        var best = cands[0]; var bestScore = -1f
        for (l in cands) {
            val text = recognize(pcm, l).joinToString(if (l == "zh" || l == "ja") "" else " ") { it.text }
            val len = text.replace(" ", "").length
            if (len == 0) continue
            val score = langId.confidenceFor(text, l) * minOf(1f, len / (if (l == "en") 15f else 5f))
            if (score > bestScore) { bestScore = score; best = l }
        }
        cands.filter { it != best }.forEach { voskModels.remove(it)?.let { m -> runCatching { m.close() } } }
        return best
    }

    // ---- one 30 s window ----
    private suspend fun processWindow(idx: Int) {
        if (idx in done) return
        val s = idx * WIN_MS
        val e = minOf(durationMs, s + WIN_MS)
        val jf = File(dir, "w$idx.json")
        if (jf.exists() && loadClips(jf)) { done += idx; return }

        val from = maxOf(0L, s - 2000)
        val pcm = AudioDecoder.decode(ctx, uri, from, minOf(durationMs, e + 5000))
        // keep only sentences that START in this window (times become window-relative)
        val all = recognize(pcm, lang).map { Seg(from + it.startMs - s, from + it.endMs - s, it.text) }
        val segs = all.filter { it.startMs >= 0 && it.startMs < e - s }
        val list = ArrayList<DubClip>()
        for ((i, sg) in segs.withIndex()) {
            currentCoroutineContext().ensureActive()
            val f0 = PitchGender.medianF0(pcm, sg.startMs + s - from, sg.endMs + s - from)
            val male = f0?.let { it < MALE_F0_MAX } ?: lastMale
            lastMale = male
            val text = if (lang == "zh" || lang == "ja") sg.text.replace(" ", "") else sg.text
            val hindi = translator.translate(text, lang, "hi").trim()
            if (hindi.isBlank()) continue
            val slotEnd = all.firstOrNull { it.startMs > sg.startMs }?.startMs ?: (sg.endMs + 2000)
            val slot = (slotEnd - sg.startMs).coerceAtLeast(600)
            val f = File(dir, "c${idx}_$i.wav")
            if (!synth(hindi, male, 1f, f)) continue
            var dur = readWav(f)?.durMs ?: continue
            if (dur > slot) {
                val rate = (dur.toFloat() / slot).coerceIn(1.05f, 2.0f)   // speak faster to fit before the next sentence
                if (synth(hindi, male, rate, f)) dur = readWav(f)?.durMs ?: dur
            }
            list += DubClip(s + sg.startMs, s + slotEnd, f.absolutePath, dur, male)
        }
        saveClips(jf, list)
        list.forEach { clips[it.startMs] = it }
        done += idx
    }

    private fun recognize(pcm: ShortArray, l: String): List<Seg> {
        val rec = Recognizer(vosk(l), 16000f)
        rec.setWords(true)
        val segs = ArrayList<Seg>()
        val joiner = if (l == "zh" || l == "ja") "" else " "
        fun take(json: String) {
            val arr = JSONObject(json).optJSONArray("result") ?: return
            if (arr.length() == 0) return
            val words = (0 until arr.length()).map { arr.getJSONObject(it) }
            fun ms(i: Int, k: String) = (words[i].getDouble(k) * 1000).toLong()
            var first = 0
            for (i in words.indices) {
                if (i == words.lastIndex || ms(i + 1, "start") - ms(i, "end") > 500 || ms(i, "end") - ms(first, "start") > 7000) {
                    val text = words.subList(first, i + 1).joinToString(joiner) { it.getString("word") }.trim()
                    if (text.isNotEmpty()) segs += Seg(ms(first, "start"), ms(i, "end"), text)
                    first = i + 1
                }
            }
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

    // ---- TTS: Hindi, offline voices, male / female ----
    private suspend fun initTts(): Boolean {
        val e: TextToSpeech? = withContext(Dispatchers.Main) {
            suspendCancellableCoroutine { cont ->
                var engine: TextToSpeech? = null
                engine = TextToSpeech(ctx) { status ->
                    if (status == TextToSpeech.SUCCESS) cont.resume(engine) else cont.resume(null)
                }
                cont.invokeOnCancellation { engine?.shutdown() }
            }
        }
        if (e == null) { emit(Phase.ERROR, 0f, "", "Text-to-speech failed to start"); return false }
        val r = e.setLanguage(Locale("hi", "IN"))
        val offline = e.voices.orEmpty().filter { it.locale.language == "hi" && !it.isNetworkConnectionRequired }.sortedBy { it.name }
        if (r == TextToSpeech.LANG_MISSING_DATA || r == TextToSpeech.LANG_NOT_SUPPORTED || offline.isEmpty()) {
            e.shutdown()
            emit(Phase.ERROR, 0f, "", "Offline Hindi voice missing", voiceMissing = true)
            return false
        }
        femaleV = offline.firstOrNull()
        maleV = offline.getOrNull(1) ?: femaleV
        e.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(id: String?) {}
            override fun onDone(id: String?) { id?.let { waits.remove(it)?.complete(true) } }
            @Deprecated("Deprecated in Java")
            override fun onError(id: String?) { id?.let { waits.remove(it)?.complete(false) } }
            override fun onError(id: String?, errorCode: Int) { id?.let { waits.remove(it)?.complete(false) } }
        })
        tts = e
        return true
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

    // ---- disk cache (re-opening the same video is instant) ----
    private fun saveClips(f: File, list: List<DubClip>) {
        val arr = JSONArray()
        list.forEach { arr.put(JSONObject().put("s", it.startMs).put("e", it.slotEndMs).put("p", it.path).put("d", it.durMs).put("m", it.male)) }
        f.writeText(arr.toString())
    }

    private fun loadClips(f: File): Boolean = runCatching {
        val arr = JSONArray(f.readText())
        for (i in 0 until arr.length()) if (!File(arr.getJSONObject(i).getString("p")).exists()) return@runCatching false
        for (i in 0 until arr.length()) {
            val o = arr.getJSONObject(i)
            val c = DubClip(o.getLong("s"), o.getLong("e"), o.getString("p"), o.getLong("d"), o.getBoolean("m"))
            clips[c.startMs] = c
        }
        true
    }.getOrDefault(false)
}

/** Plays the dubbed clips with AudioTrack, scheduled against the ExoPlayer position (pause / seek / speed safe). */
class DubPlayback(private val scope: CoroutineScope) {
    private val active = HashMap<Long, Pair<AudioTrack, DubClip>>()
    private val started = HashSet<Long>()
    private val loaded = ConcurrentHashMap<Long, Wav>()
    private val loading = ConcurrentHashMap.newKeySet<Long>()
    private var wasPlaying = false

    fun flush() { active.values.forEach { release(it.first) }; active.clear(); started.clear() }
    fun release() { flush(); loaded.clear(); loading.clear() }

    /** Call ~10×/second on the main thread with the ExoPlayer position. */
    fun tick(posMs: Long, playing: Boolean, speed: Float, clips: ConcurrentSkipListMap<Long, DubClip>) {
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
        for (c in clips.subMap(posMs - 15_000, true, posMs + 20_000, true).values) {
            if (!loaded.containsKey(c.startMs) && loading.add(c.startMs)) {
                scope.launch(Dispatchers.IO) {
                    readWav(File(c.path))?.let { loaded[c.startMs] = it }
                    loading.remove(c.startMs)
                }
            }
        }
        loaded.keys.removeIf { it < posMs - 30_000 }
        if (!playing) return
        for (c in clips.subMap(posMs - 15_000, true, posMs + 150, true).values) {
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
