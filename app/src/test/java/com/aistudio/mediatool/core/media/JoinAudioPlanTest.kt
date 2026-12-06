package com.aistudio.mediatool.core.media

import org.junit.Assert.*
import org.junit.Test

class JoinAudioPlanTest {
    private fun source(name:String,rate:Int=44100,channels:Int=1,bits:Int=24,duration:Long=10000) =
        JoinAudioSource(name,"pcm_s24le",rate,channels,if(channels==1)"mono" else "stereo","s32",bits,duration)
    @Test fun strictLosslessPreservesMatchingRateChannelsAnd24Bit() {
        val plan = JoinAudioPlan.build(listOf(source("a"),source("b")),JoinAudioMode.LOSSLESS,
            AudioOutputFormat.WAV16,0.0,3.0,JoinFadeCurve.LINEAR)
        assertEquals(AudioOutputFormat.WAV24,plan.outputFormat)
        assertEquals(44100,plan.inputRate)
        assertEquals("mono",plan.outputLayout)
        assertFalse(plan.graph.contains("aresample="))
        assertFalse(plan.graph.contains("afade="))
    }
    @Test fun copyRequiresCompatibleParameters() {
        val inputs = listOf(source("a"),source("b"))
        val plan = JoinAudioPlan.build(inputs,JoinAudioMode.COPY,AudioOutputFormat.MP3,2.0,3.0,JoinFadeCurve.LINEAR)
        assertEquals("wav",plan.extension)
        assertEquals("pcm_s24le",plan.verifyPcmCodec)
        assertTrue(runCatching { JoinAudioPlan.build(listOf(inputs[0],inputs[1].copy(sampleRate=48000)),
            JoinAudioMode.COPY,AudioOutputFormat.WAV16,0.0,3.0,JoinFadeCurve.LINEAR) }.isFailure)
    }
    @Test fun crossfadeUsesExactSamplesAndShortClipsAreClamped() {
        val plan = JoinAudioPlan.build(listOf(source("a",48000),source("b",48000,duration=2000),source("c",48000)),
            JoinAudioMode.CROSSFADE,AudioOutputFormat.M4A,0.0,3.0,JoinFadeCurve.EQUAL_POWER)
        assertEquals(listOf(1000L,1000L),plan.appliedCrossfadesMs)
        assertEquals(20000L,plan.expectedDurationMs)
        assertEquals(AudioOutputFormat.WAV_FLOAT32,plan.outputFormat)
        assertTrue(plan.graph.contains("acrossfade=ns=48000:o=1:c1=qsin:c2=qsin"))
    }
}
