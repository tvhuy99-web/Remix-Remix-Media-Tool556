package com.aistudio.mediatool.core

import org.junit.Assert.*
import org.junit.Test
import java.nio.file.Files

class SpatialResourceBudgetTest {
    @Test fun float32EstimatesUseUncompressedFrames() {
        assertEquals(23_040_000L, SpatialStorageBudget.pcmBytes(60_000L, 2))
        assertEquals(11_520_000L, SpatialStorageBudget.pcmBytes(60_000L, 1))
        assertEquals(16L, SpatialStorageBudget.framesBytes(2L))
        assertTrue(SpatialStorageBudget.exportBytes(48_000L, 0.5f) >
            SpatialStorageBudget.exportBytes(48_000L, 1f))
    }

    @Test fun cachePinProtectsChildrenAndParentUntilLastRelease() {
        val root = Files.createTempDirectory("spatial-cache-pin").toFile()
        val active = root.resolve("active").apply { mkdirs() }
        val pcm = active.resolve("music.f32").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        val sibling = root.resolve("old").apply { writeText("old") }
        MediaCachePins.pin(active)
        MediaCachePins.pin(active)
        try {
            assertFalse(MediaCachePins.deleteIfUnpinned(pcm))
            assertFalse(MediaCachePins.deleteIfUnpinned(root, recursively = true))
            assertTrue(MediaCachePins.deleteIfUnpinned(sibling))
            MediaCachePins.unpin(active)
            assertTrue(MediaCachePins.isPinned(pcm))
            MediaCachePins.unpin(active)
            assertTrue(MediaCachePins.deleteIfUnpinned(active, recursively = true))
        } finally {
            MediaCachePins.unpin(active)
            MediaCachePins.unpin(active)
            root.deleteRecursively()
        }
    }
}
