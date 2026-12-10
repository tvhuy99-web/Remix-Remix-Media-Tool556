package com.aistudio.mediatool

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import android.os.Bundle
import com.aistudio.mediatool.core.spatial.environment.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

/** Checks the actual SDK mode, idle transaction, exact capacity and late response. */
@RunWith(AndroidJUnit4::class)
class UltraConvolutionIntegrationTest {
    private val ultra = EnvironmentSimulationOptions(qualityTier = EnvironmentQualityTier.ULTRA_OFFLINE)
    private val high = ultra.copy(qualityTier = EnvironmentQualityTier.HIGH_FIDELITY)
    private val source = EnvironmentSource(0, "Impulse", 1.5f, 2f)
    private fun config(options: EnvironmentSimulationOptions) =
        AcousticEnvironmentConfig(sources = listOf(source), options = options)

    private fun assertField(bridge: SteamAudioEnvironmentBridge, tier: EnvironmentQualityTier) {
        val field = checkNotNull(bridge.readAmbisonicsDiagnostics())
        assertEquals(tier.ambisonicsOrder, field.activeOrder)
        assertEquals(tier.reflectionCapacityOrder, field.capacityOrder)
        assertEquals(tier.reflectionCapacityChannels, field.capacityChannels)
        assertEquals("SDK IR channel count", tier.ambisonicsChannels, field.simulatedChannels)
        assertEquals("SDK IR duration", (tier.durationSec * 48000).toInt(), field.irFrames)
    }

