package com.aistudio.mediatool.core.spatial

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class HeadphoneEqParserTest {
    @Test
    fun parsesStandardAutoEqParametricFile() {
        val sample = """
            Preamp: -4.2 dB
            Filter 1: ON LSC Fc 105 Hz Gain 3.4 dB Q 0.70
            Filter 2: ON PK Fc 250.5 Hz Gain -1.8 dB Q 1.41
            Filter 3: OFF PK Fc 1000 Hz Gain 5.0 dB Q 1.00
            Filter 4: ON HSC Fc 10000 Hz Gain -2.1 dB Q 0.71
        """.trimIndent()

        val profile = HeadphoneEqParser.parse(sample)
        assertTrue(profile.isActive)
        assertEquals(-4.2f, profile.preampDb, 1e-4f)
        assertEquals(3, profile.bands.size)

        assertEquals(EqFilterType.LOW_SHELF, profile.bands[0].type)
        assertEquals(105f, profile.bands[0].freqHz, 1e-4f)
        assertEquals(3.4f, profile.bands[0].gainDb, 1e-4f)

        assertEquals(EqFilterType.PEAKING, profile.bands[1].type)
        assertEquals(250.5f, profile.bands[1].freqHz, 1e-4f)
        assertEquals(-1.8f, profile.bands[1].gainDb, 1e-4f)

        assertEquals(EqFilterType.HIGH_SHELF, profile.bands[2].type)
        assertEquals(10_000f, profile.bands[2].freqHz, 1e-4f)
        assertEquals(-2.1f, profile.bands[2].gainDb, 1e-4f)
    }

    @Test
    fun capsAutoEqBandsAtTenAndDefaultsMissingQ() {
        val lines = buildString {
            appendLine("Preamp: -2.0 dB")
            for (i in 1..14) {
                appendLine("Filter $i: ON PK Fc ${100 * i} Hz Gain 1.5 dB")
            }
        }
        val profile = HeadphoneEqParser.parse(lines)
        assertEquals(10, profile.bands.size)
        assertTrue(profile.bands.all { it.q > 0f && it.q.isFinite() })
    }

    @Test
    fun resolveWithToneAddsBassAndTrebleShelvesWithoutExceedingNativeLimit() {
        val profile = HeadphoneEqParser.resolveWithTone(
            preset = HeadphoneEqPreset.entries.first { it != HeadphoneEqPreset.OFF && it != HeadphoneEqPreset.CUSTOM },
            customPath = null,
            bassBoostDb = 4.5f,
            trebleBoostDb = -2.5f,
        )
        assertTrue(profile.isActive)
        assertTrue(profile.bands.size <= 12)
        assertTrue(profile.bands.any { it.type == EqFilterType.LOW_SHELF && it.gainDb > 0f })
        assertTrue(profile.bands.any { it.type == EqFilterType.HIGH_SHELF && it.gainDb < 0f })
    }

    @Test
    fun offPresetProducesInactiveEmptyProfile() {
        val profile = HeadphoneEqParser.resolve(HeadphoneEqPreset.OFF, null)
        assertFalse(profile.isActive)
        assertTrue(profile.bands.isEmpty())
    }
}
