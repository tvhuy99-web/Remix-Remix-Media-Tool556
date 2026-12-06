package com.aistudio.mediatool.core.media

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder

class RecordingPcmFormatTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun floatWavUsesIeeeTagAndFactChunk() {
        val format = RecordingProfile.WAV_FLOAT32.pcm(false)
        val header = format.header(16)
        val buf = ByteBuffer.wrap(header).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(58,header.size)
        assertEquals(3,buf.getShort(20).toInt())
        assertEquals(4,buf.getInt(46))
        assertEquals(16,buf.getInt(54))
        val file = temp.newFile("float.wav")
        file.writeBytes(format.header(0)+ByteArray(17))
        assertEquals(16L,WavRecovery.repair(file))
        assertEquals(74L,file.length())
    }
    @Test fun oddMono24DataIsPaddedNotQuantizedAgain() {
        val format = RecordingProfile.WAV24.pcm(false)
        val buffer = ByteBuffer.allocate(9).order(ByteOrder.LITTLE_ENDIAN)
        listOf(-1f,0f,1f).forEach { format.writeSample(it,buffer) }
        val file = temp.newFile("24.wav")
        file.writeBytes(format.header(0)+buffer.array())
        assertEquals(9L,WavRecovery.repair(file))
        val saved = file.readBytes()
        assertEquals(54L,file.length())
        assertArrayEquals(buffer.array(),saved.copyOfRange(44,53))
        assertEquals(9L,WavRecovery.repair(file))
        assertArrayEquals(saved,file.readBytes())
    }
    @Test fun meterUsesCapturedSamplesAndFlacReservesTemporarySpace() {
        val meter = RecordingSignalAccumulator(2)
        meter.addFrame(floatArrayOf(0.5f,1f),0,1f)
        val level = meter.snapshot(48000,20,"test")
        assertEquals(-6.0206f,level.peakDbfs[0],0.001f)
        assertEquals(0f,level.rmsDbfs[1],0.001f)
        assertEquals(1L,level.fullScaleSamples)
        assertEquals(1L,level.frames)
        val pcm = RecordingProfile.WAV24.pcm(false)
        assertTrue(RecordingStoragePolicy.remainingPcmBytes(1_000_000_000,100_000_000,pcm,true) <
            RecordingStoragePolicy.remainingPcmBytes(1_000_000_000,100_000_000,pcm,false))
    }
}
