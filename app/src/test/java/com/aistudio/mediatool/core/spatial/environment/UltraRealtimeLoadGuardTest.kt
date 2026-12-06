package com.aistudio.mediatool.core.spatial.environment

import org.junit.Assert.*
import org.junit.Test

class UltraRealtimeLoadGuardTest {
    @Test fun repeatedOverloadWarnsOnceWithoutReactingToIsolatedSpikes() {
        val g = UltraRealtimeLoadGuard(windowBlocks = 10, deadlineNanos = 100)
        repeat(10) { assertFalse(g.observe(101, 0)) }
        repeat(10) { assertFalse(g.observe(99, 0)) }
        repeat(19) { assertFalse(g.observe(101, 0)) }
        assertTrue(g.observe(101, 0))
        repeat(50) { assertFalse(g.observe(101, 0)) }
    }
    @Test fun repeatedTransportUnderrunsWarnAndResetAllowsNewSession() {
        val g = UltraRealtimeLoadGuard(4, 100)
        repeat(7) { assertFalse(g.observe(10, 1)) }
        assertTrue(g.observe(10, 1))
        g.reset()
        repeat(7) { assertFalse(g.observe(10, 1)) }
        assertTrue(g.observe(10, 1))
    }
    @Test fun onlyUltraUsesFullConvolutionAndPresetNumbersDoNotChange() {
        val tiers = EnvironmentQualityTier.entries
        assertEquals(listOf(false, false, true), tiers.map { it.fullConvolution })
        assertEquals(listOf(1024, 2048, 4096), tiers.map { it.numRays })
        assertEquals(listOf(5, 8, 12), tiers.map { it.numBounces })
        assertEquals(listOf(1, 2, 3), tiers.map { it.ambisonicsOrder })
        assertEquals(listOf(4, 9, 16), tiers.map { it.ambisonicsChannels })
        assertEquals(listOf(2, 2, 3), tiers.map { it.reflectionCapacityOrder })
        assertEquals(listOf(9, 9, 16), tiers.map { it.reflectionCapacityChannels })
        assertEquals(listOf(16, 32, 64), tiers.map { it.occlusionSamples })
        assertEquals(listOf(2, 3, 4), tiers.map { it.numTransmissionRays })
        assertEquals(listOf(1.5f, 2f, 2.5f), tiers.map { it.durationSec })
    }
}
