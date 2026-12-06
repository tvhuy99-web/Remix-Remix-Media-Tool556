package com.aistudio.mediatool.core.spatial

import com.aistudio.mediatool.core.media.AudioOutputFormat
import org.junit.Assert.*
import org.junit.Test

/** The same typed encoder contract is used by every spatial audio exporter. */
class SpatialEncodingContractTest {
    @Test fun everyExplicitFormatKeepsItsBitDepthAndCodec() {
        val formats = mapOf(
            SoundstageExportFormat.WAV to AudioOutputFormat.WAV24,
            SoundstageExportFormat.FLAC to AudioOutputFormat.FLAC24,
            SoundstageExportFormat.WAV_FLOAT32 to AudioOutputFormat.WAV_FLOAT32,
            SoundstageExportFormat.WAV16 to AudioOutputFormat.WAV16,
            SoundstageExportFormat.FLAC16 to AudioOutputFormat.FLAC16,
            SoundstageExportFormat.MP3_320 to AudioOutputFormat.MP3,
        )
        for (global in AudioOutputFormat.entries) for ((selection, expected) in formats) {
            val actual = SpatialExportFilters.resolveFormat(selection, global)
            assertEquals(expected, actual)
            val args = SpatialExportFilters.codecArgs(selection, actual, 128_000)
            assertTrue(args.startsWith(actual.codecArgs))
            if (actual.lossless) assertFalse(args.contains("-b:a"))
            else assertTrue(args.contains("-b:a 320k"))
            val chain = SpatialExportFilters.finalChain(null, actual)
            assertTrue(chain.startsWith(SpatialExportFilters.PEAK_GUARD))
            when (actual) {
                AudioOutputFormat.WAV24, AudioOutputFormat.FLAC24 -> assertTrue(chain.endsWith(SpatialExportFilters.DITHER_24))
                AudioOutputFormat.WAV16, AudioOutputFormat.FLAC16 -> assertTrue(chain.endsWith(SpatialExportFilters.DITHER_16))
                else -> assertFalse(chain.contains("dither_method"))
            }
        }
    }

    @Test fun preservesLosslessRenderRateAndNegotiatesLossyRate() {
        for (rate in listOf(44100, 48000, 96000, 192000)) {
            for (format in listOf(AudioOutputFormat.WAV24, AudioOutputFormat.WAV_FLOAT32, AudioOutputFormat.FLAC24)) {
                assertEquals(rate, SpatialExportFilters.outputRate(rate, format))
                assertTrue(SpatialExportFilters.finalChain(null, format, rate).contains("aresample=$rate"))
            }
        }
        assertEquals(48000, SpatialExportFilters.outputRate(96000, AudioOutputFormat.MP3))
        assertEquals(96000, SpatialExportFilters.outputRate(96000, AudioOutputFormat.M4A))
        assertTrue(SoundstageExporter.buildSpeedPitchAudioFilter(SoundstageConfig(pitchSemitones = 12f), 96000)!!.contains("asetrate=192000"))
    }

    @Test fun globalSettingsKeepStableFormatAndFloatDoesNotQuantize() {
        for (global in AudioOutputFormat.entries) {
            val actual = SpatialExportFilters.resolveFormat(SoundstageExportFormat.DEFAULT, global)
            assertEquals(if (global == AudioOutputFormat.FLAC_AUTO) AudioOutputFormat.FLAC24 else global, actual)
        }
        val f = AudioOutputFormat.WAV_FLOAT32
        assertEquals("-c:a pcm_f32le", SpatialExportFilters.codecArgs(SoundstageExportFormat.DEFAULT, f, 320_000))
        assertEquals(SpatialExportFilters.PEAK_GUARD, SpatialExportFilters.finalChain(null, f))
    }
}
