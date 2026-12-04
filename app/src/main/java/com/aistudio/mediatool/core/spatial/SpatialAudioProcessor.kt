package com.aistudio.mediatool.core.spatial

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToInt

/**
 * Media3 ExoPlayer real-time AudioProcessor backed by Steam Audio 4.8.1 (HOA room + LR4 bass
 * management + dual binaural speakers). Parameter updates apply on the next 512-frame block (~10 ms)
 * without restarting playback.
 */
@OptIn(UnstableApi::class)
class SpatialAudioProcessor(
    initialConfig: SoundstageConfig = SoundstageConfig(),
) : BaseAudioProcessor() {

    private val desiredConfig = AtomicReference(initialConfig.normalized())
    private var appliedConfig: SoundstageConfig = initialConfig.normalized()
    private var activeSofaPath: String? = null
    private var session: RealtimeSpatialSessionHandle? = null

    private var inputFloatScratch = FloatArray(RealtimeSpatialBridge.DEFAULT_FRAME_SIZE * 2)
    private var outputFloatScratch = FloatArray(RealtimeSpatialBridge.DEFAULT_FRAME_SIZE * 2)
    private var isPcmFloat = false

    fun updateConfig(config: SoundstageConfig) {
        desiredConfig.set(config.normalized())
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val supportedEncoding = inputAudioFormat.encoding == C.ENCODING_PCM_16BIT ||
            inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        if (!supportedEncoding || inputAudioFormat.channelCount !in 1..2 || inputAudioFormat.sampleRate <= 0) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        isPcmFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        return AudioProcessor.AudioFormat(
            inputAudioFormat.sampleRate,
            2,
            inputAudioFormat.encoding,
        )
    }

    override fun onFlush() {
        ensureSession()
        session?.reset()
    }

    override fun onReset() {
        releaseSession()
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        val inChannels = inputAudioFormat.channelCount
        val bytesPerSample = if (isPcmFloat) Float.SIZE_BYTES else Short.SIZE_BYTES
        val frames = remaining / (inChannels * bytesPerSample)
        if (frames <= 0) return

        ensureSession()
        syncParamsIfNeeded()

        val requiredSamples = frames * 2
        if (inputFloatScratch.size < requiredSamples) {
            inputFloatScratch = FloatArray(requiredSamples)
            outputFloatScratch = FloatArray(requiredSamples)
        }

        if (isPcmFloat) {
            for (i in 0 until frames) {
                val l = inputBuffer.float
                val r = if (inChannels == 2) inputBuffer.float else l
                inputFloatScratch[i * 2] = l
                inputFloatScratch[i * 2 + 1] = r
            }
        } else {
            for (i in 0 until frames) {
                val l = inputBuffer.short / 32768f
                val r = if (inChannels == 2) inputBuffer.short / 32768f else l
                inputFloatScratch[i * 2] = l
                inputFloatScratch[i * 2 + 1] = r
            }
        }

        val active = session
        if (active != null) {
            active.processInterleaved(inputFloatScratch, outputFloatScratch, frames)
        } else {
            inputFloatScratch.copyInto(outputFloatScratch, 0, 0, requiredSamples)
        }

        val outBytes = frames * 2 * bytesPerSample
        val outBuffer = replaceOutputBuffer(outBytes)
        if (isPcmFloat) {
            for (i in 0 until requiredSamples) {
                outBuffer.putFloat(outputFloatScratch[i])
            }
        } else {
            for (i in 0 until requiredSamples) {
                val sample = (outputFloatScratch[i].coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
                outBuffer.putShort(sample)
            }
        }
        outBuffer.flip()
    }

    private fun ensureSession() {
        val sampleRate = inputAudioFormat.sampleRate
        if (sampleRate <= 0) return
        val target = desiredConfig.get()
        if (session != null && activeSofaPath == target.customSofaPath) return
        releaseSession()
        runCatching {
            val created = RealtimeSpatialBridge.createSession(
                sampleRate = sampleRate,
                frameSize = RealtimeSpatialBridge.DEFAULT_FRAME_SIZE,
                sofaPath = target.customSofaPath,
            )
            created.updateParams(target)
            session = created
            appliedConfig = target
            activeSofaPath = target.customSofaPath
        }
    }

    private fun syncParamsIfNeeded() {
        val target = desiredConfig.get()
        if (target == appliedConfig) return
        if (target.customSofaPath != activeSofaPath) {
            ensureSession()
            return
        }
        session?.updateParams(target)
        appliedConfig = target
    }

    private fun releaseSession() {
        session?.close()
        session = null
        activeSofaPath = null
    }
}
