package com.aistudio.mediatool.core.spatial

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer

/**
 * Media3's ToFloatPcmAudioProcessor handles high-resolution integer PCM.
 * This companion handles only low-resolution input, without a second quantization.
 */
@OptIn(UnstableApi::class)
internal class LowResolutionFloatProcessor : BaseAudioProcessor() {
    override fun onConfigure(input: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (input.encoding !in listOf(C.ENCODING_PCM_8BIT, C.ENCODING_PCM_16BIT, C.ENCODING_PCM_16BIT_BIG_ENDIAN)) {
            throw AudioProcessor.UnhandledAudioFormatException(input)
        }
        return AudioProcessor.AudioFormat(input.sampleRate, input.channelCount, C.ENCODING_PCM_FLOAT)
    }

    override fun queueInput(input: ByteBuffer) {
        val bytes = if (inputAudioFormat.encoding == C.ENCODING_PCM_8BIT) 1 else 2
        require(input.remaining() % inputAudioFormat.bytesPerFrame == 0) { "Incomplete PCM frame" }
        val out = replaceOutputBuffer(input.remaining() / bytes * Float.SIZE_BYTES)
        while (input.hasRemaining()) {
            val sample = when (inputAudioFormat.encoding) {
                C.ENCODING_PCM_8BIT -> ((input.get().toInt() and 255) - 128) / 128f
                C.ENCODING_PCM_16BIT -> {
                    val low = input.get().toInt() and 255
                    val high = input.get().toInt()
                    ((high shl 8) or low) / 32768f
                }
                else -> {
                    val high = input.get().toInt()
                    val low = input.get().toInt() and 255
                    ((high shl 8) or low) / 32768f
                }
            }
            out.putFloat(sample)
        }
        out.flip()
    }
}

/** Integer frame counters avoid accumulated rounding error at 44.1/48/96 kHz. */
internal class SpatialFloatTimeline(private val sampleRate: Int) {
    private var anchorUs: Long? = null
    private var submittedInputFrames = 0L
    private var submittedOutputFrames = 0L
    private fun us(frames: Long) = frames / sampleRate * 1_000_000L +
        frames % sampleRate * 1_000_000L / sampleRate

    fun hasAnchor(): Boolean = anchorUs != null
    fun start(ptsUs: Long) {
        anchorUs = ptsUs
        submittedInputFrames = 0
        submittedOutputFrames = 0
    }
    fun isDiscontinuous(ptsUs: Long): Boolean {
        val anchor = anchorUs ?: return false
        return kotlin.math.abs(ptsUs - (anchor + us(submittedInputFrames))) > 200_000L
    }
    fun acceptInput(frames: Int) { submittedInputFrames += frames }
    fun nextOutputTimeUs(): Long = checkNotNull(anchorUs) + us(submittedOutputFrames)
    fun acceptOutput(frames: Int) { submittedOutputFrames += frames }
}
