package com.aistudio.mediatool

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aistudio.mediatool.core.spatial.HrtfSelection
import com.aistudio.mediatool.core.spatial.RealtimeSpatialBridge
import com.aistudio.mediatool.core.spatial.SoundstageConfig
import com.aistudio.mediatool.core.spatial.environment.SteamAudioEnvironmentBridge
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class HrtfEngineIntegrationTest {
    @Test fun explicitSteamDefaultIsLoadedBySingleAndMultiEngines() {
        val path = HrtfSelection.STEAM_DEFAULT
        val cfg = SoundstageConfig(customSofaPath = path, roomWet = 0f)
        val input = FloatArray(1024).apply { this[1020] = .1f }
        val out = FloatArray(1024)
        RealtimeSpatialBridge.createSession(48_000, 512, sofaPath = path).use { session ->
            assertTrue(session.isSofaLoaded())
            session.updateParams(cfg)
            session.reset()
            val idleDrainBudget = session.drainFrames()
            session.processInterleaved(input, out, 512)
            assertTrue("Final input exceeds precomputed drain budget", idleDrainBudget >= session.drainFrames())
            assertTrue(out.all { it.isFinite() })
            assertTrue(session.drainFrames() >= session.latencyFrames())
        }
        RealtimeSpatialBridge.createMultiSession(48_000, 1, 512, path).use { session ->
            assertTrue(session.isSofaLoaded())
            session.updateGlobal(cfg)
            session.reset()
            val idleDrainBudget = session.drainFrames()
            session.processMultiInterleaved(input, out, 512)
            assertTrue("Final input exceeds precomputed drain budget", idleDrainBudget >= session.drainFrames())
            assertTrue(out.all { it.isFinite() })
            assertTrue(session.drainFrames() >= session.latencyFrames())
        }
        val env = checkNotNull(SteamAudioEnvironmentBridge.create(sofaPath = path))
        env.use { assertTrue(it.isOpen) }
    }

    @Test fun missingFileIsNeverReplacedWithDefault() {
        val missing = "/nonexistent/test-hrtf.sofa"
        assertTrue(runCatching { RealtimeSpatialBridge.createSession(48_000, sofaPath = missing).close() }.isFailure)
        assertTrue(runCatching { RealtimeSpatialBridge.createMultiSession(48_000, 1, sofaPath = missing).close() }.isFailure)
        assertTrue(runCatching { SteamAudioEnvironmentBridge.create(sofaPath = missing)?.close() }.isFailure)
    }
}
