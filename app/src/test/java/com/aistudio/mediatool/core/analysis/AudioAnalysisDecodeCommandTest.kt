package com.aistudio.mediatool.core.analysis

import org.junit.Assert.*
import org.junit.Test

class AudioAnalysisDecodeCommandTest {
    @Test fun conversionOfRateAndLayoutIsForbidden() {
        val s=AudioAnalysisSource("x","pcm_s24le",44100,1,"mono","s32",24,24,null,1)
        val cmd=AudioAnalysisDecodeCommand.build("input.wav","pipe",s)
        assertTrue(cmd.contains("-xerror -noauto_conversion_filters"))
        assertTrue(cmd.contains("aformat=sample_rates=44100:channel_layouts=mono,aresample=osf=dbl"))
        assertFalse(cmd.contains("-ar "))
        assertFalse(cmd.contains("-ac "))
        assertTrue(cmd.contains("-protocol_whitelist file,saf,pipe"))
    }
}
