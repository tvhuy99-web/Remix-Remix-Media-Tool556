package com.aistudio.mediatool

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aistudio.mediatool.core.MediaCachePins
import com.aistudio.mediatool.core.spatial.*
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HrtfLibraryDeletionTest {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val score = HrtfCalibrationScoring.Summary(6, 30.0, .5, 10.0, 3.5, 4.0, .65)
    private val ref = "a".repeat(64)
    private val finalist = "b".repeat(64)
    private fun profile() = HrtfProfile.fromResult("Test", HrtfTrialPlayer.RouteSnapshot(12,4,5,"Test"),
        HrtfCalibrationSession.Result(ref,finalist,score,score,
            HrtfCalibrationScoring.Decision(false,0,6,0.0),28,17))

    @Test fun activePinnedAndEitherProfileReferenceCannotBeDeleted() = runBlocking {
        val root = File(context.cacheDir,"hrtf-delete-" + UUID.randomUUID()).apply { mkdirs() }
        try {
            val dir = File(root,"library").apply { mkdirs() }
            val store = HrtfProfileStore(File(root,"profiles.json"))
            val a = File(dir,"$ref.sofa").apply { writeText("fixture") }
            val b = File(dir,"$finalist.sofa").apply { writeText("fixture") }
            var active: String? = a.path
            val library = HrtfLibrary(context,dir,store) { active }
            assertTrue(runCatching { library.delete(ref) }.isFailure)
            active = null
            assertTrue(runCatching { library.delete(ref, a.path) }.isFailure)
            MediaCachePins.pin(a)
            try { assertTrue(runCatching { library.delete(ref) }.isFailure) }
            finally { MediaCachePins.unpin(a) }
            val profile = profile()
            store.save(profile)
            assertTrue(runCatching { library.delete(ref) }.isFailure)
            assertTrue(runCatching { library.delete(finalist) }.isFailure)
            assertTrue(a.isFile && b.isFile)
            store.delete(profile.id)
            assertTrue(library.delete(ref))
            assertTrue(library.delete(finalist))
            assertFalse(a.exists() || b.exists())
        } finally { root.deleteRecursively() }
    }

    @Test fun corruptProfileDatabaseNeverAuthorizesDeletion() = runBlocking {
        val root = File(context.cacheDir,"hrtf-delete-corrupt-" + UUID.randomUUID()).apply { mkdirs() }
        try {
            val dir = File(root,"library").apply { mkdirs() }
            val storeFile = File(root,"profiles.json").apply { writeText("corrupt") }
            val a = File(dir,"$ref.sofa").apply { writeText("fixture") }
            val library = HrtfLibrary(context,dir,HrtfProfileStore(storeFile)) { null }
            assertTrue(runCatching { library.delete(ref) }.isFailure)
            assertTrue(a.isFile)
            assertEquals("corrupt",storeFile.readText())
        } finally { root.deleteRecursively() }
    }
}
