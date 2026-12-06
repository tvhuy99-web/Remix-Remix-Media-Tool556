package com.aistudio.mediatool

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aistudio.mediatool.core.spatial.*
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.abs
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlinx.coroutines.runBlocking

/**
 * Real ARM SDK regression checks at the Float32 PCM boundary.
 * No device speakers, recorded audio, subjective score or codec normalization.
 */
@RunWith(AndroidJUnit4::class)
class SpatialQualityRegressionTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun report(message: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("spatial_quality", message) })
    }
    private val rate = 48_000
    private val block = 512
    private val cfg = SoundstageConfig(customSofaPath = HrtfSelection.STEAM_DEFAULT,
        roomWet = 0f, preserveBass = false, motionMode = SoundstageMotionMode.STATIC)
    private val frames = 8 * block + 173

    private fun work(action: (File) -> Unit) {
        val dir = File(context.cacheDir, "quality-" + UUID.randomUUID()).apply { check(mkdirs()) }
        try { action(dir) } finally { dir.deleteRecursively() }
    }

    private fun write(file: File, pcm: FloatArray): File {
        val data = ByteBuffer.allocate(pcm.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in pcm) data.putFloat(sample)
        file.writeBytes(data.array())
        return file
    }

    private fun read(file: File): FloatArray {
        require(file.length() in 8..16_000_000 && file.length() % 8L == 0L)
        val data = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(data.remaining() / 4) { data.float }
    }

    private fun fixture(seed: Int): FloatArray {
        val random = Random(seed)
        return FloatArray(frames * 2) { (random.nextFloat() - .5f) * .08f }
    }

    /** Process the same exact blocks as the file path, including the padded last block. */
    private fun realtime(inputs: List<FloatArray>, latency: Int, render: (FloatArray, FloatArray) -> Unit): FloatArray {
        require(inputs.all { it.size == frames * 2 })
        val out = FloatArray(((frames + latency + block - 1) / block) * block * 2)
        val input = FloatArray(inputs.size * block * 2)
        val next = FloatArray(block * 2)
        for (pos in 0 until out.size / 2 step block) {
            input.fill(0f)
            val count = minOf(block, (frames - pos).coerceAtLeast(0))
            if (count > 0) inputs.forEachIndexed { index, pcm ->
                pcm.copyInto(input, index * block * 2, pos * 2, (pos + count) * 2)
            }
            next.fill(Float.NaN)
            render(input, next)
            assertTrue(next.all { it.isFinite() })
            next.copyInto(out, pos * 2)
        }
        return out.copyOfRange(latency * 2, (latency + frames) * 2)
    }

    private fun assertDryParity(label: String, live: FloatArray, offline: FloatArray, expectedFrames: Int = frames) {
        assertEquals("Expected export frame count", expectedFrames * 2, offline.size)
        assertEquals("Expected preview frame count", offline.size, live.size)
        val a = SpatialQualityMetrics.measure(live)
        val b = SpatialQualityMetrics.measure(offline)
        assertTrue("$label has no signal", a.energy > 1e-8 && b.energy > 1e-8)
        assertTrue("$label unexpectedly clips", a.peak < .5 && b.peak < .5)
        val d = SpatialQualityMetrics.compare(live, offline)
        report("$label: $d")
        // Under low-level dry static conditions the two limiter modes should
        // remain at unity. These are regression gates, not listening thresholds.
        assertTrue("$label waveform mismatch: $d", d.relativeRmsError <= .02)
        assertTrue("$label gain mismatch: $d", abs(d.levelDeltaDb) <= .15)
        assertTrue("$label stereo balance mismatch: $d", abs(d.ildDeltaDb) <= .15)
        assertTrue("$label correlation mismatch: $d", d.correlation >= .999)
    }

    @Test fun fullMixRawRealtimeMatchesStaticExport() = work { dir ->
        val samples = fixture(1)
        val live = RealtimeSpatialBridge.createSession(rate, block, sofaPath = cfg.customSofaPath).use { session ->
            assertTrue(session.isSofaLoaded())
            session.updateParams(cfg)
            session.reset()
            realtime(listOf(samples), session.latencyFrames()) { input, output ->
                session.processInterleaved(input, output, block)
            }
        }
        val out = File(dir, "mix.f32")
        RealtimeSpatialBridge.renderFile(write(File(dir, "input.f32"), samples), out, cfg, flushTail = false)
        assertDryParity("full_mix", live, read(out))
    }

    @Test fun layerAndSpeakerRawRealtimeMatchStaticExport() = work { dir ->
        val inputs = listOf(fixture(2), fixture(3))
        val files = inputs.mapIndexed { index, pcm -> write(File(dir, "input-$index.f32"), pcm) }
        val layers = listOf(SoundstageLayer.VOCALS, SoundstageLayer.MUSIC)
        for (mode in listOf(SoundstageMode.MULTI_LAYER, SoundstageMode.MULTI_SPEAKER)) {
            val config = cfg.copy(mode = mode)
            val poses = if (mode == SoundstageMode.MULTI_LAYER) layers.map { config.poseFor(it) }
                else listOf(LayerSpatialPose(azimuthDeg = -70f), LayerSpatialPose(azimuthDeg = 65f, elevationDeg = 25f))
            val live = RealtimeSpatialBridge.createMultiSession(rate, 2, block, config.customSofaPath).use { session ->
                assertTrue(session.isSofaLoaded())
                session.updateGlobal(config)
                poses.forEachIndexed { index, pose -> session.updateObject(index, pose) }
                session.reset()
                realtime(inputs, session.latencyFrames()) { input, output ->
                    session.processMultiInterleaved(input, output, block)
                }
            }
            val out = File(dir, "${mode.name}.f32")
            if (mode == SoundstageMode.MULTI_LAYER)
                RealtimeSpatialBridge.renderMultiFiles(files, layers, out, config, flushTail = false)
            else RealtimeSpatialBridge.renderCustomObjects(files, poses, out, config, flushTail = false)
            assertDryParity(mode.name, live, read(out))
        }
    }

    @Test fun lastNonBlockAlignedSampleSurvivesAudioExport() = work { dir ->
        val input = FloatArray(frames * 2).apply { this[size-2] = .1f; this[size-1] = .1f }
        val file = write(File(dir, "last.f32"), input)
        val single = File(dir, "single.f32")
        RealtimeSpatialBridge.renderFile(file, single, cfg, flushTail = true)
        val multi = File(dir, "multi.f32")
        RealtimeSpatialBridge.renderCustomObjects(listOf(file), listOf(LayerSpatialPose()), multi, cfg, flushTail = true)
        for (out in listOf(single, multi)) {
            val pcm = read(out)
            assertTrue(pcm.size / 2 >= frames)
            val whole = SpatialQualityMetrics.measure(pcm)
            val late = SpatialQualityMetrics.measure(pcm, frames - 1)
            assertTrue("EOF energy missing in ${out.name}", late.energy > 1e-10)
            assertTrue("EOF response clipped", whole.peak <= 1.000001)
            report("${out.name}: frames=${whole.frames}, eofEnergy=${late.energy}")
        }
    }

    @Test fun brirIsIndependentOfPersonalHrtfAndInvalidBrirFailsClosed() = work { dir ->
        val config = cfg.copy(mode = SoundstageMode.BRIR_ROOM, brirPreset = BundledBrirPreset.KU100_STUDIO)
        val brir = checkNotNull(BrirAssetStore.resolveBrirPath(context, config))
        RealtimeSpatialBridge.createSession(rate, block, brir, cfg.customSofaPath).use {
            assertTrue(it.isBrirLoaded())
            assertFalse(it.isSofaLoaded())
        }
        val input = write(File(dir, "input.f32"), fixture(4))
        val a = File(dir, "brir-reference.f32")
        val b = File(dir, "brir-profile.f32")
        RealtimeSpatialBridge.renderFile(input, a, config.copy(customSofaPath = null), brirPath = brir)
        RealtimeSpatialBridge.renderFile(input, b, config, brirPath = brir)
        val diff = SpatialQualityMetrics.compare(read(a), read(b))
        assertTrue("BRIR altered by profile: $diff", diff.relativeRmsError <= 1e-5)
        val bad = File(dir, "bad.wav").apply { writeText("not a BRIR") }
        assertTrue(runCatching { RealtimeSpatialBridge.createSession(rate, block, bad.path, cfg.customSofaPath).close() }.isFailure)
        assertTrue(runCatching { RealtimeSpatialBridge.renderFile(input, File(dir, "bad.f32"), config, brirPath = bad.path) }.isFailure)
        assertTrue(runCatching { RealtimeSpatialBridge.renderFile(input, File(dir, "missing.f32"), config) }.isFailure)
    }

    @Test fun fullBrirRetainsLateMeasuredReflectionsInPreviewAndExport() = work { dir ->
        val irFrames = rate * 6 + 17
        val late = rate * 5 + 73
        val dataBytes = irFrames * 4 * 4
        val wav = ByteBuffer.allocate(44 + dataBytes).order(ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".toByteArray()).putInt(36 + dataBytes).put("WAVE".toByteArray())
        wav.put("fmt ".toByteArray()).putInt(16).putShort(3.toShort()).putShort(4.toShort())
        wav.putInt(rate).putInt(rate * 16).putShort(16.toShort()).putShort(32.toShort())
        wav.put("data".toByteArray()).putInt(dataBytes)
        // True stereo LL, LR, RL, RR, with a late isolated echo and an echo
        // at the final measured sample (the old 4-second limiter lost both).
        for (i in 0 until irFrames) {
            val sample = when (i) { 0 -> .5f; late -> .2f; irFrames - 1 -> .1f; else -> 0f }
            wav.putFloat(sample).putFloat(0f).putFloat(0f).putFloat(sample)
        }
        val ir = File(dir, "long-brir.wav").apply { writeBytes(wav.array()) }
        val config = cfg.copy(mode = SoundstageMode.BRIR_ROOM, customSofaPath = null,
            brirWet = 1f, preserveBass = false, brirSurroundUpmix = false)
        val sourceFrames = block + 13
        val impulseFrame = sourceFrames - 1
        val input = FloatArray(sourceFrames * 2).apply {
            this[impulseFrame * 2] = .1f
            this[impulseFrame * 2 + 1] = .1f
        }
        val pcm = write(File(dir, "impulse.f32"), input)
        val out = File(dir, "long-brir.f32")
        RealtimeSpatialBridge.renderFile(pcm, out, config, brirPath = ir.path, flushTail = true)
        val offline = read(out)
        assertTrue(offline.size / 2 >= sourceFrames + irFrames - 1)
        fun peakAt(samples: FloatArray, frame: Int): Float =
            (maxOf(0, frame - 2)..minOf(samples.size / 2 - 1, frame + 2))
                .maxOf { abs(samples[it * 2]) }
        assertTrue("Late measured reflection was lost", peakAt(offline, impulseFrame + late) > .01f)
        assertTrue("Last measured reflection was lost", peakAt(offline, impulseFrame + irFrames - 1) > .005f)
        RealtimeSpatialBridge.createSession(rate, block, ir.path).use { session ->
            session.updateParams(config)
            session.reset()
            assertTrue(session.drainFrames() >= irFrames)
            val latency = session.latencyFrames()
            val liveFrames = ((offline.size / 2 + latency + block - 1) / block) * block
            val live = FloatArray(liveFrames * 2)
            val inBlock = FloatArray(block * 2)
            val outBlock = FloatArray(block * 2)
            for (pos in 0 until liveFrames step block) {
                inBlock.fill(0f)
                val count = minOf(block, (sourceFrames - pos).coerceAtLeast(0))
                if (count > 0) input.copyInto(inBlock, 0, pos * 2, (pos + count) * 2)
                session.processInterleaved(inBlock, outBlock, block)
                outBlock.copyInto(live, pos * 2)
            }
            val aligned = live.copyOfRange(latency * 2, latency * 2 + offline.size)
            assertTrue(peakAt(aligned, impulseFrame + late) > .01f)
            assertTrue(peakAt(aligned, impulseFrame + irFrames - 1) > .005f)
            assertDryParity("full-length BRIR", aligned, offline, offline.size / 2)
        }
    }

    @Test fun replacementStemDecodeFailureKeepsPublishedPcmAndPlayhead() = work { dir ->
        runBlocking {
            fun wavFile(name: String, frameCount: Int): File {
                val bytes = frameCount * 4
                val wav = ByteBuffer.allocate(44 + bytes).order(ByteOrder.LITTLE_ENDIAN)
                wav.put("RIFF".toByteArray()).putInt(36 + bytes).put("WAVE".toByteArray())
                wav.put("fmt ".toByteArray()).putInt(16).putShort(1.toShort()).putShort(2.toShort())
                wav.putInt(rate).putInt(rate * 4).putShort(4.toShort()).putShort(16.toShort())
                wav.put("data".toByteArray()).putInt(bytes)
                repeat(frameCount) { wav.putShort(1000.toShort()).putShort((-1000).toShort()) }
                return File(dir, name).apply { writeBytes(wav.array()) }
            }
            val oldVocal = wavFile("vocal.wav", rate / 10)
            val oldMusic = wavFile("music.wav", rate / 5)
            val player = MultiLayerAudioPlayer(context)
            try {
                assertTrue(player.loadStems(listOf(SoundstageLayer.VOCALS to oldVocal, SoundstageLayer.MUSIC to oldMusic)))
                val old = player.currentTracks()
                val contents = old.map { it.pcmFile.readBytes() }
                val duration = player.durationMs.value
                assertEquals(200L, duration)
                player.seekTo(60)
                val corrupt = File(dir, "bad.wav").apply { writeText("not a wave") }
                assertFalse(player.loadStems(listOf(SoundstageLayer.VOCALS to oldMusic, SoundstageLayer.MUSIC to corrupt)))
                assertSame(old, player.currentTracks())
                assertEquals(duration, player.durationMs.value)
                assertEquals(60L, player.positionMs.value)
                old.forEachIndexed { i, track -> assertArrayEquals(contents[i], track.pcmFile.readBytes()) }
                // Replace successfully after failure; old PCM is retired only now.
                assertTrue(player.loadStems(listOf(SoundstageLayer.VOCALS to oldMusic, SoundstageLayer.MUSIC to oldVocal)))
                assertNotSame(old, player.currentTracks())
                assertTrue(old.none { it.pcmFile.exists() })
            } finally { player.releaseAndAwait() }
        }
    }

    @Test fun preCancelledNativeRenderNeverWritesPartialOutputAndNextJobWorks() = work { dir ->
        val pcm = write(File(dir, "input.f32"), fixture(13))
        val out = File(dir, "cancelled.f32")
        RealtimeSpatialBridge.prepareRenderCancellation()
        RealtimeSpatialBridge.cancelActiveRender()
        assertTrue(runCatching {
            RealtimeSpatialBridge.renderFile(pcm, out, cfg, resetCancellation = false)
        }.isFailure)
        assertFalse(out.exists())
        RealtimeSpatialBridge.renderFile(pcm, out, cfg, flushTail = false)
        assertEquals(frames * 8L, out.length())
    }

    @Test fun hybridFrontArrivalAndPreviewExportRemainAlignedWithBassAndReverb() = work { dir ->
        val samples = FloatArray(frames * 2).apply { this[0] = .1f; this[1] = .1f }
        val pcm = write(File(dir, "phase-impulse.f32"), samples)
        fun peakIndex(samples: FloatArray): Int = (0 until samples.size / 2).maxByOrNull {
            maxOf(abs(samples[it * 2]), abs(samples[it * 2 + 1]))
        } ?: error("No PCM")
        val front = cfg.copy(widthPercent = 0f, distanceM = 1f, azimuthDeg = 0f, elevationDeg = 0f,
            roomPreset = AcousticRoomPreset.OFF, roomWet = 0f)
        for (sr in listOf(44_100, 48_000, 96_000)) {
            val dry = File(dir, "dry-$sr.f32")
            val hrtf = File(dir, "hrtf-$sr.f32")
            RealtimeSpatialBridge.renderFile(pcm, dry, front.copy(enabled = false), sampleRate = sr, flushTail = true)
            RealtimeSpatialBridge.renderFile(pcm, hrtf, front, sampleRate = sr, flushTail = true)
            val dryPeak = peakIndex(read(dry))
            val hrtfPeak = peakIndex(read(hrtf))
            // Peak-reference alignment is not a broadband phase identity.
            assertTrue("Front peak mismatch at $sr Hz: dry=$dryPeak hrtf=$hrtfPeak", abs(dryPeak - hrtfPeak) <= 4)
            val wetCfg = front.copy(preserveBass = true, roomPreset = AcousticRoomPreset.STUDIO, roomWet = .3f)
            RealtimeSpatialBridge.createSession(sr, block, sofaPath = wetCfg.customSofaPath).use { session ->
                session.updateParams(wetCfg)
                session.reset()
                val live = realtime(listOf(samples), session.latencyFrames()) { input, output ->
                    session.processInterleaved(input, output, block)
                }
                val wet = File(dir, "wet-$sr.f32")
                RealtimeSpatialBridge.renderFile(pcm, wet, wetCfg, sampleRate = sr, flushTail = false)
                assertDryParity("hybrid bass/reverb $sr", live, read(wet))
            }
        }
    }

    @Test fun invalidSourcesAndMissingRoomNeverProduceSubstitutedAudio() = work { dir ->
        val missingRoom = cfg.copy(mode = SoundstageMode.BRIR_ROOM,
            selectedBrirRoomId = "missing-" + UUID.randomUUID(), brirPreset = BundledBrirPreset.KU100_STUDIO)
        assertNull(BrirAssetStore.resolveBrirPath(context, missingRoom))
        assertNull(BrirAssetStore.resolveBrirPath(context, missingRoom.copy(selectedBrirRoomId = null,
            brirPreset = BundledBrirPreset.CUSTOM, customBrirPath = File(dir, "missing.wav").path)))
        val good = write(File(dir, "good.f32"), fixture(9))
        val corrupt = File(dir, "truncated.f32").apply { writeBytes(ByteArray(9)) }
        val nan = write(File(dir, "nan.f32"), fixture(10).apply { this[512] = Float.NaN })
        for (bad in listOf(corrupt, nan)) {
            val single = File(dir, "bad-single.f32")
            val multi = File(dir, "bad-multi.f32")
            assertTrue(runCatching { RealtimeSpatialBridge.renderFile(bad, single, cfg) }.isFailure)
            assertFalse(single.exists())
            assertTrue(runCatching {
                RealtimeSpatialBridge.renderCustomObjects(listOf(good, bad),
                    listOf(LayerSpatialPose(), LayerSpatialPose()), multi, cfg)
            }.isFailure)
            assertFalse(multi.exists())
        }
    }

    @Test fun dryRearProductionRetainsCalibratedHrtfSpectrum() = work { dir ->
        val spec = HrtfTrialSpec(HrtfDirection.standard[4], HrtfStimulus.BROADBAND, 37)
        val mono = HrtfTrialSignals.generate(spec.stimulus, spec.seed)
        val source = FloatArray(mono.size * 2) { mono[it / 2] }
        val expectedRaw = HrtfTrialNative.renderBatch(null, listOf(spec)).single()
        val output = File(dir, "rear.f32")
        val config = cfg.copy(widthPercent = 0f, azimuthDeg = 180f, elevationDeg = 0f,
            distanceM = 1f, roomWet = 0f, preserveBass = false)
        RealtimeSpatialBridge.renderFile(write(File(dir, "rear-input.f32"), source), output, config, flushTail = true)
        val actual = read(output)
        // Two coincident sources at reference distance, fixed documented gain
        // 0.78 per source. Export removes only limiter latency, not HRIR delay.
        val length = maxOf(actual.size, expectedRaw.size)
        val expected = FloatArray(length) { i -> if (i < expectedRaw.size) expectedRaw[i] * 1.56f else 0f }
        val diff = SpatialQualityMetrics.compare(expected, actual.copyOf(length))
        report("rear_hrtf_preservation=$diff")
        assertTrue("Rear spectrum differs from the calibrated HRTF: $diff", diff.relativeRmsError <= .02)
        assertTrue(abs(diff.ildDeltaDb) <= .15)
    }

    @Test fun fullBandBrirMatchesAnalyticConvolutionAcrossFrequencyAndRates() = work { dir ->
        val frequencies = listOf(40, 80, 120, 200, 1000, 4000, 10000)
        val normalization = 1.0 / kotlin.math.sqrt(.5*.5 + .25*.25)
        val fullBand = cfg.copy(mode = SoundstageMode.BRIR_ROOM, customSofaPath = null,
            brirWet = 1f, preserveBass = true, brirPreserveBass = false, brirSurroundUpmix = false)
        for (sr in listOf(44100,48000,96000)) {
            val delay = sr / 1000
            val irFrames = delay+1
            val bytes = irFrames*16
            val wav = ByteBuffer.allocate(44+bytes).order(ByteOrder.LITTLE_ENDIAN)
            wav.put("RIFF".toByteArray()).putInt(36+bytes).put("WAVE".toByteArray())
            wav.put("fmt ".toByteArray()).putInt(16).putShort(3.toShort()).putShort(4.toShort())
            wav.putInt(sr).putInt(sr*16).putShort(16.toShort()).putShort(32.toShort())
            wav.put("data".toByteArray()).putInt(bytes)
            repeat(irFrames) { i ->
                val tap = if (i == 0) .5f else if (i == delay) -.25f else 0f
                wav.putFloat(tap).putFloat(0f).putFloat(0f).putFloat(tap)
            }
            val ir = File(dir,"analytic-$sr.wav").apply { writeBytes(wav.array()) }
            val input = FloatArray(frames*2) { i ->
                val t = (i/2).toDouble()/sr
                (frequencies.sumOf { hz -> .012*kotlin.math.sin(2*kotlin.math.PI*hz*t + (i%2)*.4) }).toFloat()
            }
            val expected = FloatArray(input.size) { i ->
                (normalization*(.5*input[i] - .25*(if (i >= delay*2) input[i-delay*2] else 0f))).toFloat()
            }
            val source = write(File(dir,"multitone-$sr.f32"),input)
            val offline = File(dir,"fullband-$sr.f32")
            RealtimeSpatialBridge.renderFile(source,offline,fullBand,brirPath=ir.path,sampleRate=sr,flushTail=false)
            val actual = read(offline)
            val diff = SpatialQualityMetrics.compare(expected,actual)
            report("BRIR analytic phase/frequency sr=$sr diff=$diff")
            assertTrue("Measured full-band transfer altered at $sr: $diff",diff.relativeRmsError <= .02)
            RealtimeSpatialBridge.createSession(sr,block,ir.path).use { session ->
                session.updateParams(fullBand); session.reset()
                val live = realtime(listOf(input),session.latencyFrames()) { x,y -> session.processInterleaved(x,y,block) }
                assertDryParity("analytic full-band BRIR $sr",live,actual)
            }
            val bass = File(dir,"preserved-bass-$sr.f32")
            RealtimeSpatialBridge.renderFile(source,bass,fullBand.copy(brirPreserveBass=true),brirPath=ir.path,sampleRate=sr,flushTail=false)
            val alternative = SpatialQualityMetrics.compare(actual,read(bass))
            assertTrue("BRIR bass choice had no audible transfer difference",alternative.relativeRmsError > .05)
        }
    }

    @Test fun sixSourceMixIsLinearBelowLimiterAndRetainsSignedPhase() = work { dir ->
        val config = cfg.copy(mode=SoundstageMode.MULTI_SPEAKER,preserveBass=true,roomPreset=AcousticRoomPreset.OFF)
        val poses = List(6) { i -> LayerSpatialPose(azimuthDeg=-150f+i*60f,
            widthPercent=35f,elevationDeg=if(i%2==0) 15f else -10f,distanceM=1.5f) }
        val inputs = List(6) { s -> FloatArray(frames*2) { i ->
            val t=(i/2).toDouble()/rate
            (.012*kotlin.math.sin(2*kotlin.math.PI*(80+s*40)*t) +
             .009*kotlin.math.sin(2*kotlin.math.PI*(733+s*257)*t+(i%2)*.6)).toFloat()
        } }
        val files=inputs.mapIndexed { i,pcm -> write(File(dir,"source-$i.f32"),pcm) }
        val silence=write(File(dir,"silence.f32"),FloatArray(frames*2))
        fun render(selected: List<File>, chosen: List<LayerSpatialPose>, name:String): FloatArray {
            val file=File(dir,name+".f32")
            RealtimeSpatialBridge.renderCustomObjects(selected,chosen,file,config,flushTail=false)
            return read(file)
        }
        val combined=render(files,poses,"combined")
        val expected=FloatArray(combined.size)
        for(s in inputs.indices) {
            val solo=render(files.indices.map { if(it==s) files[it] else silence },poses,"isolated-$s")
            for(i in solo.indices) expected[i]+=solo[i]
        }
        val diff=SpatialQualityMetrics.compare(expected,combined)
        report("six-source superposition=$diff")
        assertTrue("Unexpected phase or gain change in mix: $diff",diff.relativeRmsError<=.02)
        val inverse=write(File(dir,"opposite.f32"),FloatArray(inputs[0].size){-inputs[0][it]})
        val cancelled=render(listOf(files[0],inverse),listOf(poses[0],poses[0]),"opposite-phase")
        assertTrue("Opposite-polarity coincident sources failed cancellation",
            SpatialQualityMetrics.measure(cancelled).energy < 1e-5*SpatialQualityMetrics.measure(combined).energy)
    }

    @Test fun sixSourceOverloadHasIdenticalNativeHeadroomAndStereoLink() = work { dir ->
        val config=cfg.copy(mode=SoundstageMode.MULTI_SPEAKER,enabled=false)
        val poses=List(6){LayerSpatialPose()}
        val signal=FloatArray(frames*2) { i ->
            val x=.65*kotlin.math.sin(2*kotlin.math.PI*997*(i/2)/rate)
            (if(i%2==0)x else x*.5).toFloat()
        }
        val source=write(File(dir,"overload.f32"),signal)
        val file=File(dir,"limited.f32")
        RealtimeSpatialBridge.renderCustomObjects(List(6){source},poses,file,config,flushTail=false)
        val offline=read(file)
        RealtimeSpatialBridge.createMultiSession(rate,6,block,config.customSofaPath).use { session ->
            session.updateGlobal(config)
            poses.forEachIndexed { i,p -> session.updateObject(i,p) }
            session.reset()
            val live=realtime(List(6){signal},session.latencyFrames()) { x,y -> session.processMultiInterleaved(x,y,block) }
            val peak=SpatialQualityMetrics.measure(live).peak
            assertTrue("Limiter must activate and respect shared ceiling: $peak",peak in .70..0.84141)
            assertTrue(SpatialQualityMetrics.measure(offline).peak<=.84141)
            val diff=SpatialQualityMetrics.compare(live,offline)
            report("six-source overload peak=$peak parity=$diff")
            assertTrue(diff.relativeRmsError<=.02)
            assertTrue(abs(SpatialQualityMetrics.measure(live).ildDb-6.0206)<.02)
        }
    }

    @Test fun everyCalibrationDirectionProducesFiniteBinauralSignal() {
        val specs = HrtfDirection.standard.map { HrtfTrialSpec(it, HrtfStimulus.BROADBAND, 89) }
        val raw = specs.chunked(HrtfTrialSignals.MAX_BATCH).flatMap { HrtfTrialNative.renderBatch(null, it) }
        assertEquals(14, raw.size)
        val matched = HrtfTrialSignals.matchLevels(raw)
        matched.forEachIndexed { index, pcm ->
            val signal = SpatialQualityMetrics.measure(pcm)
            assertTrue(signal.leftEnergy > 1e-10 && signal.rightEnergy > 1e-10)
            assertTrue(signal.peak <= HrtfTrialSignals.peakLimit + 1e-6)
            report("direction=${specs[index].direction.label}, ildDb=${signal.ildDb}, lag=${SpatialQualityMetrics.interauralLag(pcm, 64)}")
        }
        val left = SpatialQualityMetrics.measure(matched[6])
        val right = SpatialQualityMetrics.measure(matched[2])
        assertTrue(left.ildDb > 0.0 && right.ildDb < 0.0)
    }
}
