package com.aistudio.mediatool.core.spatial

import android.os.Build
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessingPipeline
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.common.util.Util
import androidx.media3.exoplayer.audio.AudioOffloadSupport
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.ChannelMappingAudioProcessor
import androidx.media3.exoplayer.audio.ForwardingAudioSink
import androidx.media3.exoplayer.audio.ToFloatPcmAudioProcessor
import com.google.common.collect.ImmutableList
import java.nio.ByteBuffer

/**
 * Default Float32 playback path for modes 1/2. Media3 1.8's DefaultAudioSink
 * skips custom processors for high-resolution output. Process mapped/trimmed
 * PCM here, then delegate Float32 stereo, position tracking and nonblocking
 * AudioTrack writes to the unmodified Media3 sink. No passthrough/offload.
 *
 * Enabled by default at the owner's request. Device routing, A/V sync and
 * codec output still require physical-device validation. A PCM16 compatibility
 * build is available with -PspatialFloatPreview=false; no silent fallback.
 * One processor owner, all methods on renderer thread.
 */
@OptIn(UnstableApi::class)
internal class SpatialFloatAudioSink(
    private val downstream: AudioSink,
    private val spatial: AudioProcessor,
    private val setFullTail: (Boolean) -> Unit = {},
) : ForwardingAudioSink(downstream) {

    private data class Configuration(val format: Format, val map: IntArray?)
    private var pending: Configuration? = null
    private var active: Configuration? = null
    private var pipeline: AudioProcessingPipeline? = null
    private var trimming: SpatialPcmTrimProcessor? = null
    private var timeline: SpatialFloatTimeline? = null
    private var retainedInput: ByteBuffer? = null
    private var retainedOutput: ByteBuffer? = null
    private var retainedOutputFrames = 0
    private var retainedOutputPts = 0L
    private var discontinuity = false
    private var eosQueued = false
    private var ended = false

    private fun outputFormat(input: Format) = input.buildUpon()
        .setSampleMimeType(MimeTypes.AUDIO_RAW)
        .setPcmEncoding(C.ENCODING_PCM_FLOAT)
        .setChannelCount(2)
        .setEncoderDelay(0)
        .setEncoderPadding(0)
        .build()

    override fun getFormatSupport(format: Format): Int {
        if (format.sampleMimeType != MimeTypes.AUDIO_RAW ||
            !Util.isEncodingLinearPcm(format.pcmEncoding) ||
            !SpatialInputFormat.supports(format.channelCount, format.sampleRate)) return AudioSink.SINK_FORMAT_UNSUPPORTED
        return if (downstream.getFormatSupport(outputFormat(format)) == AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY) {
            // Advertise Float32 to MediaCodec; 16-bit-only decoders may still output int16.
            if (format.pcmEncoding == C.ENCODING_PCM_FLOAT) AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
            else AudioSink.SINK_FORMAT_SUPPORTED_WITH_TRANSCODING
        } else AudioSink.SINK_FORMAT_UNSUPPORTED
    }

    override fun supportsFormat(format: Format) = getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED
    override fun getFormatOffloadSupport(format: Format) = AudioOffloadSupport.DEFAULT_UNSUPPORTED
    override fun setOffloadMode(offloadMode: Int) {
        // Offload is unsupported before API 29 and must remain disabled for DSP.
        if (Build.VERSION.SDK_INT >= 29) downstream.setOffloadMode(AudioSink.OFFLOAD_MODE_DISABLED)
    }
    override fun setSkipSilenceEnabled(skipSilenceEnabled: Boolean) { downstream.setSkipSilenceEnabled(false) }
    override fun enableTunnelingV21() { throw IllegalStateException("Spatial Float32 does not support tunneling") }

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        val mappedCount = outputChannels?.size ?: inputFormat.channelCount
        if (inputFormat.sampleMimeType != MimeTypes.AUDIO_RAW || !SpatialInputFormat.supports(mappedCount, inputFormat.sampleRate) ||
            !Util.isEncodingLinearPcm(inputFormat.pcmEncoding) ||
            inputFormat.channelCount <= 0 || inputFormat.encoderDelay < 0 || inputFormat.encoderPadding < 0 ||
            outputChannels?.any { it !in 0 until inputFormat.channelCount } == true ||
            (mappedCount > 2 && outputChannels?.withIndex()?.any { it.index != it.value } == true) ||
            downstream.getFormatSupport(outputFormat(inputFormat)) != AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY) {
            throw AudioSink.ConfigurationException("Unsupported Float32 spatial input", inputFormat)
        }
        pending = Configuration(inputFormat, outputChannels?.clone()) // Float32 delegate infers its own byte capacity.
    }

    private fun clearPipeline() {
        pipeline?.reset()
        pipeline = null
        trimming = null
        timeline = null
        retainedInput = null
        retainedOutput = null
        eosQueued = false
        ended = false
    }

    private fun activate(config: Configuration, trimStart: Boolean, configureOutput: Boolean) {
        clearPipeline()
        val input = config.format
        val mapping = ChannelMappingAudioProcessor().apply { setChannelMap(config.map) }
        val trim = SpatialPcmTrimProcessor(if (trimStart) input.encoderDelay else 0, input.encoderPadding)
        trimming = trim
        val converter = if (Util.isEncodingHighResolutionPcm(input.pcmEncoding)) ToFloatPcmAudioProcessor()
            else LowResolutionFloatProcessor()
        val next = AudioProcessingPipeline(ImmutableList.of<AudioProcessor>(
            OncePerStreamAudioProcessor(mapping), OncePerStreamAudioProcessor(trim),
            OncePerStreamAudioProcessor(converter), OncePerStreamAudioProcessor(spatial),
        ))
        // Publish ownership before configuring/flushing so failed activation is
        // cleaned up as well as an ordinarily active pipeline.
        pipeline = next
        val output = next.configure(AudioProcessor.AudioFormat(input))
        check(spatial.isActive && output.encoding == C.ENCODING_PCM_FLOAT && output.channelCount == 2 &&
            output.sampleRate == input.sampleRate) { "Spatial processor cannot be bypassed or change Float32 contract" }
        next.flush()
        check(next.isOperational)
        if (configureOutput) downstream.configure(outputFormat(input), 0, null)
        active = config
        timeline = SpatialFloatTimeline(input.sampleRate)
    }

    private fun activateChecked(config: Configuration, trimStart: Boolean, configureOutput: Boolean) {
        try {
            activate(config, trimStart, configureOutput)
        } catch (failure: Exception) {
            // Retire partially configured processors, without hiding the first error.
            runCatching { clearPipeline() }.exceptionOrNull()?.let(failure::addSuppressed)
            throw AudioSink.InitializationException("Cannot configure spatial Float32", 0, config.format, false, failure)
        }
    }

    private fun pumpOutput(): Boolean {
        val current = pipeline ?: return true
        // Bound work per renderer call even when many small output buffers are ready.
        // Returning false retains the upstream input/timestamp and resumes next call.
        repeat(32) {
            var output = retainedOutput
            if (output == null) {
                output = current.getOutput()
                if (!output.hasRemaining()) return true
                check(output.remaining() % 8 == 0)
                retainedOutput = output
                retainedOutputFrames = output.remaining() / 8
                retainedOutputPts = checkNotNull(timeline).nextOutputTimeUs()
            }
            // The delegate requires the same buffer and timestamp across partial writes.
            if (!downstream.handleBuffer(output, retainedOutputPts, 1)) return false
            check(!output.hasRemaining())
            checkNotNull(timeline).acceptOutput(retainedOutputFrames)
            retainedOutput = null
        }
        return false
    }

    private fun drain(fullTail: Boolean, discardPadding: Boolean = true): Boolean {
        val current = pipeline ?: return true
        if (!pumpOutput()) return false
        if (!eosQueued) {
            setFullTail(fullTail)
            trimming?.discardPaddingAtEnd = discardPadding
            current.queueEndOfStream()
            eosQueued = true
        }
        return pumpOutput() && current.isEnded
    }

    override fun handleDiscontinuity() { discontinuity = true }

    override fun handleBuffer(buffer: ByteBuffer, presentationTimeUs: Long, encodedAccessUnitCount: Int): Boolean {
        pending?.let { config ->
            if (!drain(false)) return false
            val previous = active != null
            activateChecked(config, trimStart = true, configureOutput = true)
            if (previous) downstream.handleDiscontinuity()
            pending = null
            discontinuity = false
        }
        val config = checkNotNull(active)
        if (pipeline == null) activateChecked(config, trimStart = false, configureOutput = false)
        if (!pumpOutput()) return false
        if (retainedInput == null) {
            var clock = checkNotNull(timeline)
            if (clock.hasAnchor() && (discontinuity || clock.isDiscontinuous(presentationTimeUs))) {
                if (!drain(false, discardPadding = false)) return false
                activateChecked(config, trimStart = false, configureOutput = false)
                downstream.handleDiscontinuity()
                clock = checkNotNull(timeline)
            }
            discontinuity = false
            if (!clock.hasAnchor()) clock.start(presentationTimeUs)
            val bytesPerFrame = Util.getPcmFrameSize(config.format.pcmEncoding, config.format.channelCount)
            check(buffer.remaining() % bytesPerFrame == 0) { "Incomplete PCM frame" }
            retainedInput = buffer
            clock.acceptInput(buffer.remaining() / bytesPerFrame)
        } else {
            check(retainedInput === buffer) { "Renderer replaced a partially consumed PCM buffer" }
        }
        if (buffer.hasRemaining()) checkNotNull(pipeline).queueInput(buffer)
        if (!pumpOutput() || buffer.hasRemaining()) return false
        retainedInput = null
        return true
    }

    override fun playToEndOfStream() {
        if (ended) {
            downstream.playToEndOfStream()
            return
        }
        try {
            if (!drain(true)) return
        } catch (failure: AudioSink.InitializationException) {
            throw AudioSink.WriteException(-1, failure.format, false).apply { initCause(failure) }
        }
        ended = true
        downstream.playToEndOfStream()
    }

    override fun isEnded(): Boolean = (ended || pipeline == null && pending == null) && downstream.isEnded
    override fun hasPendingData(): Boolean = retainedOutput != null || retainedInput != null ||
        (!ended && timeline?.mayHavePendingFrames() == true) || downstream.hasPendingData()

    override fun flush() {
        // A seek discards old DSP and output, rather than playing a stale room tail.
        clearPipeline()
        discontinuity = false
        downstream.flush()
    }

    override fun reset() {
        clearPipeline()
        pending = null
        active = null
        discontinuity = false
        downstream.reset()
    }

    override fun release() {
        clearPipeline()
        pending = null
        active = null
        downstream.release()
    }
}

