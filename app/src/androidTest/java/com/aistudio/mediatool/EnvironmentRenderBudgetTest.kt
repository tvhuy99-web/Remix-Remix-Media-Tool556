package com.aistudio.mediatool

import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Debug
import android.os.PowerManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aistudio.mediatool.core.spatial.HrtfSelection
import com.aistudio.mediatool.core.spatial.environment.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.sin

/** Unpaced render smoke benchmark, not AudioTrack underrun or sustained thermal testing. */
@RunWith(AndroidJUnit4::class)
class EnvironmentRenderBudgetTest {
    @Test fun identicalGeometryAndGainDoNotRepeatSimulation() {
        val source = EnvironmentSource(0, "Stationary", 1.5f, 2f, gain = .5f)
        val cfg = AcousticEnvironmentConfig(sources = listOf(source))
        checkNotNull(SteamAudioEnvironmentBridge.create(maxSources = 1, simulationThreads = 3)).use { bridge ->
            assertTrue(bridge.applyConfig(cfg, runSync = true))
            val before = LongArray(4)
            val after = LongArray(4)
            assertTrue(bridge.readSimulationStats(before))
            repeat(3) {
                assertTrue(bridge.updateRoomGeometry(cfg.room, cfg.surfaces, cfg.walls))
                bridge.updateSource(source.copy(gain = .35f))
                bridge.updateListenerPose(cfg.listener.copy(yawDeg = 70f))
                bridge.runSimulationSync()
            }
            assertTrue(bridge.readSimulationStats(after))
            assertEquals(before[0], after[0])
            assertEquals(before[2], after[2])
            bridge.updateListenerPose(cfg.listener.copy(x = .5f))
            bridge.runSimulationSync()
            assertTrue(bridge.readSimulationStats(after))
            assertTrue(after[0] > before[0] && after[2] > before[2])
        }
    }

    @Test fun sixSourceRoomReportsRenderBudgetAtEveryQualityTier() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val power = context.getSystemService(Context.POWER_SERVICE) as PowerManager
        val frames = 512
        val rate = 48_000
        val sources = (0 until 6).map { i ->
            EnvironmentSource(i, "Fixture $i", if (i % 2 == 0) -1.4f else 1.4f, -1.5f + (i / 2) * 1.5f, gain = .25f)
        }
        for (tier in EnvironmentQualityTier.entries) {
            val beforePss = Debug.getPss()
            val bridge = checkNotNull(SteamAudioEnvironmentBridge.create(
                sampleRate = rate, frameSize = frames, maxSources = 6, maxOrder = tier.reflectionCapacityOrder,
                maxDurationSec = 2.5f, sofaPath = HrtfSelection.STEAM_DEFAULT, qualityTier = tier,
            ))
            bridge.use {
                assertEquals(tier.fullConvolution, bridge.isFullConvolution())
                assertTrue(bridge.applyConfig(AcousticEnvironmentConfig(
                    listener = ListenerPose(x = 0f, y = 0f),
                    sources = sources,
                    options = EnvironmentSimulationOptions(qualityTier = tier),
                ), runSync = true))
                val field = checkNotNull(bridge.readAmbisonicsDiagnostics())
                assertEquals(tier.ambisonicsOrder, field.activeOrder)
                assertEquals(tier.reflectionCapacityChannels, field.capacityChannels)
                assertEquals(tier.ambisonicsChannels, field.simulatedChannels)
                bridge.resetAudioState()
                val input = FloatArray(6 * frames)
                val output = FloatArray(frames * 2)
                val times = LongArray(256)
                var energy = 0.0
                var peak = 0f
                repeat(32 + times.size) { block ->
                    for (source in 0 until 6) for (i in 0 until frames) {
                        input[source*frames+i] = (.025 * sin(2 * PI * (223 + source * 137) * (block*frames+i) / rate)).toFloat()
                    }
                    if (block % 8 == 0) bridge.updateListenerPose(ListenerPose(
                        x = (.15 * sin(block / 18.0)).toFloat(), y = 0f, yawDeg = (15 * sin(block / 24.0)).toFloat()))
                    val start = System.nanoTime()
                    assertTrue(bridge.processMultiSourcePlanar(input, 6, output, frames))
                    val elapsed = System.nanoTime() - start
                    if (block >= 32) times[block - 32] = elapsed
                    for (value in output) {
                        assertTrue(value.isFinite() && abs(value) <= 1.000001f)
                        energy += value.toDouble() * value
                        peak = maxOf(peak, abs(value))
                    }
                }
                assertTrue("Room must render nonzero energy", energy > 1e-8)
                val budget = 1e9 * frames / rate
                val sorted = times.sortedArray()
                fun pct(p: Double) = sorted[(ceil(p * sorted.size).toInt()-1).coerceIn(0, sorted.lastIndex)] / 1e6
                val misses = times.count { it > budget }
                val thermal = if (Build.VERSION.SDK_INT >= 29) power.currentThermalStatus else -1
                val message = "tier=${tier.name},full_convolution=${bridge.isFullConvolution()},order=${field.activeOrder},ir_channels=${field.simulatedChannels},capacity_channels=${field.capacityChannels},sources=6,blocks=${times.size},p50_ms=${pct(.50)},p95_ms=${pct(.95)},p99_ms=${pct(.99)},max_ms=${sorted.last()/1e6},deadline_ms=${budget/1e6},misses=$misses,pss_before_kib=$beforePss,pss_live_kib=${Debug.getPss()},thermal=$thermal,peak=$peak"
                InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString("spatial_quality", message) })
            }
        }
    }
}
