package com.aistudio.mediatool.core.spatial

import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.audio.AudioSink
import org.junit.Assert.*
import org.junit.Test
import java.lang.reflect.Proxy
import java.nio.ByteBuffer
import java.nio.ByteOrder

@OptIn(UnstableApi::class)
class SpatialFloatPreviewTest {
    private fun bytes(vararg samples: Int): ByteBuffer =
        ByteBuffer.allocateDirect(samples.size).order(ByteOrder.nativeOrder()).apply {
            samples.forEach { put(it.toByte()) }
            flip()
        }

    private fun pcm(vararg samples: Float): ByteBuffer =
        ByteBuffer.allocateDirect(samples.size * 4).order(ByteOrder.nativeOrder()).apply {
            samples.forEach { putFloat(it) }
            flip()
        }

    private fun floats(buffer: ByteBuffer) = List(buffer.remaining() / 4) { buffer.float }

    @Test fun signedPcmConversionRetainsEveryLowBit() {
        val processor = LowResolutionFloatProcessor()
        processor.configure(AudioProcessor.AudioFormat(48_000, 1, C.ENCODING_PCM_16BIT))
        processor.flush()
        processor.queueInput(bytes(0, 128, 1, 0, 255, 127))
        assertEquals(listOf(-1f, 1f / 32768f, 32767f / 32768f), floats(processor.output))
        processor.configure(AudioProcessor.AudioFormat(48_000, 1, C.ENCODING_PCM_16BIT_BIG_ENDIAN))
        processor.flush()
        processor.queueInput(bytes(128, 0, 0, 1, 127, 255))
        assertEquals(listOf(-1f, 1f / 32768f, 32767f / 32768f), floats(processor.output))
        processor.configure(AudioProcessor.AudioFormat(48_000, 1, C.ENCODING_PCM_8BIT))
        processor.flush()
        processor.queueInput(bytes(0, 128, 255))
        assertEquals(listOf(-1f, 0f, 127f / 128f), floats(processor.output))
    }

    @Test fun trimDropsPaddingButNotInteriorDiscontinuity() {
        for (discard in listOf(true, false)) {
            val t = SpatialPcmTrimProcessor(1, 2)
            t.configure(AudioProcessor.AudioFormat(48_000, 1, C.ENCODING_PCM_FLOAT))
            t.flush()
            t.queueInput(pcm(99f, 1f))
            assertTrue(floats(t.output).isEmpty())
            t.queueInput(pcm(2f, 3f, 4f))
            assertEquals(listOf(1f, 2f), floats(t.output))
            t.discardPaddingAtEnd = discard
            t.queueEndOfStream()
            assertEquals(if (discard) emptyList<Float>() else listOf(3f, 4f), floats(t.output))
            assertTrue(t.isEnded)
        }
    }

    @Test fun timestampCounterDoesNotAccumulatePerBufferRounding() {
        val timeline = SpatialFloatTimeline(44_100)
        timeline.start(2_000_000)
        repeat(44100) { timeline.acceptInput(1); timeline.acceptOutput(1) }
        assertEquals(3_000_000L, timeline.nextOutputTimeUs())
        assertFalse(timeline.isDiscontinuous(3_000_000))
        assertTrue(timeline.isDiscontinuous(3_300_001))
        assertFalse(timeline.mayHavePendingFrames())
    }

    private class TestSpatial : BaseAudioProcessor() {
        var eosCalls = 0
            private set
        override fun onConfigure(input: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
            check(input.encoding == C.ENCODING_PCM_FLOAT && input.channelCount == 2)
            return input
        }
        override fun queueInput(input: ByteBuffer) {
            val output = replaceOutputBuffer(input.remaining())
            while (input.hasRemaining()) output.putFloat(input.float * 0.5f)
            output.flip()
        }
        override fun onQueueEndOfStream() {
            eosCalls++
            check(eosCalls == 1) { "EOS repeated before flush" }
            replaceOutputBuffer(8).putFloat(.125f).putFloat(-.125f).flip()
        }
        override fun onFlush() { eosCalls = 0 }
        override fun onReset() { eosCalls = 0 }
    }

