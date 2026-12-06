package com.aistudio.mediatool.core.analysis

import org.junit.Assert.*
import org.junit.Test

class AnalysisTimelineTest {
    @Test fun boundedTimelinePreservesAllFramesAndExtremes() {
        val history = AnalysisTimeline(4,8)
        repeat(1001) { i ->
            val block = DoubleArray(72) { 0.25 }
            block[0] = if (i == 17) -1.1 else -0.5
            block[1] = 0.5
            block[3] = if (i == 17) 1.1 else 0.5
            block[4] = if (i == 17) 2.0 else 0.0
            block[5] = if (i == 17) 1.0 else 0.0
            history.add(4,block)
        }
        val points = history.points()
        assertTrue(points.size <= 8)
        assertEquals(4004L,points.sumOf { it.frames })
        assertEquals(-1.1,points.minOf { it.minimum },0.0)
        assertEquals(1.1,points.maxOf { it.peak },0.0)
        assertEquals(2L,points.sumOf { it.fullScale })
        assertEquals(1L,points.sumOf { it.overScale })
        assertEquals(0.25,points.sumOf { it.rmsPower*it.frames }/4004,1e-12)
        points.zipWithNext().forEach { (a,b) -> assertEquals(a.startFrame+a.frames,b.startFrame) }
    }
    @Test fun silenceIsNotAnInventedDecibelValue() {
        assertNull(amplitudeDb(0.0))
        assertNull(powerDb(0.0))
        assertEquals(-6.0205999,amplitudeDb(0.5)!!,1e-6)
    }
}
