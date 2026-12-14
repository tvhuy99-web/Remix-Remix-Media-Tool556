package com.aistudio.mediatool.core.spatial

import com.aistudio.mediatool.core.MediaCachePins
import com.aistudio.mediatool.core.ml.SpatialStemPcm
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class SpatialPcmPipelineTest {
    @get:Rule val tmp = TemporaryFolder()

    private fun pcm(name: String, n: Int, sample: (Int) -> Float): File {
        val buf = ByteBuffer.allocate(n * 8).order(ByteOrder.LITTLE_ENDIAN)
        repeat(n) { buf.putFloat(sample(it)).putFloat(-sample(it)) }
        return tmp.newFile(name).apply { writeBytes(buf.array()) }
    }

    @Test(timeout = 10000) fun sixTracksSeekLoopToggleEofAndRestart() {
        val sizes = longArrayOf(3, 4, 1024, 8192, 9000, 10001)
        val files = sizes.mapIndexed { i, n -> pcm("t$i", n.toInt()) { if (i == 0) 1f else it.toFloat() } }
        val out = FloatArray(6 * 512 * 2)
        PcmReadAhead(files, sizes, 48000, 512, 10001).use { reader ->
            val starts = (0L..10000L step 512).toList() + listOf(0L, 7000L, 512L, 0L, 10000L)
            repeat(10) { round ->
                for ((step, start) in starts.withIndex()) {
                    val loop = (round + step / 4) % 2
                    reader.read(start, loop, out)
                    for (i in files.indices) for (j in 0 until 512) {
                        val frame = start + j
                        val expected = when {
                            frame >= 10001 -> 0f
                            i == 0 && (loop != 0 || frame < 3) -> 1f
                            frame < sizes[i] -> frame.toFloat()
                            else -> 0f
                        }
                        assertEquals(expected, out[1024*i+2*j], 0f)
                        assertEquals(-expected, out[1024*i+2*j+1], 0f)
                    }
                }
            }
        }
    }

    @Test(timeout = 5000) fun shortFileFailsRatherThanSpinning() {
        PcmReadAhead(listOf(pcm("short", 3) { 1f }), longArrayOf(4), 48000, 512, 4).use { reader ->
            assertThrows(IllegalStateException::class.java) { reader.read(0L, 0, FloatArray(1024)) }
        }
    }

    @Test fun leaseTrimsReflectedEdgesAndRetainsAdoptedFiles() = runBlocking {
        val target = File(tmp.root, "adopted")
        val n = 20001
        SpatialStemPcm(tmp.root).use { lease ->
            val mix = pcm("ref", n) { it * 2f }
            val stems = listOf("vocals", "music", "drums", "bass", "other").associateWith {
                pcm(it, n + 34) { frame -> frame - 17f }
            }
            val result = lease.take(mix, stems, 44100, 2, -6.020599913279624, 17)
            assertEquals(44100, lease.sampleRate)
            assertTrue(MediaCachePins.isPinned(lease.reference))
            assertEquals(8L*n, result.bassFile!!.length())
            assertArrayEquals(pcm("correct", n) { it.toFloat() }.readBytes(), lease.reference.readBytes())
            lease.adopt(result.vocalsFile, target)
        }
        assertArrayEquals(pcm("expected", n) { it / 2f }.readBytes(), target.readBytes())
        assertFalse(tmp.root.listFiles()!!.any { it.isDirectory })
    }

    @Test fun noGainPreservesExactBytesAndCleansAnUnconsumedLease() = runBlocking {
        val ref = pcm("input", 1201) { it / 7891f }
        val bytes = ref.readBytes()
        SpatialStemPcm(tmp.root).use { lease ->
            val stems = listOf("vocals", "music").associateWith { pcm(it, 1201) { it / 7891f } }
            val result = lease.take(ref, stems, 48000, 2, 0.0)
            assertArrayEquals(bytes, result.vocalsFile.readBytes())
            assertArrayEquals(bytes, lease.reference.readBytes())
        }
        assertEquals(0, tmp.root.listFiles()!!.size)
    }
}
