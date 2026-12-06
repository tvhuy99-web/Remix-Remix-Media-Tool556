package com.aistudio.mediatool

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aistudio.mediatool.core.spatial.environment.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/** ARM integration: real Steam Audio effects, not just isolated delay-line math. */
@RunWith(AndroidJUnit4::class)
class EnvironmentPropagationTest {
    private val room = RoomDimensions(80f, 80f, 5f)
    private val listener = ListenerPose(x = 0f, y = 0f, z = 1.4f)

    private fun impulse(distance: Float, tier: EnvironmentQualityTier,
                        wet: Boolean, remove: Boolean): Pair<Int, Double> {
        val options = EnvironmentSimulationOptions(qualityTier = tier,
            enableReflections = wet, enableOcclusion = false, enableTransmission = false,
            enableAirAbsorption = false)
        val source = EnvironmentSource(0, "Impulse", 0f, distance, z = 1.4f)
        checkNotNull(SteamAudioEnvironmentBridge.create(maxSources = 1, qualityTier = tier)).use { b ->
            assertTrue(b.applyConfig(AcousticEnvironmentConfig(room = room, listener = listener,
                sources = listOf(source), options = options), runSync = true))
            assertEquals(b.limiterLatencyFrames() + 16, b.processingLatencyFrames())
            b.resetAudioState()
            val input = FloatArray(512)
            val output = FloatArray(1024)
            repeat(24) { assertTrue(b.processMultiSourcePlanar(input, 1, output, 512)) }
            input[511] = .2f
            assertTrue(b.processMultiSourcePlanar(input, 1, output, 512))
            assertTrue("Pending flight must keep DSP alive", b.hasPendingTail())
            if (remove) {
                b.updateSource(source.copy(active = false, gain = 0f))
                b.runSimulationSync()
            }
            var index = 512
            var peak = 0f
            var peakIndex = -1
            var late = 0.0
            val earliest = 511 + (distance * 48000f / 340f).toInt() - 32
            while (b.hasPendingTail() && index < 30 * 48000) {
                assertTrue(b.processTail(output, 512))
                for (i in 0 until 512) {
                    val amplitude = maxOf(abs(output[i*2]), abs(output[i*2+1]))
                    assertTrue(amplitude.isFinite() && amplitude <= 1.000001f)
                    if (index+i < earliest) assertTrue("Premature direct or reflected sound", amplitude < 1e-6f)
                    if (amplitude > peak) { peak = amplitude; peakIndex = index+i }
                    if (index+i > earliest+4800) late += amplitude.toDouble()*amplitude
                }
                index += 512
            }
            assertFalse(b.hasPendingTail())
            assertFalse(b.hasSourceTail(0))
            assertTrue("Final impulse was lost", peak > 1e-6f)
            return peakIndex to late
        }
    }

    @Test fun directArrivalDifferenceMatchesDistanceAtSameAngle() {
        val near = impulse(3.4f, EnvironmentQualityTier.HIGH_FIDELITY, false, false)
        val far = impulse(34f, EnvironmentQualityTier.HIGH_FIDELITY, false, true)
        val delta = far.first-near.first
        assertTrue("Unexpected arrival difference: $delta", abs(delta-4320) <= 3)
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("spatial_quality", "propagation_delta_frames=$delta;expected=4320")
        })
    }

    @Test fun wetPathsDoNotArriveEarlyAndDrainAfterRemoval() {
        for (tier in EnvironmentQualityTier.entries) {
            val measured = impulse(34f, tier, true, true)
            assertTrue("Missing late reflected energy at ${tier.name}", measured.second > 1e-16)
        }
    }

    @Test fun explicitSeekClearsOnlyInFlightSourceSamples() {
        checkNotNull(SteamAudioEnvironmentBridge.create(maxSources = 1)).use { b ->
            assertTrue(b.applyConfig(AcousticEnvironmentConfig(room = room, listener = listener,
                sources = listOf(EnvironmentSource(0, "Far", 0f, 34f, z = 1.4f)),
                options = EnvironmentSimulationOptions(enableReflections = false)), runSync = true))
            b.resetAudioState()
            val input = FloatArray(512)
            val output = FloatArray(1024)
            input[511] = .25f
            assertTrue(b.processMultiSourcePlanar(input, 1, output, 512))
            assertTrue(b.hasSourceTail(0))
            assertFalse(b.resetSourcePropagation(-1))
            assertTrue(b.resetSourcePropagation(0))
            repeat(24) {
                assertTrue(b.processTail(output,512))
                assertTrue(output.all { abs(it) < 1e-7f })
            }
            assertFalse(b.hasSourceTail(0))
        }
    }
}
