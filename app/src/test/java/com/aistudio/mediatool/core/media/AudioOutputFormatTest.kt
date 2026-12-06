package com.aistudio.mediatool.core.media

import org.junit.Assert.*
import org.junit.Test

class AudioOutputFormatTest {
    @Test fun existingSettingsRemainCompatible() {
        assertEquals(AudioOutputFormat.M4A, AudioOutputFormat.fromSettings(0, false))
        assertEquals(AudioOutputFormat.MP3, AudioOutputFormat.fromSettings(1, false))
        assertEquals(AudioOutputFormat.WAV16, AudioOutputFormat.fromSettings(2, false))
        assertEquals(AudioOutputFormat.FLAC_AUTO, AudioOutputFormat.fromSettings(3, false))
        assertEquals(AudioOutputFormat.FLAC_AUTO, AudioOutputFormat.fromSettings(0, true))
    }
    @Test fun explicitBitDepthsAndContainersAreCorrect() {
        assertEquals("-c:a pcm_s24le", AudioOutputFormat.WAV24.encodingArgs(320000))
        assertEquals("-c:a pcm_f32le", AudioOutputFormat.WAV_FLOAT32.encodingArgs(320000))
        assertEquals("-c:a flac -sample_fmt s32 -bits_per_raw_sample 24", AudioOutputFormat.FLAC24.encodingArgs(320000))
        assertEquals("wav", AudioOutputFormat.WAV_FLOAT32.extension)
        assertEquals("flac", AudioOutputFormat.FLAC24.extension)
        assertEquals(AudioOutputFormat.FLAC24, AudioOutputFormat.fromSettings(6, true))
    }
}
