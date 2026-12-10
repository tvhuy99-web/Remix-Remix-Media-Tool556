package com.aistudio.mediatool.core.spatial.environment

import com.aistudio.mediatool.core.spatial.HeadphoneEqProfile
import com.aistudio.mediatool.core.MediaResourceManager
import com.aistudio.mediatool.core.spatial.HrtfSelection
import java.io.Closeable
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/**
 * Thread-safe JNI bridge to the native Steam Audio 3D Acoustic Environment Engine
 * (`steam_audio_environment_jni.cpp` + `libphonon.so`).
 */
class SteamAudioEnvironmentBridge private constructor(
    initialHandle: Long,
    val sampleRate: Int,
    val frameSize: Int,
    val maxSources: Int,
) : Closeable {

    private val handleRef = AtomicLong(initialHandle)
    private val lifetime = ReentrantReadWriteLock()
    private val renderLock = Any()
    private var resourceLease: Closeable? = null
    private val telemetryScratch = FloatArray(12)

    val isOpen: Boolean
        get() = handleRef.get() != 0L

    fun applyConfig(config: AcousticEnvironmentConfig, runSync: Boolean = false): Boolean =
        applyConfig(config, runSync, null)

    internal fun applyConfig(config: AcousticEnvironmentConfig, runSync: Boolean, plan: EnvironmentReflectionPlan?): Boolean {
        return lifetime.write {
            val h = handleRef.get()
            if (h == 0L || !updateSimulationOptions(config.options, plan)) return false

            val safeRoom = config.room.sanitized()
            val ok = nativeSetRoomGeometry(
                handle = h,
                widthX = safeRoom.widthX,
                lengthY = safeRoom.lengthY,
                heightZ = safeRoom.heightZ,
                surfaceMaterials42 = config.surfaces.toPackedFloatArray(),
                wallObstaclesFlat = WallObstacle.packAll(config.walls, safeRoom),
            )
            if (!ok) return false

            updateListenerPose(config.listener.clampedTo(safeRoom))
            config.sources.take(maxSources).forEach { src ->
                updateSource(src.clampedTo(safeRoom))
            }
            if (runSync) {
                nativeRunSimulationSync(h)
            }
            return true
        }
    }

    fun updateRoomGeometry(
        room: RoomDimensions,
        surfaces: RoomSurfaceMaterials,
        walls: List<WallObstacle> = emptyList(),
    ): Boolean {
        return lifetime.read {
            val h = handleRef.get()
            if (h == 0L) return false
            val safeRoom = room.sanitized()
            return nativeSetRoomGeometry(
                handle = h,
                widthX = safeRoom.widthX,
                lengthY = safeRoom.lengthY,
                heightZ = safeRoom.heightZ,
                surfaceMaterials42 = surfaces.toPackedFloatArray(),
                wallObstaclesFlat = WallObstacle.packAll(walls, safeRoom),
            )
        }
    }

    fun updateListenerPose(pose: ListenerPose) {
        lifetime.read {
            val h = handleRef.get()
            if (h == 0L) return
            nativeSetListenerPose(h, pose.x, pose.y, pose.z, pose.yawDeg, pose.pitchDeg, pose.rollDeg)
        }
    }

    fun updateSource(source: EnvironmentSource) {
        lifetime.read {
            val h = handleRef.get()
            if (h == 0L || source.index !in 0 until maxSources) return
            nativeSetSourceSpec(
                handle = h,
                sourceIndex = source.index,
                x = source.x,
                y = source.y,
                z = source.z,
                radiusM = source.radiusM,
                gain = source.gain,
                directivityWeight = source.directivityWeight,
                directivityPower = source.directivityPower,
                yawDeg = source.yawDeg,
                pitchDeg = source.pitchDeg,
                active = source.active,
            )
        }
    }

    fun updateSimulationOptions(options: EnvironmentSimulationOptions): Boolean =
        updateSimulationOptions(options, null)

    internal fun updateSimulationOptions(options: EnvironmentSimulationOptions, plan: EnvironmentReflectionPlan?): Boolean = lifetime.write {
            val h = handleRef.get()
            if (h == 0L) return false
            val q = options.qualityTier
            nativeSetQuality(
                handle = h,
                numRays = q.numRays,
                numBounces = plan?.numBounces ?: q.numBounces,
                durationSec = plan?.durationSec ?: q.durationSec,
                ambisonicsOrder = q.ambisonicsOrder,
                occlusionSamples = q.occlusionSamples,
                numTransmissionRays = q.numTransmissionRays,
                hybridTransitionSec = q.hybridTransitionSec,
                hybridOverlap = q.hybridOverlap,
                directMix = options.directMix,
                reflectionsMix = options.reflectionsMix,
                enableOcclusion = options.enableOcclusion,
                enableTransmission = options.enableTransmission,
                enableAirAbsorption = options.enableAirAbsorption,
                enableReflections = options.enableReflections,
                fullConvolution = q.fullConvolution,
                enableDoppler = options.enableDoppler,
                allowIrResize = plan != null,
            )
    }

    fun isFullConvolution(): Boolean = lifetime.read {
        val h = handleRef.get()
        h != 0L && nativeIsFullConvolution(h)
    }

    fun setSofaHrtf(sofaFilePath: String?): Boolean {
        return lifetime.read {
            val h = handleRef.get()
            if (h == 0L) return false
            return HrtfSelection.withPinned(sofaFilePath) {
                nativeSetSofaHrtf(h, sofaFilePath.takeIf { HrtfSelection.isFile(it) })
            }
        }
    }

    fun setHeadphoneEq(
        preampDb: Float,
        filterTypes: IntArray?,
        freqs: FloatArray?,
        gains: FloatArray?,
        qs: FloatArray?,
    ) {
        lifetime.read {
            val h = handleRef.get()
            if (h == 0L) return
            nativeSetHeadphoneEq(h, preampDb, filterTypes, freqs, gains, qs)
        }
    }

    fun setHeadphoneEq(eq: HeadphoneEqProfile) {
        if (eq.bands.isEmpty()) {
            setHeadphoneEq(0f, null, null, null, null)
            return
        }
        setHeadphoneEq(
            preampDb = eq.preampDb,
            filterTypes = eq.bands.map { it.type.nativeCode }.toIntArray(),
            freqs = eq.bands.map { it.freqHz }.toFloatArray(),
            gains = eq.bands.map { it.gainDb }.toFloatArray(),
            qs = eq.bands.map { it.q }.toFloatArray(),
        )
    }

    fun runSimulationSync() {
        lifetime.read {
            val h = handleRef.get()
            if (h != 0L) nativeRunSimulationSync(h)
        }
    }

    fun runDirectSimulationSync() {
        lifetime.read {
            val h = handleRef.get()
            if (h != 0L) nativeRunDirectSimulationSync(h)
        }
    }

    fun resetAudioState() {
        lifetime.write {
            val h = handleRef.get()
            if (h != 0L) nativeResetAudioState(h)
        }
    }

    fun processStereoInterleaved(
        stereoIn: FloatArray,
        stereoOut: FloatArray,
        numFrames: Int,
    ): Boolean {
        return lifetime.read {
            synchronized(renderLock) {
            val h = handleRef.get()
            if (h == 0L) return false
            return nativeProcessStereoInterleaved(h, stereoIn, stereoOut, numFrames)
            }
        }
    }

    /**
     * Renders up to [maxSources] independent mono sources packed planarly in [planarInputs]
     * (`sourceCount * numFrames` floats: `[src0[0..N-1], src1[0..N-1], ...]`) to binaural stereo.
     */
    fun processMultiSourcePlanar(
        planarInputs: FloatArray,
        sourceCount: Int,
        stereoOut: FloatArray,
        numFrames: Int,
    ): Boolean {
        return lifetime.read {
            synchronized(renderLock) {
            val h = handleRef.get()
            if (h == 0L) return false
            return nativeProcessMultiSourcePlanar(h, planarInputs, sourceCount, stereoOut, numFrames)
            }
        }
    }

    /**
     * Flushes the room's natural reflection/reverb tail by feeding silence (for offline export).
     */
    fun processTail(stereoOut: FloatArray, numFrames: Int): Boolean {
        return lifetime.read {
            synchronized(renderLock) {
            val h = handleRef.get()
            if (h == 0L) return false
            return nativeProcessTail(h, stereoOut, numFrames)
            }
        }
    }

    @Synchronized
    fun readSourceTelemetry(sourceIndex: Int): SourceAcousticTelemetry? {
        return lifetime.read {
            val h = handleRef.get()
            if (h == 0L || sourceIndex !in 0 until maxSources) return null
            if (!nativeGetSourceTelemetry(h, sourceIndex, telemetryScratch)) return null
            return SourceAcousticTelemetry(
                sourceIndex = sourceIndex,
                distanceMeters = telemetryScratch[0],
                distanceAttenuation = telemetryScratch[1],
                occlusionFactor = telemetryScratch[2],
                transmissionLow = telemetryScratch[3],
                transmissionMid = telemetryScratch[4],
                transmissionHigh = telemetryScratch[5],
                airAbsorptionLow = telemetryScratch[6],
                airAbsorptionMid = telemetryScratch[7],
                airAbsorptionHigh = telemetryScratch[8],
                rt60LowSeconds = telemetryScratch[9],
                rt60MidSeconds = telemetryScratch[10],
                rt60HighSeconds = telemetryScratch[11],
            )
        }
    }

    override fun close() {
        lifetime.write {
            val h = handleRef.getAndSet(0L)
            if (h != 0L) try { nativeDestroy(h) } finally {
                resourceLease?.close()
                resourceLease = null
            }
        }
    }

    /** Prepare full-resolution reflection state before publishing a music source. */
    fun prepareSourceReflection(index: Int): Boolean = lifetime.read {
        val h = handleRef.get()
        h != 0L && index in 0 until maxSources && nativePrepareSourceReflection(h, index)
    }

    internal fun readSimulationStats(output: LongArray): Boolean = lifetime.read {
        val h = handleRef.get()
        h != 0L && output.size >= 4 && nativeReadSimulationStats(h, output)
    }

    fun hasPendingTail(): Boolean = lifetime.read {
        val h = handleRef.get()
        h != 0L && nativeHasPendingTail(h)
    }

    fun hasSourceTail(index: Int): Boolean = lifetime.read {
        val h = handleRef.get()
        h != 0L && index in 0 until maxSources && nativeHasSourceTail(h, index)
    }

    fun limiterLatencyFrames(): Int = lifetime.read {
        val h = handleRef.get()
        if (h == 0L) 0 else nativeLimiterLatencyFrames(h)
    }

    private external fun nativeHasPendingTail(handle: Long): Boolean
    private external fun nativeHasSourceTail(handle: Long, index: Int): Boolean
    private external fun nativeLimiterLatencyFrames(handle: Long): Int
    private external fun nativeProcessingLatencyFrames(handle: Long): Int
    private external fun nativeResetSourcePropagation(handle: Long, index: Int): Boolean

    /** A deliberate seek invalidates only this source's in-flight input, not room reverb. */
    fun resetSourcePropagation(index: Int): Boolean = lifetime.read {
        val h = handleRef.get()
        h != 0L && nativeResetSourcePropagation(h, index)
    }

    /** Remove only fixed DSP latency from export, never the physical distance delay. */
    fun processingLatencyFrames(): Int = lifetime.read {
        val h = handleRef.get()
        if (h == 0L) 0 else nativeProcessingLatencyFrames(h)
    }

    private external fun nativeReadSimulationStats(handle: Long, output: LongArray): Boolean

    private external fun nativePrepareSourceReflection(handle: Long, index: Int): Boolean

    private external fun nativeCreate(
        sampleRate: Int,
        frameSize: Int,
        maxSources: Int,
        maxOrder: Int,
        maxDurationSec: Float,
        sofaPath: String?,
        lazyMusicSlots: Int,
        fullConvolution: Boolean,
        simulationThreads: Int,
        dspThreads: Int,
    ): Long

    private external fun nativeDestroy(handle: Long)

    private external fun nativeSetRoomGeometry(
        handle: Long,
        widthX: Float,
        lengthY: Float,
        heightZ: Float,
        surfaceMaterials42: FloatArray,
        wallObstaclesFlat: FloatArray,
    ): Boolean

    private external fun nativeSetListenerPose(
        handle: Long,
        x: Float,
        y: Float,
        z: Float,
        yawDeg: Float,
        pitchDeg: Float,
        rollDeg: Float,
    )

    private external fun nativeSetSourceSpec(
        handle: Long,
        sourceIndex: Int,
        x: Float,
        y: Float,
        z: Float,
        radiusM: Float,
        gain: Float,
        directivityWeight: Float,
        directivityPower: Float,
        yawDeg: Float,
        pitchDeg: Float,
        active: Boolean,
    )

    private external fun nativeSetQuality(
        handle: Long,
        numRays: Int,
        numBounces: Int,
        durationSec: Float,
        ambisonicsOrder: Int,
        occlusionSamples: Int,
        numTransmissionRays: Int,
        hybridTransitionSec: Float,
        hybridOverlap: Float,
        directMix: Float,
        reflectionsMix: Float,
        enableOcclusion: Boolean,
        enableTransmission: Boolean,
        enableAirAbsorption: Boolean,
        enableReflections: Boolean,
        fullConvolution: Boolean,
        enableDoppler: Boolean,
        allowIrResize: Boolean,
    ): Boolean

    private external fun nativeIsFullConvolution(handle: Long): Boolean
    private external fun nativeSetReflectionMixerForTest(handle: Long, enabled: Boolean): Boolean
    internal fun setReflectionMixerForTest(enabled: Boolean): Boolean = lifetime.write {
        val h = handleRef.get()
        h != 0L && nativeSetReflectionMixerForTest(h, enabled)
    }

    private external fun nativeSetParallelDspForTest(handle: Long, enabled: Boolean): Boolean
    internal fun setParallelDspForTest(enabled: Boolean): Boolean = lifetime.write {
        val h = handleRef.get()
        h != 0L && nativeSetParallelDspForTest(h, enabled)
    }

    private external fun nativeReadDspWorkerIds(handle: Long, output: IntArray): Int
    internal fun dspWorkerIds(): IntArray = lifetime.read {
        val h = handleRef.get()
        if (h == 0L) return@read IntArray(0)
        val ids = IntArray(3)
        ids.copyOf(nativeReadDspWorkerIds(h, ids).coerceIn(0, ids.size))
    }

    private external fun nativeReadDspStats(handle: Long, output: LongArray): Boolean
    internal fun readDspStats(output: LongArray): Boolean = lifetime.read {
        require(output.size >= 12)
        val h = handleRef.get()
        h != 0L && nativeReadDspStats(h, output)
    }

    private external fun nativeSetAmbisonicsDiagnosticCapture(handle: Long, enabled: Boolean)
    private external fun nativeReadAmbisonicsDiagnostics(handle: Long, index: Int, output: FloatArray): Boolean

    internal data class AmbisonicsDiagnostics(
        val activeOrder: Int, val capacityOrder: Int, val capacityChannels: Int,
        val simulatedChannels: Int, val irFrames: Int, val decodedOrder: Int, val thirdOrderPeak: Float,
    )

    internal fun captureAmbisonicsDiagnostics(enabled: Boolean) = lifetime.read {
        val h = handleRef.get()
        if (h != 0L) nativeSetAmbisonicsDiagnosticCapture(h, enabled)
    }

    internal fun readAmbisonicsDiagnostics(index: Int = 0): AmbisonicsDiagnostics? = lifetime.read {
        val h = handleRef.get()
        val out = FloatArray(7)
        if (h == 0L || !nativeReadAmbisonicsDiagnostics(h, index, out)) null
        else AmbisonicsDiagnostics(out[0].toInt(), out[1].toInt(), out[2].toInt(),
            out[3].toInt(), out[4].toInt(), out[5].toInt(), out[6])
    }

    private external fun nativeSetSofaHrtf(handle: Long, sofaPath: String?): Boolean

    private external fun nativeSetHeadphoneEq(
        handle: Long,
        preampDb: Float,
        filterTypes: IntArray?,
        freqs: FloatArray?,
        gains: FloatArray?,
        qs: FloatArray?,
    )

    private external fun nativeRunSimulationSync(handle: Long)
    private external fun nativeRunDirectSimulationSync(handle: Long)
    private external fun nativeResetAudioState(handle: Long)

    private external fun nativeProcessStereoInterleaved(
        handle: Long,
        stereoIn: FloatArray,
        stereoOut: FloatArray,
        numFrames: Int,
    ): Boolean

    private external fun nativeProcessMultiSourcePlanar(
        handle: Long,
        planarInputs: FloatArray,
        sourceCount: Int,
        stereoOut: FloatArray,
        numFrames: Int,
    ): Boolean

    private external fun nativeProcessTail(
        handle: Long,
        stereoOut: FloatArray,
        numFrames: Int,
    ): Boolean

    private external fun nativeGetSourceTelemetry(
        handle: Long,
        sourceIndex: Int,
        outTelemetry12: FloatArray,
    ): Boolean

    companion object {
        @Volatile
        private var nativeLoaded = false

        @Synchronized
        fun ensureNativeLoaded(): Boolean {
            if (nativeLoaded) return true
            return try {
                System.loadLibrary("phonon")
                System.loadLibrary("mediatool_spatial")
                nativeLoaded = true
                true
            } catch (_: UnsatisfiedLinkError) {
                false
            }
        }

        fun create(
            sampleRate: Int = 48000,
            frameSize: Int = 512,
            maxSources: Int = 2,
            maxOrder: Int = EnvironmentQualityTier.MAX_AMBISONICS_ORDER,
            maxDurationSec: Float = 2.5f,
            sofaPath: String? = null,
            lazyMusicSlots: Int = 0,
            qualityTier: EnvironmentQualityTier = EnvironmentQualityTier.MOBILE_BALANCED,
            simulationThreads: Int = 2,
            dspThreads: Int = 1,
        ): SteamAudioEnvironmentBridge? {
            if (maxOrder !in 1..EnvironmentQualityTier.MAX_AMBISONICS_ORDER ||
                qualityTier.ambisonicsOrder > maxOrder || !maxDurationSec.isFinite() ||
                qualityTier.durationSec > maxDurationSec) return null
            if (simulationThreads !in 2..4 || dspThreads !in 1..4) return null
            if (!ensureNativeLoaded()) return null
            val bridge = SteamAudioEnvironmentBridge(0L, sampleRate, frameSize, maxSources)
            val handle = HrtfSelection.withPinned(sofaPath) {
                MediaResourceManager.createNativeSession {
                    bridge.nativeCreate(sampleRate, frameSize, maxSources, maxOrder, maxDurationSec,
                        sofaPath.takeIf { HrtfSelection.isFile(it) }, lazyMusicSlots, qualityTier.fullConvolution, simulationThreads, dspThreads)
                }
            }
            if (handle == 0L) return null
            bridge.handleRef.set(handle)
            bridge.resourceLease = MediaResourceManager.registerNativeSession()
            if (!bridge.updateSimulationOptions(EnvironmentSimulationOptions(qualityTier = qualityTier))) {
                bridge.close()
                return null
            }
            return bridge
        }
    }
}
