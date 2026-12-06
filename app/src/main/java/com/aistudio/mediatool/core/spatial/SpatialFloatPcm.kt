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
    fun mayHavePendingFrames(): Boolean = submittedInputFrames > submittedOutputFrames
}

/** Gapless trim before HRTF/BRIR. Retain only the declared end-padding bytes,
 * never a full decoded track. At an internal discontinuity, emit the holdback
 * rather than treating those valid samples as encoder padding.
 */
@OptIn(UnstableApi::class)
internal class SpatialPcmTrimProcessor(
    private val startFrames: Int,
    private val endFrames: Int,
) : BaseAudioProcessor() {
    private var skipBytes = 0
    private var held = ByteArray(0)
    private var heldCount = 0
    var discardPaddingAtEnd = true

    override fun onConfigure(input: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        require(startFrames >= 0 && endFrames >= 0 && input.bytesPerFrame > 0)
        require(startFrames.toLong() * input.bytesPerFrame <= 16L * 1024 * 1024)
        require(endFrames.toLong() * input.bytesPerFrame <= 16L * 1024 * 1024)
        return if (startFrames != 0 || endFrames != 0) input else AudioProcessor.AudioFormat.NOT_SET
    }

    override fun onFlush() {
        val frameBytes = inputAudioFormat.bytesPerFrame.coerceAtLeast(0)
        skipBytes = startFrames * frameBytes
        held = ByteArray(endFrames * frameBytes)
        heldCount = 0
        discardPaddingAtEnd = true
    }

    override fun queueInput(input: ByteBuffer) {
        require(input.remaining() % inputAudioFormat.bytesPerFrame == 0)
        val skip = minOf(skipBytes, input.remaining())
        input.position(input.position() + skip)
        skipBytes -= skip
        if (!input.hasRemaining()) return
        val emit = (heldCount + input.remaining() - held.size).coerceAtLeast(0)
        val out = replaceOutputBuffer(emit)
        val fromHeld = minOf(heldCount, emit)
        out.put(held, 0, fromHeld)
        heldCount -= fromHeld
        System.arraycopy(held, fromHeld, held, 0, heldCount)
        val fromInput = emit - fromHeld
        val end = input.limit()
        input.limit(input.position() + fromInput)
        out.put(input)
        input.limit(end)
        val remaining = input.remaining()
        input.get(held, heldCount, remaining)
        heldCount += remaining
        out.flip()
    }

    override fun onQueueEndOfStream() {
        if (!discardPaddingAtEnd && heldCount > 0) {
            replaceOutputBuffer(heldCount).put(held, 0, heldCount).flip()
        }
        heldCount = 0
    }

    override fun onReset() {
        held = ByteArray(0)
        heldCount = 0
        skipBytes = 0
    }
}

/** Media3 1.8 can forward EOS more than once from an already-ended stage.
 * A processor with a generated tail must receive exactly one signal per flush.
 * Delegation keeps the original configure/queue/getOutput contract intact.
 */
@OptIn(UnstableApi::class)
internal class OncePerStreamAudioProcessor(
    private val delegate: AudioProcessor,
) : AudioProcessor by delegate {
    private var eosRequested = false
    private var eosSent = false
    private var outstandingOutput: ByteBuffer? = null
    private var awaitingOutput = false

    private fun dispatchEosIfReady() {
        // BaseAudioProcessor can reuse the exact memory backing its previous
        // output when onQueueEndOfStream generates a tail. Never generate a
        // tail before that buffer has been consumed by the next stage.
        if (!eosRequested || eosSent || awaitingOutput ||
            outstandingOutput?.hasRemaining() == true) return
        // The consumed buffer may be reused by the delegate for the tail.
        // Drop our old reference BEFORE calling it, or getOutput() could
        // return the reused storage without acknowledging the delegate's output.
        outstandingOutput = null
        eosSent = true
        delegate.queueEndOfStream()
    }

    override fun queueEndOfStream() {
        eosRequested = true
        dispatchEosIfReady()
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        dispatchEosIfReady()
        if (eosRequested) {
            check(!inputBuffer.hasRemaining()) { "PCM supplied after EOS" }
            return
        }
        check(!awaitingOutput && outstandingOutput?.hasRemaining() != true) {
            "PCM supplied before prior output was consumed"
        }
        // queueInput may clear and refill the same ByteBuffer instance.
        outstandingOutput = null
        delegate.queueInput(inputBuffer)
        awaitingOutput = true
    }

    override fun getOutput(): ByteBuffer {
        outstandingOutput?.let { if (it.hasRemaining()) return it }
        dispatchEosIfReady()
        val result = delegate.output
        awaitingOutput = false
        outstandingOutput = result
        return result
    }

    override fun isEnded(): Boolean {
        if (awaitingOutput || outstandingOutput?.hasRemaining() == true) return false
        dispatchEosIfReady()
        return eosSent && delegate.isEnded
    }

    private fun resetBoundary() {
        eosRequested = false
        eosSent = false
        awaitingOutput = false
        outstandingOutput = null
    }

    override fun flush() {
        resetBoundary()
        delegate.flush()
    }

    override fun reset() {
        resetBoundary()
        delegate.reset()
    }
}
