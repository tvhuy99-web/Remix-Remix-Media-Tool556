package com.aistudio.mediatool.core.media

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.nio.ByteBuffer
import java.nio.ByteOrder

class WavRecoveryTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun restoresLegacyZeroHeaderAndTrimsIncompleteFrame() {
        val file = temp.newFile("record.wav")
        val pcm = ByteArray(13) { (it + 1).toByte() }
        file.writeBytes(ByteArray(WavHeader.HEADER_SIZE) + pcm)
        assertEquals(12L, WavRecovery.repair(file))
        val repaired = file.readBytes()
        assertArrayEquals(pcm.copyOf(12), repaired.copyOfRange(44, 56))
        assertEquals(12, ByteBuffer.wrap(repaired).order(ByteOrder.LITTLE_ENDIAN).getInt(40))
        assertEquals(48, ByteBuffer.wrap(repaired).order(ByteOrder.LITTLE_ENDIAN).getInt(4))
    }

    @Test fun repairIsIdempotentAndSupportsInitialValidHeader() {
        val file = temp.newFile("new.wav")
        file.writeBytes(WavHeader.create(0, 44100, 2, 16) + ByteArray(16))
        assertEquals(16L, WavRecovery.repair(file))
        val first = file.readBytes()
        assertEquals(16L, WavRecovery.repair(file))
        assertArrayEquals(first, file.readBytes())
    }

    @Test fun refusesForeignFormatWithoutModifyingOriginal() {
        val file = temp.newFile("foreign.wav")
        val before = WavHeader.create(8, 48000, 2, 16) + ByteArray(8)
        file.writeBytes(before)
        assertTrue(runCatching { WavRecovery.repair(file) }.isFailure)
        assertArrayEquals(before, file.readBytes())
    }

    @Test fun alignedSizeFitsRiffLimit() {
        assertEquals(0L, WavRecovery.maxAlignedPcmBytes % 4)
        assertTrue(WavRecovery.maxAlignedPcmBytes <= WavHeader.MAX_PCM_BYTES)
    }
}
