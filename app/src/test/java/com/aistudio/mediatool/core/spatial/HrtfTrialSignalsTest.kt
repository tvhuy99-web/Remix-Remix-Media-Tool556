package com.aistudio.mediatool.core.spatial

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class HrtfTrialSignalsTest {
    @Test fun stimuliAreRepeatableBoundedAndSilentAtEdges() {
        for (type in HrtfStimulus.entries) {
            val a = HrtfTrialSignals.generate(type, 19)
            val b = HrtfTrialSignals.generate(type, 19)
            assertArrayEquals(a, b, 0f)
            assertEquals(HrtfTrialSignals.FRAMES, a.size)
            assertEquals(0f, a.first(), 0f)
            assertEquals(0f, a.last(), 0f)
            assertTrue(a.all { it.isFinite() && abs(it) <= 0.8f })
            assertTrue(a.any { abs(it) > 0.001f })
        }
        assertFalse(HrtfTrialSignals.generate(HrtfStimulus.BROADBAND, 19)
            .contentEquals(HrtfTrialSignals.generate(HrtfStimulus.BROADBAND, 20)))
    }

    @Test fun stereoMatchingUsesSingleGainAndCommonSafeLevel() {
        val a = floatArrayOf(0.4f, 0.2f, 0f, -0.1f, 0.03f, 0f)
        val b = floatArrayOf(8f, 0f, 0f, -2f, 0.3f, 0f)
        val (x,y) = HrtfTrialSignals.matchLevels(listOf(a,b), 3)
        assertEquals(HrtfTrialSignals.level(x,3).rms, HrtfTrialSignals.level(y,3).rms, 1e-7)
        assertTrue((x + y).all { abs(it) <= HrtfTrialSignals.peakLimit + 1e-6 })
        val gainA = x[0] / a[0]
        val gainB = y[0] / b[0]
        assertArrayEquals(FloatArray(a.size) { a[it] * gainA }, x, 1e-7f)
        assertArrayEquals(FloatArray(b.size) { b[it] * gainB }, y, 1e-7f)
        // Delayed and quieter right-ear samples are neither aligned nor amplified independently.
        assertEquals(2f, x[0] / x[1], 1e-6f)
        assertEquals(0f, y[1], 0f)
    }

    @Test fun directChannelChecksAreIsolatedAndLevelMatched() {
        val l = HrtfTrialSignals.channelCheck(true)
        val r = HrtfTrialSignals.channelCheck(false)
        for (i in 0 until l.size / 2) {
            assertEquals(0f, l[2*i+1], 0f)
            assertEquals(0f, r[2*i], 0f)
            assertEquals(l[2*i], r[2*i+1], 0f)
        }
    }

    @Test fun invalidDirectionAndNonFinitePcmRejected() {
        try { HrtfDirection(Float.NaN, 0f, "bad"); fail() } catch (_: IllegalArgumentException) {}
        try { HrtfTrialSignals.matchLevels(listOf(floatArrayOf(Float.NaN, 0f))); fail() } catch (_: IllegalArgumentException) {}
        try { HrtfTrialSignals.matchLevels(listOf(FloatArray(10))); fail() } catch (_: IllegalArgumentException) {}
    }
}
