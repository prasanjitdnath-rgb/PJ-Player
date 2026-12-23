package com.pj.player

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Sits inside ExoPlayer's audio sink and copies the decoded PCM (no microphone → no echo / room noise):
 * N-channel → mono → low-pass → 16 kHz → [rawSink]. The audio itself passes through untouched;
 * the dubbing manager ducks the player volume instead.
 *
 * Review fixes vs. the previous version: no VAD / engine logic inside the audio thread any more (the engines own that),
 * anti-aliasing filter before decimation, the sink is called OUTSIDE the lock (no lock-order deadlocks),
 * @Volatile sink, safe on channel counts other than 2, and reset on every flush.
 */
@OptIn(UnstableApi::class)
class ExoAudioCaptureProcessor : BaseAudioProcessor() {
    /** Receives continuous 16 kHz mono PCM while set. Must return quickly (it runs on the playback thread). */
    @Volatile var rawSink: ((ShortArray) -> Unit)? = null

    @Volatile private var channels = 2
    /** True while dubbing: strip the original voice and keep the background. */
    @Volatile var removeVocals = false
    private val remover = VocalRemover()
    private val resampler = StreamResampler()
    private val lock = Any()

    /** Drops any half-collected audio (call on seek / pause). NOTE: BaseAudioProcessor.reset() is final, so this has its own name. */
    fun clearBuffers() { synchronized(lock) { resampler.reset() } }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        channels = max(1, inputAudioFormat.channelCount)
        synchronized(lock) { resampler.configure(inputAudioFormat.sampleRate) }
        remover.configure(inputAudioFormat.sampleRate)
        return inputAudioFormat // pass-through
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        if (size == 0) return
        val sink = rawSink
        if (sink != null) tap(inputBuffer.duplicate().order(ByteOrder.LITTLE_ENDIAN), size, sink)
        val out = replaceOutputBuffer(size)
        if (removeVocals) remover.process(inputBuffer, out, channels) else out.put(inputBuffer)
        out.flip()
    }

    private fun tap(buf: ByteBuffer, size: Int, sink: (ShortArray) -> Unit) {
        val ch = channels
        val frames = size / (2 * ch)
        if (frames == 0) return
        val mono = ShortArray(frames)
        val sb = buf.asShortBuffer()
        for (f in 0 until frames) {
            var sum = 0
            for (c in 0 until ch) sum += sb.get().toInt()
            mono[f] = (sum / ch).toShort()
        }
        val r = synchronized(lock) { resampler.process(mono) }
        if (r.isNotEmpty()) sink(r)
    }

    override fun onFlush() { clearBuffers(); remover.reset() }
}

/**
 * Speech is mixed in the centre. 5.1/7.1: mute the centre channel. Stereo: keep the side signal (L−R) plus the
 * centre's deep bass and top end. Mono can't be separated, so only bass and treble survive.
 */
class VocalRemover {
    private var aLow = 0.02
    private var aHigh = 0.6
    private var l1 = 0.0
    private var l2 = 0.0
    private var h1 = 0.0
    private var h2 = 0.0

    fun configure(sr: Int) {
        aLow = 1.0 - exp(-2.0 * PI * 140.0 / sr)
        aHigh = 1.0 - exp(-2.0 * PI * 8000.0 / sr)
        reset()
    }
    fun reset() { l1 = 0.0; l2 = 0.0; h1 = 0.0; h2 = 0.0 }

    private fun keep(mid: Double): Double {
        l1 += aLow * (mid - l1); l2 += aLow * (l1 - l2)
        h1 += aHigh * (mid - h1); h2 += aHigh * (h1 - h2)
        return l2 + (mid - h2) * 0.5
    }
    private fun clip(v: Double) = v.toInt().coerceIn(-32768, 32767).toShort()

    fun process(input: ByteBuffer, out: ByteBuffer, ch: Int) {
        val src = input.order(ByteOrder.LITTLE_ENDIAN)
        while (src.remaining() >= 2 * ch) {
            when {
                ch == 2 -> {
                    val l = src.short.toDouble(); val r = src.short.toDouble()
                    val side = (l - r) * 0.7
                    val c = keep((l + r) / 2)
                    out.putShort(clip(c + side)); out.putShort(clip(c - side))
                }
                ch >= 6 -> for (i in 0 until ch) { val v = src.short; out.putShort(if (i == 2) 0 else v) }
                else -> {
                    var sum = 0.0
                    for (i in 0 until ch) sum += src.short
                    val v = clip(keep(sum / ch))
                    for (i in 0 until ch) out.putShort(v)
                }
            }
        }
    }
}

/** Streaming resampler to 16 kHz: two one-pole low-pass stages (anti-aliasing) + linear interpolation, state kept across buffers. */
class StreamResampler {
    private var step = 1.0
    private var pos = 0.0
    private var last = 0
    private var a = 1.0
    private var y1 = 0.0
    private var y2 = 0.0

