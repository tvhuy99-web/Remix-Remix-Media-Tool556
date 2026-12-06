package com.aistudio.mediatool.core.ml

import org.junit.Assert.assertTrue
import org.junit.Assert.assertEquals
import org.junit.Test

class StemPreflightTest {
    @Test fun allModelsUseDeclaredRamBudget() {
        StemModelRegistry.all.forEach { model ->
            val estimate = StemPreflight.estimate(60_000, model)
            assertEquals(model.deviceRequirements.minimumAvailableRamBytes, estimate.recommendedRamBytes)
            assertTrue(estimate.recommendedFreeBytes > estimate.temporaryBytes)
        }
    }

    @Test fun sharedPreflightRejectsLowMemoryAndLowStorage() {
        val ok = AiResourceSnapshot(300, 200, 100, false)
        AiPreflightPolicy.requireResources("test", 300, 100, 200, ok)
        assertTrue(runCatching { AiPreflightPolicy.requireResources("test", 301, 100, 200, ok) }.isFailure)
        assertTrue(runCatching { AiPreflightPolicy.requireResources("test", 300, 100, 200, ok.copy(lowMemory = true)) }.isFailure)
        assertTrue(runCatching { AiPreflightPolicy.requireResources("test", 300, 101, 200, ok) }.isFailure)
    }

    @Test
    fun fourStemRequiresMoreResourcesThanTwoStem() {
        val two = StemPreflight.estimate(60_000, 2)
        val four = StemPreflight.estimate(60_000, 4)
        assertTrue(four.temporaryBytes > two.temporaryBytes)
        assertTrue(four.recommendedRamBytes > two.recommendedRamBytes)
    }
}