/** Compatibility sink still uses Media3's int16 pipeline, but encoded audio
 * must be decoded by a renderer before reaching the spatial processor. */
@OptIn(UnstableApi::class)
internal class SpatialDecodeOnlyAudioSink(private val pcm: AudioSink) : ForwardingAudioSink(pcm) {
    override fun getFormatSupport(format: Format): Int =
        if (format.sampleMimeType == MimeTypes.AUDIO_RAW) pcm.getFormatSupport(format)
        else AudioSink.SINK_FORMAT_UNSUPPORTED

    override fun supportsFormat(format: Format) = getFormatSupport(format) != AudioSink.SINK_FORMAT_UNSUPPORTED
    override fun getFormatOffloadSupport(format: Format) = AudioOffloadSupport.DEFAULT_UNSUPPORTED
    override fun setOffloadMode(offloadMode: Int) {
        // Offload is unsupported before API 29 and must remain disabled for DSP.
        if (Build.VERSION.SDK_INT >= 29) pcm.setOffloadMode(AudioSink.OFFLOAD_MODE_DISABLED)
    }
    override fun enableTunnelingV21() { throw IllegalStateException("Spatial playback does not support tunneling") }

    override fun configure(inputFormat: Format, specifiedBufferSize: Int, outputChannels: IntArray?) {
        if (inputFormat.sampleMimeType != MimeTypes.AUDIO_RAW) {
            throw AudioSink.ConfigurationException("Spatial audio requires decoded PCM", inputFormat)
        }
        pcm.configure(inputFormat, specifiedBufferSize, outputChannels)
    }
}
