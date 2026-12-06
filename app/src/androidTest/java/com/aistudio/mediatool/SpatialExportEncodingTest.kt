package com.aistudio.mediatool

import android.net.Uri
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aistudio.mediatool.core.analysis.AudioAnalysisEngine
import com.aistudio.mediatool.core.media.AudioOutputFormat
import com.aistudio.mediatool.core.media.OwnedFfmpeg
import com.aistudio.mediatool.core.spatial.SoundstageExportFormat
import com.aistudio.mediatool.core.spatial.SpatialExportFilters
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Validate actual encoded containers through the new analyzer, not filename extensions. */
@RunWith(AndroidJUnit4::class)
class SpatialExportEncodingTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun losslessSpatialFormatsKeepRequestedBitDepthAndFrameCount() = runBlocking {
        val dir=File(context.cacheDir,"spatial-encoding-"+UUID.randomUUID()).apply { check(mkdirs()) }
        try {
            val frames=48_000
            val data=ByteBuffer.allocate(frames*8).order(ByteOrder.LITTLE_ENDIAN)
            repeat(frames) { i ->
                data.putFloat((.08*sin(2*PI*733*i/48_000)).toFloat())
                data.putFloat((.05*sin(2*PI*997*i/48_000)).toFloat())
            }
            val raw=File(dir,"input.f32").apply { writeBytes(data.array()) }
            val expected=listOf(
                Triple(SoundstageExportFormat.WAV16,"pcm_s16le",16),
                Triple(SoundstageExportFormat.WAV,"pcm_s24le",24),
                Triple(SoundstageExportFormat.WAV_FLOAT32,"pcm_f32le",32),
                Triple(SoundstageExportFormat.FLAC16,"flac",16),
                Triple(SoundstageExportFormat.FLAC,"flac",24),
            )
            for((selection,codec,bits) in expected) {
                val format=SpatialExportFilters.resolveFormat(selection,AudioOutputFormat.MP3)
                val file=File(dir,"${selection.name}.${format.extension}")
                val filter=SpatialExportFilters.finalChain(null,format)
                val args=SpatialExportFilters.codecArgs(selection,format,128_000)
                val result=OwnedFfmpeg.execute("-y -f f32le -ar 48000 -ac 2 -i \"${raw.path}\" -af \"$filter\" $args \"${file.path}\"")
                assertTrue(result.allLogsAsString,ReturnCode.isSuccess(result.returnCode))
                val report=withTimeout(60_000L) { AudioAnalysisEngine.analyze(context,Uri.fromFile(file)) {} }
                assertEquals(codec,report.source.codec)
                assertEquals(bits,report.source.bits)
                assertEquals(48_000,report.source.sampleRate)
                assertEquals(2,report.source.channels)
                assertEquals(frames.toLong(),report.frames)
                assertEquals(0L,report.overScaleSamples)
                assertTrue(report.samplePeakDbfs != null)
                InstrumentationRegistry.getInstrumentation().sendStatus(2,Bundle().apply {
                    putString("spatial_quality","${selection.name}: codec=$codec,bits=$bits,frames=${report.frames},peak=${report.truePeakDbtp}")
                })
            }
        } finally { dir.deleteRecursively() }
    }
}
