package com.aistudio.mediatool

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aistudio.mediatool.core.spatial.HrtfCalibrationScoring
import com.aistudio.mediatool.core.spatial.HrtfCalibrationSession
import com.aistudio.mediatool.core.spatial.HrtfProfile
import com.aistudio.mediatool.core.spatial.HrtfProfileStore
import com.aistudio.mediatool.core.spatial.HrtfTrialPlayer
import java.io.File
import java.util.UUID
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HrtfProfileStoreTest {
    private val score = HrtfCalibrationScoring.Summary(6, 30.0, 0.5, 10.0, 3.5, 4.0, .65)
    private val better = score.copy(angularError = 10.0, score = .8)
    private val sofaId = "a".repeat(64)
    private val route = HrtfTrialPlayer.RouteSnapshot(12, 4, 5, "Test headset")
    private fun result(recommend: Boolean) = HrtfCalibrationSession.Result(
        null, sofaId, score, better, HrtfCalibrationScoring.Decision(recommend, 5, 6, .15), 28, 17)

    @Test fun profilesSurviveReloadAndDeletionNeverDeletesSofa() = runBlocking {
        val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "profile-test-" + UUID.randomUUID()).apply { mkdirs() }
        try {
            val file = File(dir, "profiles.json")
            val sofa = File(dir, "$sofaId.sofa").apply { writeText("test fixture") }
            val a = HrtfProfile.fromResult("Wired", route, result(true))
            val b = HrtfProfile.fromResult("Bluetooth", route.copy(id = 44), result(false))
            assertEquals(sofaId, a.sofaId)
            assertNull(b.sofaId)
            assertTrue(a.matches(route.copy(id = 99, mediaVolume = 2)))
            assertFalse(a.matches(route.copy(productName = "Other")))
            val store = HrtfProfileStore(file)
            assertTrue(store.load().profiles.isEmpty())
            store.save(a, select = true)
            store.save(a, select = true) // same draft retry must not create a duplicate
            assertEquals(1, store.load().profiles.size)
            assertEquals(a.id, store.load().selectedId)
            store.save(b); store.select(a.id)
            val reloaded = HrtfProfileStore(file)
            assertEquals(a.id, reloaded.load().selectedId)
            assertEquals(setOf(a,b), reloaded.load().profiles.toSet())
            reloaded.rename(a.id, "Renamed")
            assertEquals("Renamed", reloaded.load().profiles.first { it.id == a.id }.name)
            val recalibrated = HrtfProfile.fromResult("Renamed", route, result(false), previous = a)
            reloaded.save(recalibrated, replacing = true)
            assertNull(reloaded.load().selectedId)
            reloaded.select(a.id); reloaded.delete(a.id)
            assertNull(reloaded.load().selectedId)
            assertEquals(listOf(b), reloaded.load().profiles)
            assertTrue(sofa.isFile)
            assertFalse(file.readText().contains("\"mediaVolume\""))
        } finally { dir.deleteRecursively() }
    }

    @Test fun corruptStoreIsNotSilentlyOverwritten() = runBlocking {
        val dir = File(InstrumentationRegistry.getInstrumentation().targetContext.cacheDir, "profile-corrupt-" + UUID.randomUUID()).apply { mkdirs() }
        try {
            val file = File(dir, "profiles.json").apply { writeText("corrupt") }
            try { HrtfProfileStore(file).save(HrtfProfile.fromResult("Test", route, result(true))); fail("corruption ignored") }
            catch (_: Exception) {}
            assertEquals("corrupt", file.readText())
        } finally { dir.deleteRecursively() }
    }
}
