package com.aistudio.mediatool.core.ml

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class VoiceCleanupPcmOutputTest {
    @Test
    fun finiteSamplesArePreservedWithoutHardClipping() {
        assertEquals(2.25f, VoiceCleanupPcmOutput.validatedSample(2.25f), 0f)
        assertEquals(-2.25f, VoiceCleanupPcmOutput.validatedSample(-2.25f), 0f)
    }

    @Test(expected = IllegalArgumentException::class)
    fun nonFiniteSamplesAreRejected() {
        VoiceCleanupPcmOutput.validatedSample(Float.NaN)
    }

    @Test
    fun seamCrossfadeSmoothsDiscontinuityMonotonically() {
        val previousTail = FloatArray(4) { 0.0f }
        val current = floatArrayOf(99f, 1.0f, 1.0f, 1.0f, 1.0f, 1.0f)

        val blended = VoiceCleanupPcmOutput.applySeamCrossfade(
            previousOverlapTail = previousTail,
            previousTailLength = 4,
            currentSegment = current,
            currentOffset = 1,
            currentCount = 5,
        )

        assertEquals(4, blended)
        assertEquals(99f, current[0], 0f)
        assertEquals(0.2f, current[1], 1e-6f)
        assertEquals(0.4f, current[2], 1e-6f)
        assertEquals(0.6f, current[3], 1e-6f)
        assertEquals(0.8f, current[4], 1e-6f)
        assertEquals(1.0f, current[5], 1e-6f)
        assertTrue(current[1] < current[2] && current[2] < current[3] && current[3] < current[4])
    }
}
