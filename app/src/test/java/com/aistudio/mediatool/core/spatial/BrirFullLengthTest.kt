package com.aistudio.mediatool.core.spatial

import com.aistudio.mediatool.core.SpatialStorageBudget
import org.junit.Assert.*
import org.junit.Test

class BrirFullLengthTest {
    @Test fun longStereoResponseKeepsAllFramesAtBothRates() {
        val info = BrirWavInfo(48_000, 4, 48_000L * 8 + 1, (48_000L * 8 + 1) * 16)
        assertEquals(384_001L, info.targetFrames(48_000))
        assertEquals(768_002L, info.targetFrames(96_000))
        assertTrue(info.peakBytes(48_000, 512) < 256L * 1024 * 1024)
        assertTrue(info.peakBytes(96_000, 512) > info.peakBytes(48_000, 512))
    }

    @Test fun surroundAdmissionAccountsForAllFiltersAndLongResponses() {
        val stereo = BrirWavInfo(48_000, 4, 480_000L, 480_000L * 8)
        val surround = BrirWavInfo(48_000, 14, 480_000L, 480_000L * 28)
        assertTrue(surround.peakBytes(48_000, 512) > stereo.peakBytes(48_000, 512))
        assertTrue(surround.peakBytes(192_000, 512) > 256L * 1024 * 1024)
    }

    @Test fun diskBudgetDoesNotCapMeasuredTailAtSixtySeconds() {
        val short = SpatialStorageBudget.exportBytes(48_000L, 1f, tailSeconds = 31)
        val long = SpatialStorageBudget.exportBytes(48_000L, 1f, tailSeconds = 75)
        assertEquals(44L * 48_000L * 8L * 2L, long - short)
    }
}
