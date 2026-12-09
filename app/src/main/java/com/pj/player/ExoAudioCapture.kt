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
import kotlin.math.max
import kotlin.math.sqrt

/**
 * Sits inside ExoPlayer's audio sink and copies the decoded PCM (no microphone, so no echo or room noise):
 * stereo -> mono -> 16 kHz -> Voice Activity Detection -> speech chunks delivered to [sink].
 * The audio itself passes through untouched; the dubbing manager ducks the player volume instead.
 */
@OptIn(UnstableApi::class)
class ExoAudioCaptureProcessor : BaseAudioProcessor() {
    @Volatile var enabled = false
    @Volatile var sink: ((ShortArray) -> Unit)? = null

    private var channels = 2
    private val resampler = StreamResampler()
    private val vad = VadSegmenter { chunk -> sink?.invoke(chunk) }
    private val lock = Any()

    /** Drops any half-collected sentence (call on seek / pause). */
    fun reset() = synchronized(lock) { resampler.reset(); vad.reset() }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        channels = inputAudioFormat.channelCount
        synchronized(lock) { resampler.configure(inputAudioFormat.sampleRate); vad.reset() }
        return inputAudioFormat
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        if (size == 0) return
        if (enabled && sink != null) tap(inputBuffer.duplicate().order(ByteOrder.LITTLE_ENDIAN), size)
        val out = replaceOutputBuffer(size)
        out.put(inputBuffer)
        out.flip()
    }

    private fun tap(buf: ByteBuffer, size: Int) {
        val frames = size / (2 * channels)
        if (frames == 0) return
        val mono = ShortArray(frames)
        val sb = buf.asShortBuffer()
        for (f in 0 until frames) {
            var sum = 0
            for (c in 0 until channels) sum += sb.get().toInt()
            mono[f] = (sum / channels).toShort()
        }
        synchronized(lock) { vad.push(resampler.process(mono)) }
    }

    override fun onFlush() { reset() }
}

/** Streaming linear-interpolation resampler to 16 kHz (keeps state across buffers). */
class StreamResampler {
    private var step = 1.0
    private var pos = 0.0
    private var last = 0

    fun configure(sampleRate: Int) { step = sampleRate / 16000.0; reset() }
    fun reset() { pos = 0.0; last = 0 }

    fun process(input: ShortArray): ShortArray {
        if (step == 1.0 || input.isEmpty()) return input
        val out = ShortArray(((input.size - pos) / step).toInt() + 2)
        var n = 0
        var p = pos
        while (p.toInt().let { if (p < 0) -1 else it } + 1 <= input.size - 1) {
            val i0 = if (p < 0) -1 else p.toInt()
            val s0 = if (i0 < 0) last else input[i0].toInt()
            val s1 = input[i0 + 1].toInt()
            val frac = p - i0
            out[n++] = (s0 + (s1 - s0) * frac).toInt().toShort()
            p += step
        }
        pos = p - input.size
        last = input[input.size - 1].toInt()
        return out.copyOf(n)
    }
}

/**
 * Energy-based Voice Activity Detection. Speech starts after 3 loud 20 ms frames (with 160 ms pre-roll) and
 * ends after ~560 ms of silence, so sentences aren't cut mid-word. Very long speech is cut at a short pause (>=8 s)
 * or hard-capped at 12 s.
 */
class VadSegmenter(private val onChunk: (ShortArray) -> Unit) {
    private companion object {
        const val FRAME = 320                 // 20 ms @ 16 kHz
        const val START_FRAMES = 3
        const val END_SILENCE = 28            // ~560 ms
        const val SOFT_CUT_FRAMES = 400       // 8 s
        const val SOFT_CUT_SILENCE = 8        // 160 ms
        const val MAX_FRAMES = 600            // 12 s
        const val MIN_FRAMES = 20             // 400 ms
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

    fun reset() {
        fill = 0; speaking = false; voiced = 0; silence = 0; frames = 0; speechLen = 0; pre.clear()
    }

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
        val ok = frames >= MIN_FRAMES
        val chunk = if (ok) speech.copyOf(speechLen) else null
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
