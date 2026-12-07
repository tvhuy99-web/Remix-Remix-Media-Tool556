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

    @Test fun onlyKnownSurroundMasksAreAccepted() {
        SpatialInputFormat.requireKnownLayout(6, 0xFC)
        SpatialInputFormat.requireKnownLayout(6, 0x183C)
        SpatialInputFormat.requireKnownLayout(8, 0x18FC)
        for ((channels, mask) in listOf(6 to null, 8 to null, 6 to 0x18FC, 8 to 0xFC)) {
            try {
                SpatialInputFormat.requireKnownLayout(channels, mask)
                fail("Unexpected layout accepted")
            } catch (_: IllegalArgumentException) {}
        }
    }

    @Test fun surroundDecodeUsesExplicitIdentityMappingAndLayout() {
        val cases = listOf(Triple(0xFC,6,"5.1"),Triple(0x183C,6,"5.1(side)"),Triple(0x18FC,8,"7.1"))
        for ((mask,count,layout) in cases) {
            val map = (0 until count).joinToString("|") { "c$it=c$it" }
            assertEquals(count, SpatialInputFormat.channelsForMask(mask))
            assertEquals("-af \"pan=$layout|$map\" -channel_layout \"$layout\" -ac $count -ar 96000",
                SpatialInputFormat(96000,count,mask).ffmpegDecodeArgs())
        }
        assertNull(SpatialInputFormat.channelsForMask(0))
    }

    @Test fun unsupportedFormatIsRejected() {
        for (channels in listOf(0, 3, 4, 5, 7, 9)) {
            assertFalse(SpatialInputFormat.supports(channels, 48_000))
        }
        assertFalse(SpatialInputFormat.supports(2, 4_000))
        assertFalse(SpatialInputFormat.supports(2, 384_000))
    }
}
