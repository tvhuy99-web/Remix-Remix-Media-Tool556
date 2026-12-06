package com.aistudio.mediatool

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.os.Bundle
import com.aistudio.mediatool.core.spatial.environment.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/** Checks the actual SDK mode, idle transaction, exact capacity and late response. */
@RunWith(AndroidJUnit4::class)
class UltraConvolutionIntegrationTest {
    private val ultra = EnvironmentSimulationOptions(qualityTier = EnvironmentQualityTier.ULTRA_OFFLINE)
    private val high = ultra.copy(qualityTier = EnvironmentQualityTier.HIGH_FIDELITY)
    private val source = EnvironmentSource(0, "Impulse", 1.5f, 2f)
    private fun config(options: EnvironmentSimulationOptions) =
        AcousticEnvironmentConfig(sources = listOf(source), options = options)

    private fun impulseAndDrain(bridge: SteamAudioEnvironmentBridge, rejectChange: Boolean = false): Pair<Int, Double> {
        val input = FloatArray(512)
        val output = FloatArray(1024)
        repeat(16) { assertTrue(bridge.processMultiSourcePlanar(input, 1, output, 512)) }
        input[511] = .15f
        assertTrue(bridge.processMultiSourcePlanar(input, 1, output, 512))
        assertTrue(bridge.hasPendingTail())
        if (rejectChange) {
            val wasUltra = bridge.isFullConvolution()
            assertFalse(bridge.updateSimulationOptions(if (wasUltra) high else ultra))
            assertEquals(wasUltra, bridge.isFullConvolution())
        }
        var blocks = 0
        var late = 0.0
        var energy = 0.0
        while (bridge.hasPendingTail() && blocks < 30 * 48000 / 512) {
            assertTrue(bridge.processTail(output, 512))
            for (v in output) {
                assertTrue(v.isFinite() && abs(v) <= 1.000001f)
                energy += v.toDouble()*v
                if (blocks >= 10) late += v.toDouble()*v
            }
            blocks++
        }
        assertFalse("Tail did not drain", bridge.hasPendingTail())
        assertTrue("Missing impulse energy", energy > 1e-12)
        assertTrue("Missing late reflections", late > 1e-14)
        return blocks to late
    }

    @Test fun idleSwitchPreservesSourceAndRefusesActiveTailCut() {
        checkNotNull(SteamAudioEnvironmentBridge.create(maxSources = 1, lazyMusicSlots = 1,
            qualityTier = EnvironmentQualityTier.HIGH_FIDELITY)).use { bridge ->
            assertTrue(bridge.prepareSourceReflection(0))
            assertTrue(bridge.applyConfig(config(high), runSync = true))
            assertFalse(bridge.isFullConvolution())
            impulseAndDrain(bridge, rejectChange = true)
            assertTrue(bridge.updateSimulationOptions(ultra))
            assertTrue(bridge.isFullConvolution())
            bridge.runSimulationSync()
            val result = impulseAndDrain(bridge, rejectChange = true)
            assertTrue(bridge.updateSimulationOptions(high))
            assertFalse(bridge.isFullConvolution())
            bridge.runSimulationSync()
            impulseAndDrain(bridge)
            InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                putString("spatial_quality", "ultra_idle_switch=true;drain_blocks=${result.first};late_energy=${result.second}")
            })
        }
    }

    @Test fun directUltraCreationUsesConvolutionAndPreservesEof() {
        checkNotNull(SteamAudioEnvironmentBridge.create(maxSources = 1, qualityTier = ultra.qualityTier)).use { bridge ->
            assertTrue(bridge.isFullConvolution())
            assertTrue(bridge.applyConfig(config(ultra), runSync = true))
            val result = impulseAndDrain(bridge)
            assertTrue(result.first > 10)
        }
    }

    @Test fun ultraCapacityCannotSilentlyClamp() {
        assertNull(SteamAudioEnvironmentBridge.create(maxSources = 1, maxOrder = 1,
            qualityTier = ultra.qualityTier))
        assertNull(SteamAudioEnvironmentBridge.create(maxSources = 1, maxDurationSec = 1.5f,
            qualityTier = ultra.qualityTier))
        checkNotNull(SteamAudioEnvironmentBridge.create(maxSources = 1, maxOrder = 1)).use { bridge ->
            assertFalse(bridge.updateSimulationOptions(ultra))
            assertFalse(bridge.isFullConvolution())
        }
    }
}
