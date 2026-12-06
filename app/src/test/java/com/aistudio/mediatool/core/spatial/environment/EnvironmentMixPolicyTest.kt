package com.aistudio.mediatool.core.spatial.environment

import com.aistudio.mediatool.core.spatial.environment.EnvironmentAudioPlayer.PlacedAudioDevice
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class EnvironmentMixPolicyTest {
    private fun device(slot: Int) = PlacedAudioDevice("$slot",slot,"Speaker $slot",0f,0f,1.4f,File("fixture"),512L)

    @Test fun selectionNeverSubstitutesPausedSourcesForMutedPlayingSources() {
        val a = device(0).copy(muted = true)
        val b = device(2).copy(isPlaying = false)
        assertTrue(EnvironmentMixPolicy.forExport(listOf(a,b)).isEmpty())
        assertEquals(listOf(b),EnvironmentMixPolicy.forExport(listOf(a.copy(isPlaying=false),b)))
    }

    @Test fun soloAppliesToSameEligibleSpeakersAsLiveMix() {
        val a = device(0)
        val b = device(4).copy(solo=true)
        val c = device(1).copy(isPlaying=false,solo=true)
        val d = device(3).copy(solo=true,muted=true)
        val all = listOf(a,b,c,d)
        val live = all.filter { EnvironmentMixPolicy.isAudible(it,EnvironmentMixPolicy.hasSolo(all)) }
        assertEquals(listOf(b),live)
        assertEquals(live,EnvironmentMixPolicy.forExport(all))
        assertEquals(listOf(a,b),EnvironmentMixPolicy.forExport(listOf(b.copy(solo=false),a))
            .map { if(it.slotIndex==b.slotIndex) it.copy(solo=true) else it })
    }

    @Test fun compactionDoesNotChangeAcousticSourceOrQuality() {
        val d = device(4).copy(x=1.5f,y=-1f,gain=.7f,radiusM=.4f,directivityWeight=.8f,yawDeg=40f)
        val live = EnvironmentMixPolicy.source(d,4,true,RoomDimensions())
        val offline = EnvironmentMixPolicy.source(d,0,true,RoomDimensions())
        assertEquals(live.copy(index=0),offline)
        val silent = EnvironmentMixPolicy.source(d,4,false,RoomDimensions())
        assertFalse(silent.active)
        assertEquals(0f,silent.gain,0f)
        for(tier in EnvironmentQualityTier.entries) {
            val selected = EnvironmentSimulationOptions(qualityTier=tier)
            assertEquals(selected,EnvironmentMixPolicy.options(selected))
        }
    }
}