    private fun impulseAndDrain(bridge: SteamAudioEnvironmentBridge, rejectChange: Boolean = false): Pair<Int, Double> {
        val tier = if (bridge.isFullConvolution()) ultra.qualityTier else high.qualityTier
        assertField(bridge, tier)
        bridge.captureAmbisonicsDiagnostics(true)
        var thirdOrderPeak = 0f
        var sawDecodedField = false
        fun inspectField() {
            val field = checkNotNull(bridge.readAmbisonicsDiagnostics())
            assertTrue(field.thirdOrderPeak.isFinite())
            assertTrue(field.decodedOrder == 0 || field.decodedOrder == tier.ambisonicsOrder)
            sawDecodedField = sawDecodedField || field.decodedOrder == tier.ambisonicsOrder
            thirdOrderPeak = maxOf(thirdOrderPeak, field.thirdOrderPeak)
        }
        val input = FloatArray(512)
        val output = FloatArray(1024)
        repeat(16) { assertTrue(bridge.processMultiSourcePlanar(input, 1, output, 512)) }
        input[511] = .15f
        assertTrue(bridge.processMultiSourcePlanar(input, 1, output, 512))
        assertTrue(bridge.hasPendingTail())
        inspectField()
        if (rejectChange) {
            val wasUltra = bridge.isFullConvolution()
            assertFalse(bridge.updateSimulationOptions(if (wasUltra) high else ultra))
            assertEquals(wasUltra, bridge.isFullConvolution())
            assertField(bridge, tier)
        }
        var blocks = 0
        var late = 0.0
        var energy = 0.0
        while (bridge.hasPendingTail() && blocks < 30 * 48000 / 512) {
            assertTrue(bridge.processTail(output, 512))
            inspectField()
            for (v in output) {
                assertTrue(v.isFinite() && abs(v) <= 1.000001f)
                energy += v.toDouble()*v
                if (blocks >= 10) late += v.toDouble()*v
            }
            blocks++
        }
        assertFalse("Tail did not drain", bridge.hasPendingTail())
        assertTrue("Missing impulse energy", energy > 1e-12)
        assertTrue("Missing late reflections", late > 1e-14)
        assertTrue("No native Ambisonics field decoded", sawDecodedField)
        if (tier.ambisonicsOrder == 3) assertTrue("Degree-3 field is silent", thirdOrderPeak > 1e-10f)
        else assertEquals(0f, thirdOrderPeak, 0f)
        bridge.captureAmbisonicsDiagnostics(false)
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("spatial_quality", "tier=${tier.name};order=${tier.ambisonicsOrder};channels=${tier.ambisonicsChannels};third_order_peak=$thirdOrderPeak")
        })
        return blocks to late
    }

    @Test fun idleSwitchPreservesSourceAndRefusesActiveTailCut() {
        checkNotNull(SteamAudioEnvironmentBridge.create(maxSources = 1, lazyMusicSlots = 1,
            qualityTier = EnvironmentQualityTier.HIGH_FIDELITY)).use { bridge ->
            assertTrue(bridge.prepareSourceReflection(0))
            assertTrue(bridge.applyConfig(config(high), runSync = true))
            assertFalse(bridge.isFullConvolution())
            impulseAndDrain(bridge, rejectChange = true)
            assertTrue(bridge.updateSimulationOptions(ultra))
            assertTrue(bridge.isFullConvolution())
            bridge.runSimulationSync()
            val result = impulseAndDrain(bridge, rejectChange = true)
            assertTrue(bridge.updateSimulationOptions(high))
            assertFalse(bridge.isFullConvolution())
            bridge.runSimulationSync()
            impulseAndDrain(bridge)
            InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                putString("spatial_quality", "ultra_idle_switch=true;drain_blocks=${result.first};late_energy=${result.second}")
            })
        }
    }

    @Test fun directUltraCreationUsesConvolutionAndPreservesEof() {
        checkNotNull(SteamAudioEnvironmentBridge.create(maxSources = 1, qualityTier = ultra.qualityTier)).use { bridge ->
            assertTrue(bridge.isFullConvolution())
            assertTrue(bridge.applyConfig(config(ultra), runSync = true))
            val result = impulseAndDrain(bridge)
            assertTrue(result.first > 10)
        }
    }

    @Test fun adaptiveIrCanExceedOldFourSecondLimitAndResizeTransactionally() {
        val plan = EnvironmentReflectionPlan(durationSec = 5f, numBounces = 128)
        val room = RoomDimensions(widthX = 30f, lengthY = 36f, heightZ = 14f)
        val material = AcousticMaterialPreset.CONCRETE.toMaterial()
        val surfaces = RoomSurfaceMaterials(material,material,material,material,material,material)
        val roomConfig = AcousticEnvironmentConfig(room=room,surfaces=surfaces,
            sources=listOf(source),options=high)
        checkNotNull(SteamAudioEnvironmentBridge.create(maxSources=1,
            qualityTier=high.qualityTier)).use { bridge ->
            assertTrue(bridge.applyConfig(roomConfig,runSync=true))
            assertTrue(bridge.updateSimulationOptions(ultra,plan))
            assertTrue(bridge.isFullConvolution())
            val field = checkNotNull(bridge.readAmbisonicsDiagnostics())
            assertEquals(16,field.capacityChannels)
            assertEquals(16,field.simulatedChannels)
            assertEquals(240000,field.irFrames)
            val input=FloatArray(512)
            val output=FloatArray(1024)
            repeat(16) { assertTrue(bridge.processMultiSourcePlanar(input,1,output,512)) }
            input[511]=.15f
            assertTrue(bridge.processMultiSourcePlanar(input,1,output,512))
            assertTrue(bridge.hasPendingTail())
            // Reject a resize while any old convolution samples remain.
            assertFalse(bridge.updateSimulationOptions(ultra,plan.copy(durationSec=6f)))
            assertEquals(240000,checkNotNull(bridge.readAmbisonicsDiagnostics()).irFrames)
            var blocks=0
            var energy=0.0
            while(bridge.hasPendingTail() && blocks < plan.drainWatchdogSec*48000/512) {
                assertTrue(bridge.processTail(output,512))
                output.forEach { value ->
                    assertTrue(value.isFinite() && abs(value)<=1.000001f)
                    energy+=value.toDouble()*value
                }
                blocks++
            }
            assertFalse(bridge.hasPendingTail())
            assertTrue(energy>1e-12)
            assertTrue(bridge.updateSimulationOptions(high,EnvironmentReflectionPlan(2f,8)))
            assertFalse(bridge.isFullConvolution())
            assertField(bridge,high.qualityTier)
            InstrumentationRegistry.getInstrumentation().sendStatus(2,Bundle().apply {
                putString("spatial_quality","adaptive_ir_frames=${field.irFrames};drained_blocks=$blocks;energy=$energy")
            })
        }
    }

    @Test fun reflectionMixerPreservesSignedWaveformAndCompleteTail() {
        // Same SDK instance and IRs, four independent sources. No stochastic
        // resimulation between the reference and optimized render.
        val block = 512
        val count = 4
        val room = RoomDimensions(18f, 26f, 12f)
        val plaster = AcousticMaterialPreset.PLASTER.toMaterial()
        val options = ultra.copy(directMix = 0f, reflectionsMix = 1f)
        val plan = EnvironmentReflectionPlan(5f, 128)
        val cfg = AcousticEnvironmentConfig(room = room,
            surfaces = RoomSurfaceMaterials(plaster, plaster, plaster, plaster, plaster, plaster),
            sources = List(count) { i -> EnvironmentSource(i, "Source $i", -3f + i * 2f, 3f + i, gain = .35f) },
            options = options)
        checkNotNull(SteamAudioEnvironmentBridge.create(maxSources = count, maxDurationSec = plan.capacitySec,
            qualityTier = ultra.qualityTier)).use { bridge ->
            assertTrue(bridge.applyConfig(cfg, runSync = true, plan = plan))
            val rng = kotlin.random.Random(93)
            val samples = List(64) { b -> FloatArray(count * block) { i ->
                if (b == 63 && i % block == block - 1) .12f else (rng.nextFloat() - .5f) * .06f
            } }
            fun render(mixed: Boolean): Pair<FloatArray, Double> {
                assertTrue(bridge.setReflectionMixerForTest(mixed))
                val warm = FloatArray(count * block) { 1e-10f }
                val output = FloatArray(block * 2)
                // Reset would erase the SDK-owned FFT IR. Drain between A/B
                // passes, then advance all convolution histories by more than
                // the full IR with negligible nonzero PCM. No resimulation.
                val warmBlocks = ((plan.capacitySec + .5f) * 48000 / block).toInt() + 1
                repeat(warmBlocks) { assertTrue(bridge.processMultiSourcePlanar(warm, count, output, block)) }
                val pcm = ArrayList<FloatArray>()
                val start = System.nanoTime()
                samples.forEach {
                    assertTrue(bridge.processMultiSourcePlanar(it, count, output, block))
                    pcm.add(output.copyOf())
                }
                val meanMs = (System.nanoTime() - start) / 1e6 / samples.size
                assertFalse(bridge.setReflectionMixerForTest(!mixed))
                var drained = 0
                while (bridge.hasPendingTail() && drained < 30 * 48000 / block) {
                    assertTrue(bridge.processTail(output, block))
                    pcm.add(output.copyOf())
                    drained++
                }
                assertFalse("SDK tail did not finish", bridge.hasPendingTail())
                val flat = FloatArray(pcm.size * block * 2)
                pcm.forEachIndexed { index, data -> data.copyInto(flat, index * block * 2) }
                assertTrue(flat.all { it.isFinite() })
                return flat to meanMs
            }
            val (reference, legacyMs) = render(false)
            val (optimized, mixerMs) = render(true)
            val size = maxOf(reference.size, optimized.size)
            var signalEnergy = 0.0
            var errorEnergy = 0.0
            var lateEnergy = 0.0
            for (i in 0 until size) {
                val a = reference.getOrElse(i) { 0f }.toDouble()
                val b = optimized.getOrElse(i) { 0f }.toDouble()
                signalEnergy += a*a
                errorEnergy += (a-b)*(a-b)
                if (i >= 64*block*2 + 48000) lateEnergy += b*b
            }
            val error = kotlin.math.sqrt(errorEnergy / signalEnergy)
            assertTrue("No late reflections", lateEnergy > 1e-12)
            assertTrue("ReflectionMixer changed signed PCM: $error", signalEnergy > 1e-12 && error <= .002)
            InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
                putString("spatial_quality", "reflection_mixer_four_sources_5s;relative_rms=$error;legacy_ms=$legacyMs;mixer_ms=$mixerMs;reference_samples=${reference.size};optimized_samples=${optimized.size}")
            })
        }
    }

    @Test fun parallelLanesMatchSingleMixerOnSameFullIrWithHeadRotationAndTails() {
        val block = 512
        val count = 6
        val plan = EnvironmentReflectionPlan(5f, 180)
        val room = RoomDimensions(18f, 26f, 12f)
        val material = AcousticMaterialPreset.PLASTER.toMaterial()
        val cfg = AcousticEnvironmentConfig(
            room = room,
            surfaces = RoomSurfaceMaterials(material,material,material,material,material,material),
            sources = List(count) { i -> EnvironmentSource(i, "Source $i",
                -3f + 1.2f*i, 2f + i*.5f, gain = .3f) },
            options = ultra
        )
        // Same room, same SDK IRs and states for all comparisons. No position
        // changes during A/B (yaw changes do not trigger a new ray trace).
        for (threads in listOf(2,4)) {
            checkNotNull(SteamAudioEnvironmentBridge.create(maxSources = count,
                qualityTier = ultra.qualityTier, maxDurationSec = plan.capacitySec,
                simulationThreads = 2, dspThreads = threads)).use { bridge ->
                assertTrue(bridge.applyConfig(cfg, runSync = true, plan = plan))
                val field = checkNotNull(bridge.readAmbisonicsDiagnostics())
                assertEquals(16,field.simulatedChannels)
                assertEquals(240000,field.irFrames)
                val rng = kotlin.random.Random(471)
                val samples = List(96) { b -> FloatArray(count*block) { i ->
                    val source = i/block
                    // 2, 4, then 6 sources; previous sources retain their tails.
                    val active = if (b < 24) 2 else if (b < 48) 4 else 6
                    if(source >= active || (b >= 80 && source % 2 == 1)) 0f
                    else if (b == 95 && i % block == block-1) .1f
                    else (rng.nextFloat()-.5f)*.035f
                } }
                fun render(parallel:Boolean): Pair<FloatArray,LongArray> {
                    bridge.updateListenerPose(cfg.listener)
                    bridge.runSimulationSync() // snap pose; yaw-only does not regenerate IR
                    assertTrue(bridge.setParallelDspForTest(parallel))
                    val out = FloatArray(block*2)
                    val warm = FloatArray(count*block) { 1e-10f }
                    // Same consumable SDK IR in both passes, without effect
                    // Reset; advance history beyond the complete IR capacity.
                    val warmBlocks = ((plan.capacitySec + .5f)*48000/block).toInt()+1
                    repeat(warmBlocks) { assertTrue(bridge.processMultiSourcePlanar(warm,count,out,block)) }
                    val before = LongArray(12)
                    val after = LongArray(12)
                    assertTrue(bridge.readDspStats(before))
                    val chunks = ArrayList<FloatArray>()
                    val timings = LongArray(samples.size)
                    for ((index,pcm) in samples.withIndex()) {
                        if(index % 8 == 0) bridge.updateListenerPose(cfg.listener.copy(yawDeg = index*1.25f))
                        val start = System.nanoTime()
                        assertTrue(bridge.processMultiSourcePlanar(pcm,count,out,block))
                        timings[index]=System.nanoTime()-start
                        assertTrue(out.all { it.isFinite() })
                        chunks.add(out.copyOf())
                    }
                    assertTrue(bridge.readDspStats(after))
                    val parallelBlocks = after[1]-before[1]
                    if(parallel) {
                        assertTrue("No actual parallel DSP blocks",parallelBlocks>0)
                        assertTrue("Only one lane rendered",after[10]-before[10]>samples.size)
                    } else assertEquals(0L,parallelBlocks)
                    assertFalse(bridge.setParallelDspForTest(!parallel))
                    var drained = 0
                    while(bridge.hasPendingTail() && drained < plan.drainWatchdogSec*48000/block) {
                        assertTrue(bridge.processTail(out,block))
                        assertTrue(out.all { it.isFinite() })
                        chunks.add(out.copyOf())
                        drained++
                    }
                    assertFalse("Tail did not drain",bridge.hasPendingTail())
                    val flat=FloatArray(chunks.size*block*2)
                    chunks.forEachIndexed { index,pcm -> pcm.copyInto(flat,index*block*2) }
                    val times=timings.sortedArray()
                    InstrumentationRegistry.getInstrumentation().sendStatus(2,Bundle().apply {
                        putString("spatial_quality","dsp_threads=$threads;parallel=$parallel;ir_frames=${field.irFrames};parallel_blocks=$parallelBlocks;p50_ms=${times[times.size/2]/1e6};p95_ms=${times[(times.size*.95).toInt().coerceAtMost(times.lastIndex)]/1e6};drain_blocks=$drained")
                    })
                    return flat to timings
                }
                val (reference,_) = render(false)
                val (optimized,_) = render(true)
                val len=maxOf(reference.size,optimized.size)
                var maxError=0.0
                val errors=DoubleArray(2)
                val energy=DoubleArray(2)
                var refLate=0.0
                var optLate=0.0
                for(i in 0 until len) {
                    val a=reference.getOrElse(i){0f}.toDouble()
                    val b=optimized.getOrElse(i){0f}.toDouble()
                    val delta=a-b
                    errors[i%2]+=delta*delta
                    energy[i%2]+=a*a
                    maxError=maxOf(maxError,kotlin.math.abs(delta))
                    if(i >= samples.size*block*2 + 48000) { refLate+=a*a;optLate+=b*b }
                }
                for(ear in 0..1) {
                    assertTrue("No signal ear=$ear",energy[ear]>1e-12)
                    val relative=kotlin.math.sqrt(errors[ear]/energy[ear])
                    assertTrue("Signed PCM changed, threads=$threads ear=$ear error=$relative",relative<=.002)
                }
                assertTrue("Maximum sample error $maxError",maxError<=.001)
                assertTrue("Missing late energy",refLate>1e-12 && optLate>1e-12)
                assertTrue("Late reflection energy changed",kotlin.math.abs(optLate/refLate-1)<.005)
            }
        }
    }

    @Test fun hardResetRepublishesConsumedReflectionIrWithoutMovement() {
        val opts = ultra.copy(directMix = 0f, reflectionsMix = 1f)
        checkNotNull(SteamAudioEnvironmentBridge.create(maxSources = 1,
            qualityTier = ultra.qualityTier)).use { bridge ->
            assertTrue(bridge.applyConfig(config(opts),runSync=true))
            val input = FloatArray(512)
            val output = FloatArray(1024)
            fun impulseEnergy(): Double {
                input.fill(0f)
                input[0]=.15f
                assertTrue(bridge.processMultiSourcePlanar(input,1,output,512))
                var late=0.0
                var blocks=0
                while(bridge.hasPendingTail() && blocks<30*48000/512) {
                    assertTrue(bridge.processTail(output,512))
                    if(blocks>=10) for(v in output) late+=v.toDouble()*v
                    blocks++
                }
                assertFalse(bridge.hasPendingTail())
                return late
            }
            assertTrue("Initial IR silent",impulseEnergy()>1e-14)
            val before=LongArray(4)
            val after=LongArray(4)
            assertTrue(bridge.readSimulationStats(before))
            bridge.resetAudioState()
            assertTrue(bridge.readSimulationStats(after))
            assertTrue("Consumed IR was not republished",after[2]>before[2])
            assertTrue("IR lost after hard reset",impulseEnergy()>1e-14)
        }
    }

    @Test fun ultraCapacityCannotSilentlyClamp() {
        assertNull(SteamAudioEnvironmentBridge.create(maxSources = 1, maxOrder = 1,
            qualityTier = ultra.qualityTier))
        assertNull(SteamAudioEnvironmentBridge.create(maxSources = 1, maxOrder = 2,
            qualityTier = ultra.qualityTier))
        assertNull("Do not clamp an unsupported decoder order",
            SteamAudioEnvironmentBridge.create(maxSources = 1, maxOrder = 4,
                qualityTier = ultra.qualityTier))
        assertNull(SteamAudioEnvironmentBridge.create(maxSources = 1, maxDurationSec = 1.5f,
            qualityTier = ultra.qualityTier))
        for (capacity in listOf(1, 2)) {
            checkNotNull(SteamAudioEnvironmentBridge.create(maxSources = 1, maxOrder = capacity)).use { bridge ->
                val before = checkNotNull(bridge.readAmbisonicsDiagnostics())
                assertFalse(bridge.updateSimulationOptions(ultra))
                assertFalse(bridge.isFullConvolution())
                assertEquals(before.capacityOrder, checkNotNull(bridge.readAmbisonicsDiagnostics()).capacityOrder)
            }
        }
    }
}
