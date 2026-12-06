package com.aistudio.mediatool.core.analysis

import org.junit.Assert.*
import org.junit.Test

class AnalysisFindingsTest {
    private fun block(peak: Double = 0.5, first: Int = -1, last: Int = -1, count: Long = 0): DoubleArray =
        DoubleArray(74).apply { this[3]=peak;this[4]=count.toDouble();this[72]=first.toDouble();this[73]=last.toDouble() }

    @Test fun exactHitBoundsSurviveWithoutChartResolution() {
        val a = AnalysisFindings(8000,2)
        a.add(0,4096,block(1.0,4010,4012,3))
        a.add(4096,4096,block(1.0,20,21,2))
        a.add(8192,4096,block())
        a.add(12288,4096,block(1.1,2,2,1))
        a.add(16384,4096,block())
        a.add(20480,4096,block(1.0,100,100,1))
        val report = a.finish()
        assertEquals(AnalysisRegion(4010,4118,5),report.fullScaleRegions[0])
        assertEquals(AnalysisRegion(12290,12291,1),report.fullScaleRegions[1])
        assertEquals(1L,report.omittedFullScaleRegions)
    }
    @Test fun quietBlocksMustLastOneSecond() {
        val a = AnalysisFindings(8000)
        a.add(0,4096,block(0.0009))
        a.add(4096,4096,block())
        a.add(8192,4096,block(0.0001))
        a.add(12288,4096,block(0.001))
        assertEquals(listOf(AnalysisRegion(8192,16384)),a.finish().quietRegions)
    }
}
