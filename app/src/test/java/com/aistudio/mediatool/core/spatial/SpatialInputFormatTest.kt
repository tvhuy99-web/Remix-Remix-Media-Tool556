package com.aistudio.mediatool.core.spatial

import org.junit.Assert.*
import org.junit.Test

class SpatialInputFormatTest {
    @Test fun sourceRateAndChannelsArePreserved() {
        for (rate in listOf(44_100, 48_000, 96_000, 192_000)) {
            for (channels in listOf(2, 6, 8)) {
                val format = SpatialInputFormat(rate, channels)
                assertEquals(channels, format.engineChannels)
                assertEquals("-ac $channels -ar $rate", format.ffmpegDecodeArgs())
            }
        }
    }

    @Test fun monoUsesUnityDuplication() {
        val format = SpatialInputFormat(44_100, 1)
        assertEquals(2, format.engineChannels)
        assertEquals("-af \"pan=stereo|c0=c0|c1=c0\" -ac 2 -ar 44100", format.ffmpegDecodeArgs())
    }

    @Test fun unsupportedFormatIsRejected() {
        for (channels in listOf(0, 3, 4, 5, 7, 9)) {
            assertFalse(SpatialInputFormat.supports(channels, 48_000))
        }
        assertFalse(SpatialInputFormat.supports(2, 4_000))
        assertFalse(SpatialInputFormat.supports(2, 384_000))
    }
}
