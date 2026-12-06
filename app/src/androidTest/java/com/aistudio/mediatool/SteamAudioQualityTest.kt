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
