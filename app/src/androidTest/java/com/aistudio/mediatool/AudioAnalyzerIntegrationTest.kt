package com.aistudio.mediatool

import android.net.Uri
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aistudio.mediatool.core.analysis.AudioAnalysisEngine
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlin.math.PI
import kotlin.math.sin

@RunWith(AndroidJUnit4::class)
class AudioAnalyzerIntegrationTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private fun createFixture():File {
        val rate=48000
        val frames=rate*4
        val dataBytes=frames*6
        val header=ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put("RIFF".toByteArray(Charsets.US_ASCII));putInt(36+dataBytes)
            put("WAVEfmt ".toByteArray(Charsets.US_ASCII));putInt(16)
            putShort(1.toShort());putShort(2.toShort());putInt(rate);putInt(rate*6)
            putShort(6.toShort());putShort(24.toShort())
            put("data".toByteArray(Charsets.US_ASCII));putInt(dataBytes)
        }.array()
        val file=File.createTempFile("analyzer_fixture_",".wav",File(context.cacheDir,"results").apply{mkdirs()})
        file.outputStream().buffered().use { out ->
            out.write(header)
            val block=ByteArray(6)
            repeat(frames){ i ->
                // Two seconds of tone, then two seconds of silence. Known rails.
                val value=when(i){
                    1234 -> 8388607
                    1235 -> -8388608
                    else -> if(i<rate*2) (sin(2*PI*1000*i/rate)*838860.0).toInt() else 0
                }
                for(c in 0..1)for(b in 0..2)block[c*3+b]=(value shr (8*b)).toByte()
                out.write(block)
            }
        }
        return file
    }
    private fun digest(file:File)=MessageDigest.getInstance("SHA-256").digest(file.readBytes())

    @Test fun analyzeFileAndSafWithoutChangingOriginal() = runBlocking {
        val file=createFixture()
        try {
            val original=digest(file)
            val local=withTimeout(60_000L) { AudioAnalysisEngine.analyze(context,Uri.fromFile(file)) {} }
            val content=FileProvider.getUriForFile(context,"${context.packageName}.provider",file)
            val saf=withTimeout(60_000L) { AudioAnalysisEngine.analyze(context,content) {} }
            assertEquals(192000L,local.frames)
            assertEquals(24,local.source.bits)
            assertEquals(4L,local.fullScaleSamples)
            assertEquals(0L,local.overScaleSamples)
            assertEquals(1234L,local.findings.fullScaleRegions.single().startFrame)
            assertEquals(1236L,local.findings.fullScaleRegions.single().endFrame)
            assertEquals(1235L,local.peakFrame)
            assertTrue(local.findings.quietRegions.single().endFrame==192000L)
            assertEquals(1.0,local.correlation!!,1e-10)
            assertEquals(local.frames,saf.frames)
            assertEquals(local.fullScaleSamples,saf.fullScaleSamples)
            assertEquals(local.integratedLufs!!,saf.integratedLufs!!,0.001)
            assertEquals(local.truePeakDbtp!!,saf.truePeakDbtp!!,0.001)
            assertArrayEquals(original,digest(file))
        } finally {file.delete()}
    }
}