    private class FakeOutput {
        val samples = mutableListOf<Float>()
        val timestamps = mutableListOf<Long>()
        var configured: Format? = null
        var ending = false
        var pendingBuffer: ByteBuffer? = null
        var pendingPts = 0L
        val sink: AudioSink = Proxy.newProxyInstance(
            AudioSink::class.java.classLoader, arrayOf(AudioSink::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getFormatSupport" -> AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
                "supportsFormat" -> true
                "configure" -> { configured = args!![0] as Format; null }
                "handleBuffer" -> {
                    val b = args!![0] as ByteBuffer
                    val pts = args[1] as Long
                    if (pendingBuffer != null) {
                        assertSame(pendingBuffer, b)
                        assertEquals(pendingPts, pts)
                    } else timestamps += pts
                    check(samples.size + minOf(b.remaining() / 4, 2) <= 8192) { "Unexpected unbounded output" }
                    repeat(minOf(b.remaining() / 4, 2)) { samples += b.float }
                    pendingBuffer = if (b.hasRemaining()) b else null
                    pendingPts = pts
                    !b.hasRemaining()
                }
                "playToEndOfStream" -> { ending = true; null }
                "isEnded" -> ending
                "hasPendingData" -> pendingBuffer != null
                "flush", "reset" -> { ending = false; pendingBuffer = null; null }
                else -> when (method.returnType) {
                    Boolean::class.javaPrimitiveType -> false
                    Int::class.javaPrimitiveType -> 0
                    Long::class.javaPrimitiveType -> 0L
                    else -> null
                }
            }
        } as AudioSink
    }

    private fun raw(encoding: Int) = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_RAW)
        .setSampleRate(48_000).setChannelCount(2).setPcmEncoding(encoding).build()

    @Test fun floatSinkProcessesHighResolutionPcmAndRetainsPartialWritesAndTail() {
        val output = FakeOutput()
        val dsp = TestSpatial()
        val sink = SpatialFloatAudioSink(output.sink, dsp)
        val sourceFormat = raw(C.ENCODING_PCM_24BIT).buildUpon().setEncoderDelay(1).setEncoderPadding(1).build()
        sink.configure(sourceFormat, 0, null)
        // Four stereo 24-bit frames: discard start/end; two tiny samples below int16 LSB survive.
        val input = bytes(0,0,0,0,0,0, 1,0,0,255,255,255, 2,0,0,254,255,255, 0,0,0,0,0,0)
        var accepted = false
        repeat(16) { if (!accepted) accepted = sink.handleBuffer(input, 1_000_000L, 1) }
        assertTrue(accepted)
        assertEquals(C.ENCODING_PCM_FLOAT, output.configured!!.pcmEncoding)
        assertEquals(0, output.configured!!.encoderDelay)
        assertEquals(0, output.configured!!.encoderPadding)
        repeat(16) { if (!sink.isEnded) sink.playToEndOfStream() }
        assertTrue(sink.isEnded)
        assertEquals(1, dsp.eosCalls)
        repeat(3) { sink.playToEndOfStream() }
        assertEquals(1, dsp.eosCalls)
        assertEquals(6, output.samples.size)
        assertEquals(.5f / 8388608f, output.samples[0], 1e-10f)
        assertEquals(-.5f / 8388608f, output.samples[1], 1e-10f)
        assertEquals(1f / 8388608f, output.samples[2], 1e-10f)
        assertEquals(-1f / 8388608f, output.samples[3], 1e-10f)
        assertEquals(listOf(.125f, -.125f), output.samples.takeLast(2))
        assertEquals(listOf(1_000_000L, 1_000_041L), output.timestamps)
    }

    @Test fun eosWrapperDoesNotReplaceUnconsumedTailAndAllowsNewStreamAfterFlush() {
        val dsp = TestSpatial()
        val wrapped = OncePerStreamAudioProcessor(dsp)
        wrapped.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        wrapped.flush()
        wrapped.queueEndOfStream()
        val heldTail = wrapped.output
        wrapped.queueEndOfStream()
        assertEquals(1, dsp.eosCalls)
        assertEquals(listOf(.125f, -.125f), floats(heldTail))
        assertFalse(wrapped.output.hasRemaining())
        wrapped.flush()
        wrapped.queueEndOfStream()
        wrapped.queueEndOfStream()
        assertEquals(1, dsp.eosCalls)
        assertEquals(listOf(.125f, -.125f), floats(wrapped.output))
    }

    @Test fun bothSinksRejectEncodedPassthrough() {
        val encoded = Format.Builder().setSampleMimeType(MimeTypes.AUDIO_AC3)
            .setSampleRate(48_000).setChannelCount(6).build()
        val out = FakeOutput()
        val sinks = listOf(SpatialFloatAudioSink(out.sink, TestSpatial()), SpatialDecodeOnlyAudioSink(out.sink))
        sinks.forEach {
            assertFalse(it.supportsFormat(encoded))
            assertEquals(AudioSink.SINK_FORMAT_UNSUPPORTED, it.getFormatSupport(encoded))
            assertTrue(runCatching { it.configure(encoded, 0, null) }.isFailure)
        }
    }
}
