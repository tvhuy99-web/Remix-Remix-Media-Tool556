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
        var ready = true
        override fun onConfigure(input: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
            check(input.encoding == C.ENCODING_PCM_FLOAT && input.channelCount == 2)
            return input
        }
        override fun queueInput(input: ByteBuffer) {
            if (!ready || !input.hasRemaining()) return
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
        val configurationHistory = mutableListOf<Format>()
        var ending = false
        var pendingBuffer: ByteBuffer? = null
        var pendingPts = 0L
        val sink: AudioSink = Proxy.newProxyInstance(
            AudioSink::class.java.classLoader, arrayOf(AudioSink::class.java),
        ) { _, method, args ->
            when (method.name) {
                "getFormatSupport" -> AudioSink.SINK_FORMAT_SUPPORTED_DIRECTLY
                "supportsFormat" -> true
                "configure" -> {
                    configured = args!![0] as Format
                    configurationHistory += checkNotNull(configured)
                    ending = false
                    null
                }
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

    @Test fun eosWaitsUntilPreviousOutputIsConsumedBeforeReusingBuffer() {
        val dsp = TestSpatial()
        val wrapped = OncePerStreamAudioProcessor(dsp)
        wrapped.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        wrapped.flush()
        wrapped.queueInput(pcm(.8f, -.8f, .6f, -.6f))
        val old = wrapped.output
        // A preceding Media3 stage can signal EOS before its successor's old
        // output has been consumed. The delegate must not reuse that storage yet.
        wrapped.queueEndOfStream()
        wrapped.queueEndOfStream()
        assertEquals(0, dsp.eosCalls)
        assertFalse(wrapped.isEnded)
        assertEquals(listOf(.4f,-.4f,.3f,-.3f), floats(old))
        assertFalse(wrapped.isEnded)
        assertEquals(1, dsp.eosCalls)
        assertEquals(listOf(.125f,-.125f), floats(wrapped.output))
        assertTrue(wrapped.isEnded)
    }

    @Test fun reusedStorageIsAcknowledgedAfterEachInputAndEos() {
        val dsp = TestSpatial()
        val wrapped = OncePerStreamAudioProcessor(dsp)
        wrapped.configure(AudioProcessor.AudioFormat(48_000, 2, C.ENCODING_PCM_FLOAT))
        wrapped.flush()
        repeat(16) { index ->
            val sample = index / 32f
            wrapped.queueInput(pcm(sample, -sample))
            assertEquals(listOf(sample * .5f, -sample * .5f), floats(wrapped.output))
            assertFalse(wrapped.output.hasRemaining())
        }
        // Signal EOS before the processor's last output is retrieved.
        wrapped.queueInput(pcm(.5f, -.5f))
        wrapped.queueEndOfStream()
        assertEquals(0, dsp.eosCalls)
        assertEquals(listOf(.25f, -.25f), floats(wrapped.output))
        assertFalse(wrapped.isEnded)
        assertEquals(listOf(.125f, -.125f), floats(wrapped.output))
        assertTrue(wrapped.isEnded)
        assertEquals(1, dsp.eosCalls)
    }

    private fun submit(sink: AudioSink, input: ByteBuffer, pts: Long) {
        var accepted = false
        repeat(64) { if (!accepted) accepted = sink.handleBuffer(input, pts, 1) }
        assertTrue("PCM did not drain within bounded retries", accepted)
        assertFalse(input.hasRemaining())
    }

    private fun finish(sink: AudioSink) {
        repeat(64) { if (!sink.isEnded) sink.playToEndOfStream() }
        assertTrue("EOS did not finish within bounded retries", sink.isEnded)
    }

    @Test fun delayedSpatialEngineRetainsInputAndDrainsAtEof() {
        val output = FakeOutput()
        val dsp = TestSpatial().apply { ready = false }
        val sink = SpatialFloatAudioSink(output.sink, dsp)
        // A converter can accept the renderer buffer before the native engine is ready.
        // EOS must not discard the intermediate Float32 frames while it is waiting.
        sink.configure(raw(C.ENCODING_PCM_16BIT), 0, null)
        submit(sink, bytes(0,64,0,192,0,32,0,224), 100_000L)
        assertTrue(sink.hasPendingData())
        assertTrue(output.samples.isEmpty())
        sink.playToEndOfStream()
        assertFalse(sink.isEnded)
        dsp.ready = true
        finish(sink)
        assertEquals(listOf(.25f, -.25f, .125f, -.125f, .125f, -.125f), output.samples)
        assertEquals(1, dsp.eosCalls)
    }

    @Test fun seekDropsOldPartialOutputAndDoesNotReplayHeldPadding() {
        val output = FakeOutput()
        val sink = SpatialFloatAudioSink(output.sink, TestSpatial())
        sink.configure(raw(C.ENCODING_PCM_FLOAT).buildUpon().setEncoderPadding(1).build(), 0, null)
        val first = pcm(.8f,.8f,.6f,.6f,.4f,.4f)
        // The fake delegate writes one stereo frame at a time; leave an in-flight write.
        assertFalse(sink.handleBuffer(first, 0L, 1))
        assertNotNull(output.pendingBuffer)
        assertEquals(listOf(.4f, .4f), output.samples)
        sink.flush()
        assertFalse(sink.hasPendingData())
        output.samples.clear()
        output.timestamps.clear()
        submit(sink, pcm(.2f,-.2f,.9f,.9f), 5_000_000L)
        finish(sink)
        assertEquals(listOf(.1f,-.1f,.125f,-.125f), output.samples)
        assertEquals(listOf(5_000_000L, 5_000_020L), output.timestamps)
    }

    @Test fun reconfigurationDrainsOldFormatBeforeNewFormatAndUsesNewClock() {
        val output = FakeOutput()
        val drainPolicies = mutableListOf<Boolean>()
        val sink = SpatialFloatAudioSink(output.sink, TestSpatial()) { drainPolicies += it }
        sink.configure(raw(C.ENCODING_PCM_16BIT), 0, null)
        submit(sink, bytes(0,64,0,192), 0L)
        sink.configure(raw(C.ENCODING_PCM_FLOAT).buildUpon().setSampleRate(44_100).build(), 0, null)
        submit(sink, pcm(.2f,-.2f), 1_000_000L)
        finish(sink)
        assertEquals(listOf(48_000, 44_100), output.configurationHistory.map { it.sampleRate })
        assertEquals(listOf(.25f,-.25f,.125f,-.125f,.1f,-.1f,.125f,-.125f), output.samples)
        assertEquals(listOf(0L,20L,1_000_000L,1_000_022L), output.timestamps)
        assertEquals(listOf(false, true), drainPolicies)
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
