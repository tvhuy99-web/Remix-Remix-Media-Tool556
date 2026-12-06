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

    private fun assertField(bridge: SteamAudioEnvironmentBridge, tier: EnvironmentQualityTier) {
        val field = checkNotNull(bridge.readAmbisonicsDiagnostics())
        assertEquals(tier.ambisonicsOrder, field.activeOrder)
        assertEquals(tier.reflectionCapacityOrder, field.capacityOrder)
        assertEquals(tier.reflectionCapacityChannels, field.capacityChannels)
        assertEquals("SDK IR channel count", tier.ambisonicsChannels, field.simulatedChannels)
        assertEquals("SDK IR duration", (tier.durationSec * 48000).toInt(), field.irFrames)
    }

    private fun impulseAndDrain(bridge: SteamAudioEnvironmentBridge, rejectChange: Boolean = false): Pair<Int, Double> {
        val tier = if (bridge.isFullConvolution()) ultra.qualityTier else high.qualityTier
        assertField(bridge, tier)
        bridge.captureAmbisonicsDiagnostics(true)
        var thirdOrderPeak = 0f
        var sawDecodedField = false
        fun inspectField() {
            val field = checkNotNull(bridge.readAmbisonicsDiagnostics())
            assertTrue(field.thirdOrderPeak.isFinite())
            assertTrue(field.decodedOrder == 0 || field.decodedOrder == tier.ambisonicsOrder)
            sawDecodedField = sawDecodedField || field.decodedOrder == tier.ambisonicsOrder
            thirdOrderPeak = maxOf(thirdOrderPeak, field.thirdOrderPeak)
        }
        val input = FloatArray(512)
        val output = FloatArray(1024)
        repeat(16) { assertTrue(bridge.processMultiSourcePlanar(input, 1, output, 512)) }
        input[511] = .15f
        assertTrue(bridge.processMultiSourcePlanar(input, 1, output, 512))
        assertTrue(bridge.hasPendingTail())
        inspectField()
        if (rejectChange) {
            val wasUltra = bridge.isFullConvolution()
            assertFalse(bridge.updateSimulationOptions(if (wasUltra) high else ultra))
            assertEquals(wasUltra, bridge.isFullConvolution())
            assertField(bridge, tier)
        }
        var blocks = 0
        var late = 0.0
        var energy = 0.0
        while (bridge.hasPendingTail() && blocks < 30 * 48000 / 512) {
            assertTrue(bridge.processTail(output, 512))
            inspectField()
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
        assertTrue("No native Ambisonics field decoded", sawDecodedField)
        if (tier.ambisonicsOrder == 3) assertTrue("Degree-3 field is silent", thirdOrderPeak > 1e-10f)
        else assertEquals(0f, thirdOrderPeak, 0f)
        bridge.captureAmbisonicsDiagnostics(false)
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("spatial_quality", "tier=${tier.name};order=${tier.ambisonicsOrder};channels=${tier.ambisonicsChannels};third_order_peak=$thirdOrderPeak")
        })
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

    @Test fun adaptiveIrCanExceedOldFourSecondLimitAndResizeTransactionally() {
        val plan = EnvironmentReflectionPlan(durationSec = 5f, numBounces = 128)
        val room = RoomDimensions(widthX = 30f, lengthY = 36f, heightZ = 14f)
        val material = AcousticMaterialPreset.CONCRETE.toMaterial()
        val surfaces = RoomSurfaceMaterials(material,material,material,material,material,material)
        val roomConfig = AcousticEnvironmentConfig(room=room,surfaces=surfaces,
            sources=listOf(source),options=high)
        checkNotNull(SteamAudioEnvironmentBridge.create(maxSources=1,
            qualityTier=high.qualityTier)).use { bridge ->
            assertTrue(bridge.applyConfig(roomConfig,runSync=true))
            assertTrue(bridge.updateSimulationOptions(ultra,plan))
            assertTrue(bridge.isFullConvolution())
            val field = checkNotNull(bridge.readAmbisonicsDiagnostics())
            assertEquals(16,field.capacityChannels)
            assertEquals(16,field.simulatedChannels)
            assertEquals(240000,field.irFrames)
            val input=FloatArray(512)
            val output=FloatArray(1024)
            repeat(16) { assertTrue(bridge.processMultiSourcePlanar(input,1,output,512)) }
            input[511]=.15f
            assertTrue(bridge.processMultiSourcePlanar(input,1,output,512))
            assertTrue(bridge.hasPendingTail())
            // Reject a resize while any old convolution samples remain.
            assertFalse(bridge.updateSimulationOptions(ultra,plan.copy(durationSec=6f)))
            assertEquals(240000,checkNotNull(bridge.readAmbisonicsDiagnostics()).irFrames)
            var blocks=0
            var energy=0.0
            while(bridge.hasPendingTail() && blocks < plan.drainWatchdogSec*48000/512) {
                assertTrue(bridge.processTail(output,512))
                output.forEach { value ->
                    assertTrue(value.isFinite() && abs(value)<=1.000001f)
                    energy+=value.toDouble()*value
                }
                blocks++
            }
            assertFalse(bridge.hasPendingTail())
            assertTrue(energy>1e-12)
            assertTrue(bridge.updateSimulationOptions(high,EnvironmentReflectionPlan(2f,8)))
            assertFalse(bridge.isFullConvolution())
            assertField(bridge,high.qualityTier)
            InstrumentationRegistry.getInstrumentation().sendStatus(2,Bundle().apply {
                putString("spatial_quality","adaptive_ir_frames=${field.irFrames};drained_blocks=$blocks;energy=$energy")
            })
        }
    }

    @Test fun ultraCapacityCannotSilentlyClamp() {
        assertNull(SteamAudioEnvironmentBridge.create(maxSources = 1, maxOrder = 1,
            qualityTier = ultra.qualityTier))
        assertNull(SteamAudioEnvironmentBridge.create(maxSources = 1, maxOrder = 2,
            qualityTier = ultra.qualityTier))
        assertNull("Do not clamp an unsupported decoder order",
            SteamAudioEnvironmentBridge.create(maxSources = 1, maxOrder = 4,
                qualityTier = ultra.qualityTier))
        assertNull(SteamAudioEnvironmentBridge.create(maxSources = 1, maxDurationSec = 1.5f,
            qualityTier = ultra.qualityTier))
        for (capacity in listOf(1, 2)) {
            checkNotNull(SteamAudioEnvironmentBridge.create(maxSources = 1, maxOrder = capacity)).use { bridge ->
                val before = checkNotNull(bridge.readAmbisonicsDiagnostics())
                assertFalse(bridge.updateSimulationOptions(ultra))
                assertFalse(bridge.isFullConvolution())
                assertEquals(before.capacityOrder, checkNotNull(bridge.readAmbisonicsDiagnostics()).capacityOrder)
            }
        }
    }
}
