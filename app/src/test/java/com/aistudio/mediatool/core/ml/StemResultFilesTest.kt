package com.aistudio.mediatool.core.ml

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class StemResultFilesTest {
    @get:Rule val temp = TemporaryFolder()
    @Test fun namedRolesAreIndependentOfOrderingAndMissingFilesAreRejected() {
        val vocals = temp.newFile("vocals").apply { writeText("v") }
        val music = temp.newFile("music").apply { writeText("m") }
        val named = linkedMapOf("music" to music.absolutePath, "vocals" to vocals.absolutePath)
        assertEquals(vocals, StemResultFiles.restore(named, emptyList(), false)?.vocalsFile)
        vocals.delete()
        assertNull(StemResultFiles.restore(named, emptyList(), false))
    }

    @Test fun legacyFourStemMissingVocalsDoesNotShiftRoles() {
        val paths = listOf("vocals", "music", "drums", "bass", "other")
            .map { temp.newFile(it).apply { writeText(it) } }
        assertEquals(paths[2], StemResultFiles.restore(emptyMap(), paths.map { it.absolutePath }, true)?.drumsFile)
        paths.first().delete()
        assertNull(StemResultFiles.restore(emptyMap(), paths.map { it.absolutePath }, true))
        assertNull(StemResultFiles.restore(emptyMap(), paths.drop(1).map { it.absolutePath }, true))
        assertNull(StemResultFiles.restore(emptyMap(), paths.map { it.absolutePath }, false))
    }
}
