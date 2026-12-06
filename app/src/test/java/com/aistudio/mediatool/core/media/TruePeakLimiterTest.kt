package com.aistudio.mediatool.core.media

import org.junit.Assert.*
import org.junit.Test

class TruePeakLimiterTest {
    @Test fun oversamplesAndRestoresSourceRate() {
        for (rate in listOf(44100,48000,96000)) {
            val filters = TruePeakLimiter.filters(rate,-1.0)
            assertTrue(filters.first().startsWith("aresample=${rate*4}:"))
            assertTrue(filters.last().startsWith("aresample=$rate:"))
            assertTrue(filters[1].contains("level=0:latency=1"))
        }
    }
    @Test fun parsesActualDecodedTruePeakAndSilence() {
        assertEquals(-0.85, TruePeakLimiter.parseMeasuredPeak("""{"input_tp":"-0.85","output_tp":"-1.00"}""")!!, 0.0)
        assertEquals(Double.NEGATIVE_INFINITY, TruePeakLimiter.parseMeasuredPeak("""{"input_tp":"-inf"}""")!!, 0.0)
        assertNull(TruePeakLimiter.parseMeasuredPeak("unavailable"))
        assertTrue(TruePeakLimiter.exceedsCeiling(-0.85,-1.0))
    }
    @Test fun loudnessIsMovedAheadOfOversampling() {
        val filters = listOf("loudnorm=I=-16:LRA=11:TP=-1","aresample=48000","volume=2") + TruePeakLimiter.filters(48000,-1.0)
        val result = MediaCommandSanitizer.sanitize("-af \"${filters.joinToString(",")}\" out.wav").command
        assertTrue(result.indexOf("loudnorm=") < result.indexOf("aresample=192000:"))
    }
}
