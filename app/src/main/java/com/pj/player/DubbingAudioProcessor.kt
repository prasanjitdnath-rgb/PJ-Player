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

/**
 * Sits inside DefaultAudioSink. For every PCM-16 chunk it:
 *  1. taps a mono copy of the ORIGINAL audio for the dubbing engine, and
 *  2. when [duckingEnabled], attenuates output to [duckGain] (15%) with a short ramp (no clicks).
 * It runs before Sonic, so the tap is always at 1.0x speed.
 */
@OptIn(UnstableApi::class)
class DubbingAudioProcessor : BaseAudioProcessor() {

    fun interface PcmListener { fun onPcm(monoPcm16Le: ByteArray, sampleRate: Int) }

    @Volatile var duckingEnabled = false
    @Volatile var duckGain = 0.15f
    @Volatile var pcmListener: PcmListener? = null
    @Volatile var flushListener: Runnable? = null

    private var channels = 2
    private var sampleRate = 44100
    private var gain = 1f

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        channels = inputAudioFormat.channelCount
        sampleRate = inputAudioFormat.sampleRate
        return inputAudioFormat // pass-through format
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val size = inputBuffer.remaining()
        if (size == 0) return
        val out = replaceOutputBuffer(size)
        val listener = pcmListener
        val target = if (duckingEnabled) duckGain else 1f
        val src = inputBuffer.order(ByteOrder.LITTLE_ENDIAN)
        val frames = size / (2 * channels)
        val mono = if (listener != null) ShortArray(frames) else null

        for (f in 0 until frames) {
            gain += (target - gain) * 0.002f // ~10 ms smoothing
            var sum = 0
            for (c in 0 until channels) {
                val s = src.short.toInt()
                sum += s
                out.putShort((s * gain).toInt().coerceIn(-32768, 32767).toShort())
            }
            mono?.set(f, (sum / channels).toShort())
        }
        while (src.hasRemaining()) out.put(src.get()) // partial-frame remainder
        out.flip()

        if (listener != null && mono != null) {
            val bytes = ByteArray(frames * 2)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(mono)
            listener.onPcm(bytes, sampleRate)
        }
    }

    override fun onFlush() {
        gain = if (duckingEnabled) duckGain else 1f
        flushListener?.run()
    }

    override fun onReset() {
        gain = 1f
    }
}

/** RenderersFactory that installs [DubbingAudioProcessor] into the audio sink. */
@OptIn(UnstableApi::class)
class DubbingRenderersFactory(
    context: android.content.Context,
    private val processor: DubbingAudioProcessor,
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
