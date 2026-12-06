package com.aistudio.mediatool.core.ml

import org.junit.Assert.*
import org.junit.Test

class VoicePreservationPolicyTest {
    @Test fun protectionIsOptInAndNeverBoostsMaskBeyondUnity() {
        val raw = floatArrayOf(0.2f,0.2f,0.2f,1.2f)
        val off = raw.copyOf()
        VoicePreservationPolicy.protectMaskInPlace(off,4,48000,16,VoiceDetailProtection.OFF)
        assertArrayEquals(raw,off,0f)
        val on = raw.copyOf()
        VoicePreservationPolicy.protectMaskInPlace(on,4,48000,16,VoiceDetailProtection.NATURAL)
        assertTrue(on[1] > raw[1])
        assertEquals(1.2f,on[3],0f)
        assertTrue(on.take(3).all { it <= 1f })
    }
    @Test fun automaticGainAndComparisonDoNotOverboost() {
        assertEquals(6.0,VoicePreservationPolicy.automaticGain(18.0,VoiceDetailProtection.NATURAL,VoiceCleanupLoudnessMode.MATCH_SOURCE),0.0)
        assertEquals(18.0,VoicePreservationPolicy.automaticGain(18.0,VoiceDetailProtection.OFF,VoiceCleanupLoudnessMode.MATCH_SOURCE),0.0)
        val gains = VoicePreservationPolicy.comparisonGains(-10.0,-16.0)!!
        assertEquals(0.501187f,gains.first,0.00001f)
        assertEquals(1f,gains.second,0f)
    }
}