    fun configure(sampleRate: Int) {
        step = sampleRate / 16000.0
        a = if (step > 1.0) 1.0 - exp(-2.0 * PI * 7000.0 / sampleRate) else 1.0
        reset()
    }

    fun reset() { pos = 0.0; last = 0; y1 = 0.0; y2 = 0.0 }

    fun process(input: ShortArray): ShortArray {
        if (input.isEmpty() || step == 1.0) return input
        val src = if (a < 1.0) {
            val f = ShortArray(input.size)
            for (i in input.indices) {
                y1 += a * (input[i] - y1)
                y2 += a * (y1 - y2)
                f[i] = y2.toInt().coerceIn(-32768, 32767).toShort()
            }
            f
        } else input
        val out = ShortArray(((src.size - pos) / step).toInt() + 3)
        var n = 0
        var p = pos
        while (n < out.size) {
            val i0 = if (p < 0) -1 else p.toInt()
            if (i0 + 1 > src.size - 1) break
            val s0 = if (i0 < 0) last else src[i0].toInt()
            val s1 = src[i0 + 1].toInt()
            out[n++] = (s0 + (s1 - s0) * (p - i0)).toInt().toShort()
            p += step
        }
        pos = p - src.size
        last = src[src.size - 1].toInt()
        return out.copyOf(n)
    }
}

/**
 * Energy-based Voice Activity Detection (used by the offline engine). Speech starts after 3 loud 20 ms frames
 * (with 160 ms pre-roll) and ends after ~560 ms of silence, so sentences aren't cut mid-word. Very long speech is
 * cut at a short pause (≥ 8 s) or hard-capped at 12 s. Not thread-safe: guard externally.
 */
class VadSegmenter(private val onChunk: (ShortArray) -> Unit) {
    private companion object {
        const val FRAME = 320
        const val START_FRAMES = 3
        const val END_SILENCE = 28
        const val SOFT_CUT_FRAMES = 400
        const val SOFT_CUT_SILENCE = 8
        const val MAX_FRAMES = 600
        const val MIN_FRAMES = 20
        const val PRE_ROLL = 8
    }

    private val frame = ShortArray(FRAME)
    private var fill = 0
    private var noise = 300.0
    private var speaking = false
    private var voiced = 0
    private var silence = 0
    private var frames = 0
    private val pre = ArrayDeque<ShortArray>()
    private var speech = ShortArray(16000 * 4)
    private var speechLen = 0

    fun reset() { fill = 0; speaking = false; voiced = 0; silence = 0; frames = 0; speechLen = 0; pre.clear() }

    fun push(s: ShortArray) {
        var i = 0
        while (i < s.size) {
            val n = minOf(FRAME - fill, s.size - i)
            System.arraycopy(s, i, frame, fill, n)
            fill += n; i += n
            if (fill == FRAME) { onFrame(frame.copyOf()); fill = 0 }
        }
    }

    private fun rms(f: ShortArray): Double {
        var sum = 0.0
        for (v in f) sum += v.toDouble() * v
        return sqrt(sum / f.size)
    }

    private fun append(f: ShortArray) {
        if (speechLen + f.size > speech.size) speech = speech.copyOf(max(speech.size * 2, speechLen + f.size))
        System.arraycopy(f, 0, speech, speechLen, f.size)
        speechLen += f.size
    }

    private fun onFrame(f: ShortArray) {
        val r = rms(f)
        val loud = r > max(450.0, noise * 2.8)
        if (!speaking) {
            noise = noise * 0.95 + r * 0.05
            pre.addLast(f)
            if (pre.size > PRE_ROLL) pre.removeFirst()
            if (loud) {
                voiced++
                if (voiced >= START_FRAMES) {
                    speaking = true; silence = 0; speechLen = 0; frames = pre.size
                    pre.forEach { append(it) }
                    pre.clear()
                }
            } else voiced = 0
        } else {
            append(f); frames++
            if (loud) silence = 0 else silence++
            if (silence >= END_SILENCE || frames >= MAX_FRAMES || (frames >= SOFT_CUT_FRAMES && silence >= SOFT_CUT_SILENCE)) finish()
        }
    }

    private fun finish() {
        val chunk = if (frames >= MIN_FRAMES) speech.copyOf(speechLen) else null
        speaking = false; voiced = 0; silence = 0; frames = 0; speechLen = 0
        if (chunk != null) onChunk(chunk)
    }
}

/** RenderersFactory that installs the capture processor into ExoPlayer's audio sink. */
@OptIn(UnstableApi::class)
class DubbingRenderersFactory(
    context: android.content.Context,
    private val processor: ExoAudioCaptureProcessor,
) : DefaultRenderersFactory(context) {

    override fun buildAudioSink(
        context: android.content.Context,
        enableFloatOutput: Boolean,
        enableAudioTrackPlaybackParams: Boolean,
    ): AudioSink = DefaultAudioSink.Builder(context)
        .setEnableFloatOutput(false) // force PCM-16 so the processor always applies
        .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
        .setAudioProcessors(arrayOf<AudioProcessor>(processor))
        .build()
}
