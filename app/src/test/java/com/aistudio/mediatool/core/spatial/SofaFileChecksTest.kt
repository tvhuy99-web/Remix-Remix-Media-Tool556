package com.aistudio.mediatool.core.spatial

import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.*
import org.junit.Test

class SofaFileChecksTest {
    private val magic = byteArrayOf(0x89.toByte(), 0x48, 0x44, 0x46, 0x0d, 0x0a, 0x1a, 0x0a)

    @Test fun signatureAtBeginningOrUserBlockPassesContainerOnly() {
        val file = File.createTempFile("test-sofa", ".sofa")
        try {
            for (offset in listOf(0L, 512L, 2048L)) {
                RandomAccessFile(file, "rw").use {
                    it.setLength(0); it.setLength(4096); it.seek(offset); it.write(magic)
                }
                SofaFileChecks.requireContainer(file)
            }
        } finally { file.delete() }
    }
    @Test fun rejectsWrongContainerAndOversize() {
        val file = File.createTempFile("test-sofa", ".sofa")
        try {
            RandomAccessFile(file, "rw").use { it.setLength(2048); it.writeBytes("RIFF") }
            try { SofaFileChecks.requireContainer(file); fail("not SOFA") } catch (_: IllegalArgumentException) {}
            try { SofaFileChecks.requireSize(SofaFileChecks.MAX_BYTES + 1); fail("oversized") } catch (_: IllegalArgumentException) {}
        } finally { file.delete() }
    }
    @Test fun shaIsStableAndDetectsChangedBytes() {
        val file = File.createTempFile("test-sofa", ".sofa")
        try {
            file.writeText("abc")
            val id = SofaFileChecks.sha256(file)
            assertEquals("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad", id)
            assertTrue(SofaFileChecks.isId(id))
            assertFalse(SofaFileChecks.isId("../file"))
            file.appendText("x")
            assertNotEquals(id, SofaFileChecks.sha256(file))
        } finally { file.delete() }
    }
    @Test fun catalogIsUniqueAndFixedToOfficialHttpsSource() {
        assertEquals(8, HrtfCatalog.candidates.map { it.id }.toSet().size)
        assertTrue(HrtfCatalog.candidates.all { it.url.startsWith(HrtfCatalog.BASE_URL) && it.url.endsWith(".sofa") })
    }
}
