package com.aistudio.mediatool

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aistudio.mediatool.core.spatial.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.abs
import kotlin.math.sin
import kotlin.math.PI
import kotlin.random.Random

@RunWith(AndroidJUnit4::class)
class DiscreteSurroundHrtfTest {
    private val rate=48000
    private val block=512
    private val frames=block*12+17
    private val base=SoundstageConfig(mode=SoundstageMode.FULL_MIX,customSofaPath=HrtfSelection.STEAM_DEFAULT,
        roomPreset=AcousticRoomPreset.OFF,roomWet=0f,auxEffect=SpatialAuxEffect.OFF,
        preserveBass=false,surroundPreserveBass=false,distanceM=1f,widthPercent=0f)
    private fun work(action:(File)->Unit) {
        val dir=File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir,
            "surround-"+UUID.randomUUID()).apply { check(mkdirs()) }
        try { action(dir) } finally { dir.deleteRecursively() }
    }
    private fun write(file:File,pcm:FloatArray):File {
        val b=ByteBuffer.allocate(pcm.size*4).order(ByteOrder.LITTLE_ENDIAN)
        pcm.forEach { b.putFloat(it) };file.writeBytes(b.array());return file
    }
    private fun read(file:File):FloatArray {
        val b=ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(b.remaining()/4){b.float}
    }
    private fun signal(seed:Int):FloatArray {
        val r=Random(seed)
        return FloatArray(frames){(r.nextFloat()-.5f)*.04f}
    }
    private fun isolated(channels:Int,ch:Int,signal:FloatArray):FloatArray =
        FloatArray(frames*channels).apply { for(i in 0 until frames) this[i*channels+ch]=signal[i] }

    private fun offline(dir:File,pcm:FloatArray,channels:Int,mask:Int,cfg:SoundstageConfig=base):FloatArray {
        val src=write(File(dir,"source.f32"),pcm)
        val out=File(dir,"output.f32")
        RealtimeSpatialBridge.renderFile(src,out,cfg,inputChannels=channels,channelMask=mask,flushTail=false)
        return read(out)
    }
    private fun live(pcm:FloatArray,channels:Int,mask:Int,cfg:SoundstageConfig=base,yaw:Float=0f):FloatArray {
        return RealtimeSpatialBridge.createSession(rate,block,sofaPath=cfg.customSofaPath,channelMask=mask).use { session ->
            session.updateParams(cfg);session.reset()
            if(yaw!=0f) session.updateListenerOrientation(yaw,0f)
            val latency=session.latencyFrames()
            val result=FloatArray(((frames+latency+block-1)/block)*block*2)
            val input=FloatArray(block*channels);val output=FloatArray(block*2)
            for(pos in 0 until result.size/2 step block) {
                input.fill(0f)
                val n=minOf(block,(frames-pos).coerceAtLeast(0))
                if(n>0) pcm.copyInto(input,0,pos*channels,(pos+n)*channels)
                output.fill(Float.NaN)
                session.processInterleaved(input,output,block,channels)
                assertTrue(output.all { it.isFinite() })
                output.copyInto(result,pos*2)
            }
            result.copyOfRange(latency*2,(latency+frames)*2)
        }
    }
    private fun parity(label:String,a:FloatArray,b:FloatArray) {
        val d=SpatialQualityMetrics.compare(a,b)
        assertTrue("$label $d",d.relativeRmsError<=.02 && abs(d.levelDeltaDb)<=.15 && d.correlation>=.999)
    }

    @Test fun everyFullRangeChannelMatchesItsIndependentSofaDirection()=work { dir ->
        val cases=listOf(0xFC to floatArrayOf(-30f,30f,0f,Float.NaN,-135f,135f),
            0x183C to floatArrayOf(-30f,30f,0f,Float.NaN,-110f,110f),
            0x18FC to floatArrayOf(-30f,30f,0f,Float.NaN,-150f,150f,-90f,90f))
        val sig=signal(8)
        val monoAsLeft=isolated(2,0,sig)
        for((mask,angles) in cases) for(ch in angles.indices) {
            if(ch==3) continue
            val expected=offline(dir,monoAsLeft,2,0,base.copy(azimuthDeg=angles[ch]))
            val actual=offline(dir,isolated(angles.size,ch,sig),angles.size,mask)
            parity("mask=$mask ch=$ch angle=${angles[ch]}",expected,actual)
        }
    }

    @Test fun bothEnginesKeepIndependentSideBackAndPreviewExportParity()=work { dir ->
        for(sofa in listOf(HrtfSelection.STEAM_DEFAULT,null)) {
            val cfg=base.copy(customSofaPath=sofa,roomWet=0f)
            for((mask,channels) in listOf(0xFC to 6,0x183C to 6,0x18FC to 8)) {
                val sig=signal(12)
                val front=offline(dir,isolated(channels,0,sig),channels,mask,cfg)
                val back=offline(dir,isolated(channels,4,sig),channels,mask,cfg)
                val diff=SpatialQualityMetrics.compare(front,back)
                assertTrue("Front/back collapsed: $diff",diff.relativeRmsError>.08)
                if(channels==8) {
                    val side=offline(dir,isolated(channels,6,sig),channels,mask,cfg)
                    assertTrue("Back/side collapsed",SpatialQualityMetrics.compare(back,side).relativeRmsError>.08)
                }
                val pcm=FloatArray(frames*channels){i->.004f*sin(2*PI*(300+i%channels*170)*(i/channels)/rate).toFloat()}
                parity("preview/export $mask $sofa",offline(dir,pcm,channels,mask,cfg),live(pcm,channels,mask,cfg))
            }
        }
    }

    @Test fun lfeIsCenteredAndAttenuatesHighFrequenciesAndRetainsEof()=work { dir ->
        fun tone(hz:Int)=FloatArray(frames){i->(.05*sin(2*PI*hz*i/rate)).toFloat()}
        val low=offline(dir,isolated(8,3,tone(60)),8,0x18FC)
        val high=offline(dir,isolated(8,3,tone(4000)),8,0x18FC)
        val l=SpatialQualityMetrics.measure(low,block,frames)
        val h=SpatialQualityMetrics.measure(high,block,frames)
        assertTrue(l.energy>1e-8 && h.energy<l.energy*.001)
        for(i in 0 until frames) assertEquals(low[2*i],low[2*i+1],1e-7f)
        val src=write(File(dir,"eof.f32"),FloatArray(frames*8).apply { this[(frames-1)*8+3]=.1f })
        val out=File(dir,"tail.f32")
        RealtimeSpatialBridge.renderFile(src,out,base,inputChannels=8,channelMask=0x18FC,flushTail=true)
        val tail=read(out)
        assertTrue(tail.size/2>frames+rate/50)
        assertTrue(SpatialQualityMetrics.measure(tail,frames,tail.size/2).energy>1e-12)
    }

    @Test fun headTrackingRotatesWholeBedAndSuperpositionPreservesPhase()=work { dir ->
        val sig=signal(17)
        val source=isolated(8,2,sig)
        val head=base.copy(motionMode=SoundstageMotionMode.HEAD_TRACKING)
        val rotated=live(source,8,0x18FC,head,yaw=90f)
        val reference=offline(dir,isolated(2,0,sig),2,0,base.copy(azimuthDeg=-90f))
        parity("head rotation",reference,rotated)
        val signals=List(8){signal(it+20)}
        val full=FloatArray(frames*8){i->signals[i%8][i/8]}
        val mixed=offline(dir,full,8,0x18FC)
        val sum=FloatArray(mixed.size)
        repeat(8){ch->
            val part=offline(dir,isolated(8,ch,signals[ch]),8,0x18FC)
            for(i in sum.indices) sum[i]+=part[i]
        }
        parity("eight-channel signed superposition",sum,mixed)
    }
}
