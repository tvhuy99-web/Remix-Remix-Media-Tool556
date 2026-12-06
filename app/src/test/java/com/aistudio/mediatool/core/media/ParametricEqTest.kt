package com.aistudio.mediatool.core.media

import org.junit.Assert.*
import org.junit.Test

class ParametricEqTest {
    @Test fun flatDefaultIsBypassedAndRoundTrips() {
        val bands = ParametricEqBand.defaults()
        assertEquals(10, bands.size)
        assertTrue(bands.all { it.filter(48000) == null })
        assertEquals(bands, bands.map { ParametricEqBand.decode(it.encode()) })
    }
    @Test fun bellResponseAndNyquistValidation() {
        val band = ParametricEqBand(true, EqFilterType.BELL, 1000f, 6f, 2f)
        assertEquals(6.0, band.responseDb(1000.0,48000), 0.0001)
        assertTrue(band.filter(48000)!!.contains("precision=f64"))
        assertTrue(runCatching { band.copy(frequencyHz = 15000f).filter(22050) }.isFailure)
        assertTrue(band.copy(type = EqFilterType.NOTCH, gainDb = 0f).responseDb(1000.0,48000) < -100)
    }
}
