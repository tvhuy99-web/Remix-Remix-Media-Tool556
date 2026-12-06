package com.aistudio.mediatool

import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aistudio.mediatool.core.spatial.*
import com.aistudio.mediatool.core.spatial.environment.SteamAudioEnvironmentBridge
import com.aistudio.mediatool.core.spatial.environment.EnvironmentQualityTier
import java.io.File
import org.junit.Assert.*
import org.junit.Assume.assumeNotNull
import org.junit.Test
import org.junit.runner.RunWith

/** Optional trusted measured SOFA, staged in the debug app by the ADB runner. */
@RunWith(AndroidJUnit4::class)
class HrtfSofaFixtureTest {
    @Test fun actualSofaPassesSdkAndAllProductionEngines() {
        val name = InstrumentationRegistry.getArguments().getString("sofaFixture")
        assumeNotNull(name)
        require(checkNotNull(name).matches(Regex("[a-f0-9]{32}\\.sofa")))
        val file = File(InstrumentationRegistry.getInstrumentation().targetContext.filesDir, "spatial_quality/$name")
        SofaFileChecks.requireContainer(file)
        for (rate in SofaNativeProbe.rates) {
            assertNull("SDK rejected supplied SOFA at $rate Hz", SofaNativeProbe.checkRate(file, rate, rate == 48_000))
        }
        val specs = HrtfDirection.standard.map { HrtfTrialSpec(it, HrtfStimulus.BROADBAND, 125) }
        val clips = specs.chunked(HrtfTrialSignals.MAX_BATCH).flatMap { HrtfTrialNative.renderBatch(file, it) }
        val matched = HrtfTrialSignals.matchLevels(clips)
        matched.forEach {
            val metric = SpatialQualityMetrics.measure(it)
            assertTrue(metric.leftEnergy > 1e-10 && metric.rightEnergy > 1e-10)
            assertTrue(metric.peak <= HrtfTrialSignals.peakLimit + 1e-6)
        }
        RealtimeSpatialBridge.createSession(48_000, sofaPath = file.absolutePath).use { assertTrue(it.isSofaLoaded()) }
        RealtimeSpatialBridge.createMultiSession(48_000, 2, sofaPath = file.absolutePath).use { assertTrue(it.isSofaLoaded()) }
        checkNotNull(SteamAudioEnvironmentBridge.create(maxSources = 1, sofaPath = file.absolutePath,
            qualityTier = EnvironmentQualityTier.ULTRA_OFFLINE)).use {
            assertTrue(it.isOpen)
            assertTrue(it.isFullConvolution())
            val field = checkNotNull(it.readAmbisonicsDiagnostics())
            assertEquals(3, field.activeOrder)
            assertEquals(16, field.capacityChannels)
        }
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("spatial_quality", "SOFA sha256=${SofaFileChecks.sha256(file)}; 14 directions; orders 1-3; all three engines admitted")
        })
    }
}
