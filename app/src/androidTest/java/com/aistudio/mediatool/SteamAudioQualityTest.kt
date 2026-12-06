package com.aistudio.mediatool

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aistudio.mediatool.core.spatial.environment.AcousticEnvironmentConfig
import com.aistudio.mediatool.core.spatial.environment.EnvironmentQualityTier
import com.aistudio.mediatool.core.spatial.environment.EnvironmentSimulationOptions
import com.aistudio.mediatool.core.spatial.environment.EnvironmentSource
import com.aistudio.mediatool.core.spatial.environment.ListenerPose
import com.aistudio.mediatool.core.spatial.environment.SteamAudioEnvironmentBridge
import org.junit.Assert.assertTrue
import org.junit.Assert.assertFalse
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs
import kotlin.math.log10

/**
 * Requires an ARM Android device with packaged libphonon. This is an acoustic
 * regression smoke test, not a substitute for device profiling/listening.
 */
@RunWith(AndroidJUnit4::class)
class SteamAudioQualityTest {
    private data class Energy(val total: Double, val late: Double, val left: Double, val right: Double)

    private fun measure(lazy: Boolean): Energy {
        val bridge = checkNotNull(SteamAudioEnvironmentBridge.create(
            sampleRate = 48_000, frameSize = 512, maxSources = 2,
            maxOrder = 2, maxDurationSec = 2.5f, lazyMusicSlots = if (lazy) 1 else 0,
        ))
        bridge.use {
            assertFalse(bridge.prepareSourceReflection(-1))
            assertTrue(bridge.prepareSourceReflection(0))
            assertTrue(bridge.prepareSourceReflection(0))
            val sources = listOf(
                EnvironmentSource(index = 0, label = "Test source", x = 1.2f, y = 1.8f),
                EnvironmentSource(index = 1, label = "Inactive", x = 0f, y = 0f, active = false, gain = 0f),
            )
            assertTrue(bridge.applyConfig(AcousticEnvironmentConfig(
                sources = sources, listener = ListenerPose(x = 0f, y = -1f),
                options = EnvironmentSimulationOptions(qualityTier = EnvironmentQualityTier.HIGH_FIDELITY),
            ), runSync = true))
            bridge.resetAudioState()
            val input = FloatArray(1024)
            val output = FloatArray(1024)
            // Warm up the identical gain envelope and filters before injecting the impulse.
            repeat(16) { assertTrue(bridge.processMultiSourcePlanar(input, 2, output, 512)) }
            var left = 0.0
            var right = 0.0
            var late = 0.0
            input[0] = 0.2f
            repeat(240) { block ->
                assertTrue(bridge.processMultiSourcePlanar(input, 2, output, 512))
                input[0] = 0f
                for (i in 0 until 512) {
                    val l = output[2*i].toDouble()
                    val r = output[2*i+1].toDouble()
                    assertTrue(l.isFinite() && r.isFinite() && abs(l) <= 1.0 && abs(r) <= 1.0)
                    left += l*l
                    right += r*r
                    if (block >= 10) late += l*l + r*r
                }
            }
            assertTrue("Impulse must produce audible energy", left + right > 1e-12)
            assertTrue("Late response must not vanish", late > 1e-14)
            return Energy(left + right, late, left, right)
        }
    }

    private data class Drained(val blocks: Int, val energy: Double, val lateEnergy: Double)

    private fun drainImpulse(reflections: Boolean, tier: EnvironmentQualityTier, remove: Boolean): Drained {
        val bridge = checkNotNull(SteamAudioEnvironmentBridge.create(
            sampleRate = 48_000, frameSize = 512, maxSources = 1,
            maxOrder = tier.reflectionCapacityOrder, maxDurationSec = 2.5f, lazyMusicSlots = 1, qualityTier = tier,
        ))
        bridge.use {
            assertTrue(bridge.isFullConvolution() == tier.fullConvolution)
            assertTrue(bridge.prepareSourceReflection(0))
            val source = EnvironmentSource(index = 0, label = "EOF impulse", x = 1.2f, y = 1.8f)
            assertTrue(bridge.applyConfig(AcousticEnvironmentConfig(
                sources = listOf(source),
                options = EnvironmentSimulationOptions(qualityTier = tier, enableReflections = reflections),
            ), runSync = true))
            bridge.resetAudioState()
            assertFalse(bridge.hasPendingTail())
            assertTrue(bridge.limiterLatencyFrames() in 1 until 512)
            val input = FloatArray(512)
            val output = FloatArray(1024)
            repeat(16) { assertTrue(bridge.processMultiSourcePlanar(input, 1, output, 512)) }
            // The impulse occurs on the very last input frame, after which no
            // source data may be submitted. Limiter/HRTF output must survive EOF.
            input[511] = 0.2f
            assertTrue(bridge.processMultiSourcePlanar(input, 1, output, 512))
            assertTrue("Last input frame must schedule a drain", bridge.hasPendingTail())
            assertFalse("HRTF replacement must not cut an active tail", bridge.setSofaHrtf(null))
            if (remove) {
                bridge.updateSource(source.copy(active = false, gain = 0f))
                bridge.runSimulationSync()
            }
            var blocks = 0
            var energy = 0.0
            var late = 0.0
            val maxBlocks = 30 * 48000 / 512
            while (bridge.hasPendingTail() && blocks < maxBlocks) {
                assertTrue(bridge.processTail(output, 512))
                for (sample in output) {
                    assertTrue(sample.isFinite() && abs(sample) <= 1f)
                    val e = sample.toDouble() * sample
                    energy += e
                    if (blocks >= 10) late += e
                }
                blocks++
            }
            assertFalse("Native drain did not settle", bridge.hasPendingTail())
            assertTrue("Last-sample energy was lost", energy > 1e-12)
            assertFalse(bridge.hasSourceTail(0))
            bridge.resetAudioState()
            assertFalse(bridge.hasPendingTail())
            assertTrue("Idle HRTF replacement must succeed atomically", bridge.setSofaHrtf(null))
            return Drained(blocks, energy, late)
        }
    }

    @Test fun directOnlyPreservesFinalSampleWithoutArtificialRoomTail() {
        val drained = drainImpulse(false, EnvironmentQualityTier.HIGH_FIDELITY, true)
        assertTrue("Direct-only stream must settle promptly", drained.blocks < 100)
    }

    @Test fun allQualityTiersPreserveReflectionsAfterSourceRemoval() {
        for (tier in EnvironmentQualityTier.entries) {
            val drained = drainImpulse(true, tier, true)
            assertTrue("Late reflections missing in ${tier.name}", drained.lateEnergy > 1e-14)
            assertTrue("Reflection tail too short in ${tier.name}", drained.blocks > 10)
        }
    }

    @Test fun deferredReflectionKeepsHighFidelityImpulseAndTail() {
        val eager = measure(false)
        val deferred = measure(true)
        fun dbRatio(a: Double, b: Double) = 10.0 * log10((a + 1e-18) / (b + 1e-18))
        // Wide smoke-test tolerances account for ray-tracing variation; tighter
        // acceptance requires a controlled device benchmark and stored IRs.
        assertTrue("Total energy changed excessively", abs(dbRatio(deferred.total, eager.total)) < 6.0)
        assertTrue("Late reflection energy changed excessively", abs(dbRatio(deferred.late, eager.late)) < 9.0)
        assertTrue("Stereo balance changed excessively",
            abs(dbRatio(deferred.left, deferred.right) - dbRatio(eager.left, eager.right)) < 6.0)
    }
}
