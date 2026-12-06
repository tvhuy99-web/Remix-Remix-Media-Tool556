package com.aistudio.mediatool.core.spatial

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class SpatialQualityMetricsTest {
    @Test fun identicalSignalAndCommonGainAreMeasuredWithoutNormalization() {
        val a = floatArrayOf(.1f, .2f, -.3f, .4f)
        val exact = SpatialQualityMetrics.compare(a, a.copyOf())
        assertEquals(0.0, exact.relativeRmsError, 0.0)
        assertEquals(0.0, exact.levelDeltaDb, 0.0)
        assertEquals(1.0, exact.correlation, 1e-12)
        val gain = SpatialQualityMetrics.compare(a, FloatArray(a.size) { a[it] * .5f })
        assertEquals(.5, gain.relativeRmsError, 1e-8)
        assertEquals(-6.0206, gain.levelDeltaDb, 1e-4)
        assertEquals(0.0, gain.ildDeltaDb, 1e-9)
    }

    @Test fun earSwapAndTimeShiftCannotBeHidden() {
        val a = FloatArray(256).apply { this[40] = .2f; this[2*27+1] = .1f }
        val swapped = FloatArray(a.size) { a[it xor 1] }
        assertTrue(abs(SpatialQualityMetrics.compare(a, swapped).ildDeltaDb) > 12.0)
        assertEquals(7, SpatialQualityMetrics.interauralLag(a, 16))
        assertEquals(-7, SpatialQualityMetrics.interauralLag(swapped, 16))
        val delayed = FloatArray(a.size).apply { a.copyInto(this, 2, 0, a.size - 2) }
        assertTrue(SpatialQualityMetrics.compare(a, delayed).relativeRmsError > 1.0)
    }

    @Test fun tailWindowDetectsLastSampleAndInvalidPcm() {
        val a = FloatArray(1024).apply { this[1022] = .125f }
        assertEquals(0.0, SpatialQualityMetrics.measure(a, 0, 511).energy, 0.0)
        val tail = SpatialQualityMetrics.measure(a, 511, 512)
        assertEquals(.015625, tail.energy, 0.0)
        assertEquals(.125, tail.peak, 0.0)
        a[1023] = Float.NaN
        try { SpatialQualityMetrics.measure(a); fail("NaN accepted") } catch (_: IllegalArgumentException) {}
        try { SpatialQualityMetrics.compare(FloatArray(4), FloatArray(4)); fail("silent comparison") } catch (_: IllegalArgumentException) {}
        try { SpatialQualityMetrics.compare(FloatArray(4), FloatArray(2)); fail("wrong size") } catch (_: IllegalArgumentException) {}
    }
}
