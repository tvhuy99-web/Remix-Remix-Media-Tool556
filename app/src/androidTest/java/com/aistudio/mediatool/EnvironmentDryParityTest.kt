package com.aistudio.mediatool

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aistudio.mediatool.core.spatial.HrtfSelection
import com.aistudio.mediatool.core.spatial.SpatialQualityMetrics
import com.aistudio.mediatool.core.spatial.environment.*
import java.io.File
import kotlin.math.abs
import kotlin.random.Random
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Compare static direct-only native Float32, not hardware output or stochastic IRs. */
@RunWith(AndroidJUnit4::class)
class EnvironmentDryParityTest {
    private fun render(slots: Int, index: Int, lazy: Int, signal: FloatArray,
                       tier: EnvironmentQualityTier = EnvironmentQualityTier.HIGH_FIDELITY): FloatArray {
        val frames = 512
        val device = EnvironmentAudioPlayer.PlacedAudioDevice("fixture",index,"Speaker",
            1.2f,1.8f,1.4f,File("unused"),signal.size.toLong(),gain=.6f,radiusM=.3f)
        val room = RoomDimensions()
        val src = EnvironmentMixPolicy.source(device,index,true,room)
        val sources = (0 until slots).map {
            if(it == index) src else src.copy(index=it,active=false,gain=0f)
        }
        val options = EnvironmentSimulationOptions(qualityTier=tier,
            enableReflections=false,enableOcclusion=false,enableTransmission=false,enableAirAbsorption=false)
        val bridge = checkNotNull(SteamAudioEnvironmentBridge.create(
            sampleRate=48_000,frameSize=frames,maxSources=slots,maxOrder=tier.reflectionCapacityOrder,maxDurationSec=2.5f,
            sofaPath=HrtfSelection.STEAM_DEFAULT,lazyMusicSlots=lazy,qualityTier=tier))
        bridge.use {
            assertTrue(it.prepareSourceReflection(index))
            assertTrue(it.applyConfig(AcousticEnvironmentConfig(room=room,sources=sources,
                listener=ListenerPose(x=0f,y=-1f),options=EnvironmentMixPolicy.options(options)),runSync=true))
            it.resetAudioState()
            val input = FloatArray(slots*frames)
            val output = FloatArray(frames*2)
            repeat(16) { assertTrue(bridge.processMultiSourcePlanar(input,slots,output,frames)) }
            val blocks = signal.size / frames + 32
            val pcm = FloatArray(blocks*frames*2)
            repeat(blocks) { block ->
                input.fill(0f)
                if(block < signal.size/frames) signal.copyInto(input,index*frames,block*frames,(block+1)*frames)
                assertTrue(bridge.processMultiSourcePlanar(input,slots,output,frames))
                output.copyInto(pcm,block*frames*2)
            }
            return pcm
        }
    }

    @Test fun liveSlotAndCompactOfflineSlotPreserveDrySignal() {
        val random=Random(881)
        val signal=FloatArray(512*8) { (random.nextFloat()-.5f)*.08f }
        val live=render(6,4,6,signal)
        val offline=render(1,0,0,signal)
        val diff=SpatialQualityMetrics.compare(live,offline)
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("spatial_quality","environment_dry_live_vs_compact=$diff")
        })
        assertTrue("Dry output mismatch: $diff",diff.relativeRmsError <= .02)
        assertTrue(abs(diff.levelDeltaDb)<=.15 && abs(diff.ildDeltaDb)<=.15 && diff.correlation>=.999)
    }

    @Test fun ultraDoesNotChangeTheDirectHrtfOrPropagationPath() {
        val random = Random(882)
        val signal = FloatArray(512*8) { (random.nextFloat()-.5f)*.08f }
        val high = render(1,0,0,signal,EnvironmentQualityTier.HIGH_FIDELITY)
        val ultra = render(1,0,0,signal,EnvironmentQualityTier.ULTRA_OFFLINE)
        val diff = SpatialQualityMetrics.compare(high,ultra)
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("spatial_quality", "hoa3_dry_vs_hoa2=$diff")
        })
        assertTrue("Direct sound changed with HOA capacity: $diff", diff.relativeRmsError <= .02)
        assertTrue(abs(diff.levelDeltaDb)<=.15 && abs(diff.ildDeltaDb)<=.15 && diff.correlation>=.999)
    }
}
