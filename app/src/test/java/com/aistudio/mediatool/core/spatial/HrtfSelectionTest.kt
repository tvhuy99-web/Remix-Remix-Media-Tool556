package com.aistudio.mediatool.core.spatial

import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.*
import org.junit.Test

class HrtfSelectionTest {
    @Test fun defaultTokenIsDistinctFromLegacyAndFiles() {
        assertNotEquals(null, HrtfSelection.STEAM_DEFAULT)
        assertFalse(HrtfSelection.isFile(null))
        assertFalse(HrtfSelection.isFile(HrtfSelection.STEAM_DEFAULT))
        assertNull(HrtfSelection.environmentPath(HrtfSelection.STEAM_DEFAULT))
        assertNull(HrtfSelection.environmentPath(null))
    }

    @Test fun contentAddressedFilesAreCheckedAtAdmission() {
        val root = createTempDir(prefix = "hrtf-selection-")
        try {
            val dir = File(root, "hrtf_library_v1").apply { mkdirs() }
            val source = File(dir, "source.sofa")
            RandomAccessFile(source, "rw").use {
                it.setLength(2048)
                it.write(byteArrayOf(0x89.toByte(),0x48,0x44,0x46,0x0d,0x0a,0x1a,0x0a))
            }
            val file = File(dir, SofaFileChecks.sha256(source) + ".sofa")
            assertTrue(source.renameTo(file))
            assertEquals(file.absolutePath, HrtfSelection.environmentPath(file.absolutePath))
            RandomAccessFile(file, "rw").use { it.seek(1024); it.writeByte(42) }
            try { HrtfSelection.requireUsable(file.absolutePath); fail("modified data accepted") }
            catch (_: IllegalArgumentException) {}
        } finally { root.deleteRecursively() }
    }
}
