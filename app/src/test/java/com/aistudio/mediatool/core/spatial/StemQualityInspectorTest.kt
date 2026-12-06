package com.aistudio.mediatool.core.spatial

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class StemQualityInspectorTest {
    private fun write(dir: File, name: String, pcm: FloatArray): File {
        val b = ByteBuffer.allocate(pcm.size*4).order(ByteOrder.LITTLE_ENDIAN)
        pcm.forEach { b.putFloat(it) }
        return File(dir,name).apply { writeBytes(b.array()) }
    }

    @Test fun detectsExactReconstructionAndOppositePhaseWithoutMutatingFiles() = runBlocking {
        val dir = kotlin.io.path.createTempDirectory("stem-check").toFile()
        try {
            val rng = Random(7)
            val a = FloatArray(96000*2) { rng.nextFloat()*.2f-.1f }
            val b = FloatArray(a.size) { -a[it]*.5f }
            val ref = FloatArray(a.size) { a[it]+b[it] }
            val fa = write(dir,"a",a); val fb = write(dir,"b",b)
            val before = fa.readBytes()
            val result = StemQualityInspector.inspect(listOf(fa,fb),write(dir,"ref",ref))
            assertEquals(0L,result.durationSpreadFrames)
            assertEquals(-1.0,result.pairs.single().correlation!!,1e-7)
            assertEquals(0.0,result.reconstruction!!.relativeRmsError!!,1e-7)
            assertEquals(1.0,result.reconstruction.correlation!!,1e-7)
            assertEquals(0,result.stableLagFrames!!)
            assertArrayEquals(before,fa.readBytes())
        } finally { dir.deleteRecursively() }
    }

    @Test fun detectsDelayAndLengthDifferenceButRejectsInvalidPcm() = runBlocking {
        val dir = kotlin.io.path.createTempDirectory("stem-check").toFile()
        try {
            val rng = Random(11)
            // Broadband but band-limited enough for the coarse decimator;
            // exact integer refinement must recover a non-multiple of 24.
            val memory = FloatArray(2)
            val original = FloatArray(144000*2) { i ->
                val ch=i%2
                memory[ch]=.85f*memory[ch]+(rng.nextFloat()*.2f-.1f)
                memory[ch]
            }
            val shifted = FloatArray(original.size+274)
            original.copyInto(shifted,274)
            val silent = FloatArray(48000*2)
            val files = listOf(write(dir,"shifted",shifted),write(dir,"silent",silent))
            val report = StemQualityInspector.inspect(files,write(dir,"ref",original))
            assertEquals(96137L,report.durationSpreadFrames)
            assertEquals(1,report.silentTracks)
            assertEquals(137,report.stableLagFrames!!)
            val invalid = write(dir,"bad",floatArrayOf(Float.NaN,0f))
            try { StemQualityInspector.inspect(listOf(invalid)); fail("Invalid PCM accepted") }
            catch (_: IllegalArgumentException) {}
        } finally { dir.deleteRecursively() }
    }
}
