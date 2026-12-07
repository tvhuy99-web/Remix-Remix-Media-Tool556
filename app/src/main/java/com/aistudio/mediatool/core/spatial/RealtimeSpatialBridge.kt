package com.aistudio.mediatool.core.spatial

import java.io.Closeable
import com.aistudio.mediatool.core.MediaResourceManager
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

object RealtimeSpatialBridge {
    private val loadResult: Result<Unit> by lazy {
        runCatching {
            System.loadLibrary("mediatool_spatial")
        }
    }

    fun createSession(
        sampleRate: Int,
        frameSize: Int = DEFAULT_FRAME_SIZE,
        brirPath: String? = null,
        sofaPath: String? = null,
        channelMask: Int = 0,
    ): RealtimeSpatialSessionHandle {
        loadResult.getOrThrow()
        val selected = if (brirPath.isNullOrEmpty()) sofaPath else null
        if (!brirPath.isNullOrEmpty()) require(File(brirPath).isFile) { "Không tìm thấy BRIR đã chọn." }
        val handle = HrtfSelection.withPinned(selected) { MediaResourceManager.createNativeSession { nativeCreateSession(
            sampleRate = sampleRate.coerceAtLeast(8_000),
            frameSize = frameSize.coerceIn(128, 2_048),
            brirPath = brirPath.orEmpty(),
            sofaPath = selected.orEmpty(),
            channelMask = channelMask,
        ) } }
        check(handle != 0L) {
            if (!brirPath.isNullOrEmpty()) "Không thể nạp toàn bộ BRIR (tệp không hợp lệ hoặc thiếu tài nguyên). Không cắt đuôi vang."
            else "Không khởi tạo được phiên Không gian 3D OpenAL Soft"
        }
        val session = RealtimeSpatialSessionHandle(handle, if (!brirPath.isNullOrEmpty()) null else when(channelMask) { 0xFC, 0x183C -> 6; 0x18FC -> 8; else -> 2 })
        if (!brirPath.isNullOrEmpty() && !session.isBrirLoaded()) {
            session.close()
            error("Không nạp được BRIR đã chọn.")
        }
        if (selected != null && !session.isSofaLoaded()) {
            session.close()
            error("Không nạp được HRTF đã chọn.")
        }
        return session
    }

    fun createMultiSession(
        sampleRate: Int,
        numObjects: Int,
        frameSize: Int = DEFAULT_FRAME_SIZE,
        sofaPath: String? = null,
    ): MultiSpatialSessionHandle {
        loadResult.getOrThrow()
        val handle = HrtfSelection.withPinned(sofaPath) { MediaResourceManager.createNativeSession { nativeCreateMultiSession(
            sampleRate = sampleRate.coerceAtLeast(8_000),
            frameSize = frameSize.coerceIn(128, 2_048),
            numObjects = numObjects.coerceIn(1, 6),
            sofaPath = sofaPath.orEmpty(),
        ) } }
        check(handle != 0L) { "Không khởi tạo được phiên Không gian 3D Đa lớp" }
        val session = MultiSpatialSessionHandle(handle)
        if (sofaPath != null && !session.isSofaLoaded()) {
            session.close()
            error("Không nạp được HRTF đã chọn.")
        }
        return session
    }

    internal fun prepareRenderCancellation() {
        loadResult.getOrThrow()
        nativeSetRenderCancelled(false)
    }

    fun cancelActiveRender() {
        if (loadResult.isSuccess) {
            nativeSetRenderCancelled(true)
        }
    }

    fun renderFile(
        inputPcm: File,
        outputPcm: File,
        config: SoundstageConfig,
        brirPath: String? = null,
        inputChannels: Int = 2,
        sampleRate: Int = 48_000,
        frameSize: Int = DEFAULT_FRAME_SIZE,
        flushTail: Boolean = true,
        isStreamingPipe: Boolean = false,
        resetCancellation: Boolean = true,
        channelMask: Int = 0,
    ) {
        loadResult.getOrThrow()
        if (resetCancellation) nativeSetRenderCancelled(false)
        require(inputPcm.exists() && (isStreamingPipe || (inputPcm.isFile && inputPcm.length() >= 8L))) {
            "PCM đầu vào không hợp lệ"
        }
        outputPcm.parentFile?.mkdirs()
        outputPcm.delete()
        val v = config.normalized()
        if (inputChannels > 2 && brirPath.isNullOrEmpty()) SpatialInputFormat.requireKnownLayout(inputChannels, channelMask)
        val eq = HeadphoneEqParser.resolveWithTone(v.headphoneEqPreset, v.customEqPath, v.bassBoostDb, v.trebleBoostDb)
        if (v.mode == SoundstageMode.BRIR_ROOM || !brirPath.isNullOrEmpty()) {
            require(!brirPath.isNullOrEmpty() && File(brirPath).isFile) { "Không tìm thấy BRIR đã chọn; không xuất bằng engine khác." }
        }
        val ok = HrtfSelection.withPinned(if (brirPath.isNullOrEmpty()) v.customSofaPath else null) { nativeRenderFile(
            inputPath = inputPcm.absolutePath,
            outputPath = outputPcm.absolutePath,
            brirPath = brirPath.orEmpty(),
            sofaPath = if (brirPath.isNullOrEmpty()) v.customSofaPath.orEmpty() else "",
            inputChannels = inputChannels,
            channelMask = if (inputChannels > 2) channelMask else 0,
            sampleRate = sampleRate,
            frameSize = frameSize,
            enabled = v.enabled,
            widthPercent = v.widthPercent,
            elevationDeg = v.elevationDeg,
            azimuthDeg = v.azimuthDeg,
            distanceM = v.distanceM,
            roomPreset = v.roomPreset.ordinal,
            roomWet = v.roomWet,
            preserveBass = v.effectivePreserveBass(inputChannels > 2 && brirPath.isNullOrEmpty()),
            sourceRadiusM = v.sourceRadiusM,
            reverbDecayScale = v.reverbDecayScale,
            reverbBrightness = v.reverbBrightness,
            motionMode = v.motionMode.ordinal,
            motionSpeedHz = v.motionSpeedHz,
            externalization = v.externalization,
            auxEffect = v.auxEffect.ordinal,
            auxEffectMix = v.auxEffectMix,
            brirSurroundUpmix = v.brirSurroundUpmix,
            brirWet = v.brirWet,
            eqPreampDb = eq.preampDb,
            eqTypes = eq.bands.map { it.type.nativeCode }.toIntArray(),
            eqFreqs = eq.bands.map { it.freqHz }.toFloatArray(),
            eqGains = eq.bands.map { it.gainDb }.toFloatArray(),
            eqQs = eq.bands.map { it.q }.toFloatArray(),
            flushTail = flushTail,
        ) }
        if (!ok || !outputPcm.isFile || outputPcm.length() == 0L || outputPcm.length() % 8L != 0L) {
            outputPcm.delete()
            error(if (!brirPath.isNullOrEmpty()) "Không thể render toàn bộ BRIR; không xuất bản bị cắt hoặc thay thế." else "Không thể render Không gian 3D ra tệp")
        }
    }

    fun renderMultiFiles(
        inputPcmFiles: List<File>,
        layers: List<SoundstageLayer>,
        outputPcm: File,
        config: SoundstageConfig,
        sampleRate: Int = 48_000,
        frameSize: Int = DEFAULT_FRAME_SIZE,
        flushTail: Boolean = true,
        resetCancellation: Boolean = true,
    ) {
        val v = config.normalized()
        renderCustomObjects(
            inputPcmFiles = inputPcmFiles,
            poses = layers.map { v.poseFor(it) },
            outputPcm = outputPcm,
            config = v,
            sampleRate = sampleRate,
            frameSize = frameSize,
            flushTail = flushTail,
            resetCancellation = resetCancellation,
        )
    }

    fun renderCustomObjects(
        inputPcmFiles: List<File>,
        poses: List<LayerSpatialPose>,
        outputPcm: File,
        config: SoundstageConfig,
        sampleRate: Int = 48_000,
        frameSize: Int = DEFAULT_FRAME_SIZE,
        flushTail: Boolean = true,
        resetCancellation: Boolean = true,
    ) {
        loadResult.getOrThrow()
        if (resetCancellation) nativeSetRenderCancelled(false)
        require(inputPcmFiles.isNotEmpty() && inputPcmFiles.size == poses.size) {
            "Danh sách tệp loa/lớp đầu vào không hợp lệ"
        }
        outputPcm.parentFile?.mkdirs()
        outputPcm.delete()
        val v = config.normalized()
        val normPoses = poses.map { it.normalized() }
        val eq = HeadphoneEqParser.resolveWithTone(v.headphoneEqPreset, v.customEqPath, v.bassBoostDb, v.trebleBoostDb)
        val ok = HrtfSelection.withPinned(v.customSofaPath) { nativeRenderMultiFiles(
            inputPaths = inputPcmFiles.map { it.absolutePath }.toTypedArray(),
            outputPath = outputPcm.absolutePath,
            sofaPath = v.customSofaPath.orEmpty(),
            sampleRate = sampleRate,
            frameSize = frameSize,
            enabled = v.enabled,
            roomPreset = v.roomPreset.ordinal,
            roomWet = v.roomWet,
            preserveBass = v.effectivePreserveBass(),
            sourceRadiusM = v.sourceRadiusM,
            reverbDecayScale = v.reverbDecayScale,
            reverbBrightness = v.reverbBrightness,
            motionMode = v.motionMode.ordinal,
            motionSpeedHz = v.motionSpeedHz,
            externalization = v.externalization,
            auxEffect = v.auxEffect.ordinal,
            auxEffectMix = v.auxEffectMix,
            widths = normPoses.map { it.widthPercent }.toFloatArray(),
            elevations = normPoses.map { it.elevationDeg }.toFloatArray(),
            azimuths = normPoses.map { it.azimuthDeg }.toFloatArray(),
            distances = normPoses.map { it.distanceM }.toFloatArray(),
            gains = normPoses.map { it.gainDb }.toFloatArray(),
            mutes = normPoses.map { it.muted }.toBooleanArray(),
            solos = normPoses.map { it.solo }.toBooleanArray(),
            reverbSends = normPoses.map { it.reverbSend }.toFloatArray(),
            loops = normPoses.map { it.loop }.toBooleanArray(),
            eqPreampDb = eq.preampDb,
            eqTypes = eq.bands.map { it.type.nativeCode }.toIntArray(),
            eqFreqs = eq.bands.map { it.freqHz }.toFloatArray(),
            eqGains = eq.bands.map { it.gainDb }.toFloatArray(),
            eqQs = eq.bands.map { it.q }.toFloatArray(),
            flushTail = flushTail,
        ) }
        if (!ok || !outputPcm.isFile || outputPcm.length() == 0L || outputPcm.length() % 8L != 0L) {
            outputPcm.delete()
            error("Không thể render Không gian 3D Đa lớp ra tệp")
        }
    }

    internal fun updateParams(handle: Long, config: SoundstageConfig, discreteSurround: Boolean = false) {
        val v = config.normalized()
        nativeUpdateParams(
            handle = handle,
            enabled = v.enabled,
            widthPercent = v.widthPercent,
            elevationDeg = v.elevationDeg,
            azimuthDeg = v.azimuthDeg,
            distanceM = v.distanceM,
            roomPreset = v.roomPreset.ordinal,
            roomWet = v.roomWet,
            preserveBass = v.effectivePreserveBass(discreteSurround),
            sourceRadiusM = v.sourceRadiusM,
            reverbDecayScale = v.reverbDecayScale,
            reverbBrightness = v.reverbBrightness,
            motionMode = v.motionMode.ordinal,
            motionSpeedHz = v.motionSpeedHz,
            externalization = v.externalization,
            auxEffect = v.auxEffect.ordinal,
            auxEffectMix = v.auxEffectMix,
            brirSurroundUpmix = v.brirSurroundUpmix,
            brirWet = v.brirWet,
        )
    }

    internal fun updateListenerOrientation(handle: Long, yawDeg: Float, pitchDeg: Float) {
        nativeUpdateListenerOrientation(handle, yawDeg, pitchDeg)
    }

    internal fun setHeadphoneEq(handle: Long, eq: HeadphoneEqProfile) {
        nativeSetHeadphoneEq(
            handle = handle,
            preampDb = eq.preampDb,
            types = eq.bands.map { it.type.nativeCode }.toIntArray(),
            freqs = eq.bands.map { it.freqHz }.toFloatArray(),
            gains = eq.bands.map { it.gainDb }.toFloatArray(),
            qs = eq.bands.map { it.q }.toFloatArray(),
        )
    }

    internal fun processInterleaved(handle: Long, input: FloatArray, output: FloatArray, numFrames: Int, inputChannels: Int = 2) {
        nativeProcessInterleaved(handle, input, inputChannels, output, numFrames)
    }

    internal fun latencyFrames(handle: Long): Int = nativeLatencyFrames(handle)
    internal fun multiLatencyFrames(handle: Long): Int = nativeMultiLatencyFrames(handle)
    private external fun nativeLatencyFrames(handle: Long): Int
    private external fun nativeMultiLatencyFrames(handle: Long): Int
    internal fun drainFrames(handle: Long): Int = nativeDrainFrames(handle)
    internal fun multiDrainFrames(handle: Long): Int = nativeMultiDrainFrames(handle)
    private external fun nativeDrainFrames(handle: Long): Int
    private external fun nativeMultiDrainFrames(handle: Long): Int

    internal fun isBrirLoaded(handle: Long): Boolean = nativeIsBrirLoaded(handle)
    internal fun isSofaLoaded(handle: Long): Boolean = nativeIsSofaLoaded(handle)
    internal fun resetSession(handle: Long) = nativeResetSession(handle)
    internal fun destroySession(handle: Long) = nativeDestroySession(handle)

    internal fun updateMultiGlobal(handle: Long, config: SoundstageConfig) {
        val v = config.normalized()
        nativeUpdateMultiGlobalParams(
            handle = handle,
            enabled = v.enabled,
            roomPreset = v.roomPreset.ordinal,
            roomWet = v.roomWet,
            preserveBass = v.effectivePreserveBass(),
            sourceRadiusM = v.sourceRadiusM,
            reverbDecayScale = v.reverbDecayScale,
            reverbBrightness = v.reverbBrightness,
            motionMode = v.motionMode.ordinal,
            motionSpeedHz = v.motionSpeedHz,
            externalization = v.externalization,
            auxEffect = v.auxEffect.ordinal,
            auxEffectMix = v.auxEffectMix,
        )
    }

    internal fun updateMultiListenerOrientation(handle: Long, yawDeg: Float, pitchDeg: Float) {
        nativeUpdateMultiListenerOrientation(handle, yawDeg, pitchDeg)
    }

    internal fun updateMultiObject(handle: Long, index: Int, pose: LayerSpatialPose) {
        val p = pose.normalized()
        nativeUpdateMultiObjectParams(
            handle = handle,
            objIndex = index,
            widthPercent = p.widthPercent,
            elevationDeg = p.elevationDeg,
            azimuthDeg = p.azimuthDeg,
            distanceM = p.distanceM,
            gainDb = p.gainDb,
            muted = p.muted,
            solo = p.solo,
            reverbSend = p.reverbSend,
        )
    }

    internal fun setMultiHeadphoneEq(handle: Long, eq: HeadphoneEqProfile) {
        nativeSetMultiHeadphoneEq(
            handle = handle,
            preampDb = eq.preampDb,
            types = eq.bands.map { it.type.nativeCode }.toIntArray(),
            freqs = eq.bands.map { it.freqHz }.toFloatArray(),
            gains = eq.bands.map { it.gainDb }.toFloatArray(),
            qs = eq.bands.map { it.q }.toFloatArray(),
        )
    }

    internal fun processMultiInterleaved(handle: Long, flatInputs: FloatArray, output: FloatArray, numFrames: Int) {
        nativeProcessMultiInterleaved(handle, flatInputs, output, numFrames)
    }

    internal fun isMultiSofaLoaded(handle: Long): Boolean = nativeIsMultiSofaLoaded(handle)
    internal fun resetMultiSession(handle: Long) = nativeResetMultiSession(handle)
    internal fun destroyMultiSession(handle: Long) = nativeDestroyMultiSession(handle)

    const val DEFAULT_FRAME_SIZE = 512

    private external fun nativeSetRenderCancelled(cancelled: Boolean)
    private external fun nativeCreateSession(sampleRate: Int, frameSize: Int, brirPath: String, sofaPath: String, channelMask: Int): Long
    private external fun nativeUpdateParams(handle: Long, enabled: Boolean, widthPercent: Float, elevationDeg: Float, azimuthDeg: Float, distanceM: Float, roomPreset: Int, roomWet: Float, preserveBass: Boolean, sourceRadiusM: Float, reverbDecayScale: Float, reverbBrightness: Float, motionMode: Int, motionSpeedHz: Float, externalization: Float, auxEffect: Int, auxEffectMix: Float, brirSurroundUpmix: Boolean, brirWet: Float)
    private external fun nativeIsBrirLoaded(handle: Long): Boolean
    private external fun nativeIsSofaLoaded(handle: Long): Boolean
    private external fun nativeUpdateListenerOrientation(handle: Long, yawDeg: Float, pitchDeg: Float)
    private external fun nativeSetHeadphoneEq(handle: Long, preampDb: Float, types: IntArray, freqs: FloatArray, gains: FloatArray, qs: FloatArray)
    private external fun nativeProcessInterleaved(handle: Long, input: FloatArray, inputChannels: Int, output: FloatArray, numFrames: Int)
    private external fun nativeResetSession(handle: Long)
    private external fun nativeDestroySession(handle: Long)
    private external fun nativeRenderFile(inputPath: String, outputPath: String, brirPath: String, sofaPath: String, inputChannels: Int, channelMask: Int, sampleRate: Int, frameSize: Int, enabled: Boolean, widthPercent: Float, elevationDeg: Float, azimuthDeg: Float, distanceM: Float, roomPreset: Int, roomWet: Float, preserveBass: Boolean, sourceRadiusM: Float, reverbDecayScale: Float, reverbBrightness: Float, motionMode: Int, motionSpeedHz: Float, externalization: Float, auxEffect: Int, auxEffectMix: Float, brirSurroundUpmix: Boolean, brirWet: Float, eqPreampDb: Float, eqTypes: IntArray, eqFreqs: FloatArray, eqGains: FloatArray, eqQs: FloatArray, flushTail: Boolean): Boolean

    private external fun nativeCreateMultiSession(sampleRate: Int, frameSize: Int, numObjects: Int, sofaPath: String): Long
    private external fun nativeUpdateMultiGlobalParams(handle: Long, enabled: Boolean, roomPreset: Int, roomWet: Float, preserveBass: Boolean, sourceRadiusM: Float, reverbDecayScale: Float, reverbBrightness: Float, motionMode: Int, motionSpeedHz: Float, externalization: Float, auxEffect: Int, auxEffectMix: Float)
    private external fun nativeUpdateMultiListenerOrientation(handle: Long, yawDeg: Float, pitchDeg: Float)
    private external fun nativeUpdateMultiObjectParams(handle: Long, objIndex: Int, widthPercent: Float, elevationDeg: Float, azimuthDeg: Float, distanceM: Float, gainDb: Float, muted: Boolean, solo: Boolean, reverbSend: Float)
    private external fun nativeSetMultiHeadphoneEq(handle: Long, preampDb: Float, types: IntArray, freqs: FloatArray, gains: FloatArray, qs: FloatArray)
    private external fun nativeProcessMultiInterleaved(handle: Long, objectInputsFlat: FloatArray, output: FloatArray, numFrames: Int)
    private external fun nativeResetMultiSession(handle: Long)
    private external fun nativeIsMultiSofaLoaded(handle: Long): Boolean
    private external fun nativeDestroyMultiSession(handle: Long)
    private external fun nativeRenderMultiFiles(inputPaths: Array<String>, outputPath: String, sofaPath: String, sampleRate: Int, frameSize: Int, enabled: Boolean, roomPreset: Int, roomWet: Float, preserveBass: Boolean, sourceRadiusM: Float, reverbDecayScale: Float, reverbBrightness: Float, motionMode: Int, motionSpeedHz: Float, externalization: Float, auxEffect: Int, auxEffectMix: Float, widths: FloatArray, elevations: FloatArray, azimuths: FloatArray, distances: FloatArray, gains: FloatArray, mutes: BooleanArray, solos: BooleanArray, reverbSends: FloatArray, loops: BooleanArray, eqPreampDb: Float, eqTypes: IntArray, eqFreqs: FloatArray, eqGains: FloatArray, eqQs: FloatArray, flushTail: Boolean): Boolean
}

class RealtimeSpatialSessionHandle internal constructor(initialHandle: Long, private val expectedChannels: Int? = null) : Closeable {
    private val handle = AtomicLong(initialHandle)
    private val resourceLease = MediaResourceManager.registerNativeSession()
    private val rwLock = ReentrantReadWriteLock()

    fun updateParams(config: SoundstageConfig) = rwLock.read {
        val ptr = handle.get()
        if (ptr != 0L) RealtimeSpatialBridge.updateParams(ptr, config, (expectedChannels ?: 0) > 2)
    }

    fun updateListenerOrientation(yawDeg: Float, pitchDeg: Float) = rwLock.read {
        val ptr = handle.get()
        if (ptr != 0L) RealtimeSpatialBridge.updateListenerOrientation(ptr, yawDeg, pitchDeg)
    }

    fun setHeadphoneEq(eq: HeadphoneEqProfile) = rwLock.read {
        val ptr = handle.get()
        if (ptr != 0L) RealtimeSpatialBridge.setHeadphoneEq(ptr, eq)
    }

    fun processInterleaved(input: FloatArray, output: FloatArray, numFrames: Int, inputChannels: Int = 2) = rwLock.read {
        require(expectedChannels == null || inputChannels == expectedChannels) { "Sơ đồ kênh thay đổi; cần khởi tạo lại HRTF." }
        val ptr = handle.get()
        if (ptr != 0L) {
            RealtimeSpatialBridge.processInterleaved(ptr, input, output, numFrames, inputChannels)
        } else if (numFrames > 0) {
            check((expectedChannels ?: 0) <= 2) { "Phiên HRTF đa kênh đã đóng." }
            if (inputChannels <= 2) {
                input.copyInto(output, 0, 0, numFrames * 2)
            } else {
                spatialFallbackStereo(input, output, numFrames, inputChannels)
            }
        }
    }

    fun latencyFrames(): Int = rwLock.read {
        val ptr = handle.get()
        if (ptr != 0L) RealtimeSpatialBridge.latencyFrames(ptr) else 0
    }

    fun drainFrames(): Int = rwLock.read {
        val ptr = handle.get()
        if (ptr != 0L) RealtimeSpatialBridge.drainFrames(ptr) else 0
    }

    fun isBrirLoaded(): Boolean = rwLock.read {
        val ptr = handle.get()
        ptr != 0L && RealtimeSpatialBridge.isBrirLoaded(ptr)
    }

    fun isSofaLoaded(): Boolean = rwLock.read {
        val ptr = handle.get()
        ptr != 0L && RealtimeSpatialBridge.isSofaLoaded(ptr)
    }

    fun reset() = rwLock.read {
        val ptr = handle.get()
        if (ptr != 0L) RealtimeSpatialBridge.resetSession(ptr)
    }

    override fun close() = rwLock.write {
        val ptr = handle.getAndSet(0L)
        if (ptr != 0L) try { RealtimeSpatialBridge.destroySession(ptr) } finally { resourceLease.close() }
    }
}

class MultiSpatialSessionHandle internal constructor(initialHandle: Long) : Closeable {
    private val handle = AtomicLong(initialHandle)
    private val resourceLease = MediaResourceManager.registerNativeSession()
    private val rwLock = ReentrantReadWriteLock()

    fun updateGlobal(config: SoundstageConfig) = rwLock.read {
        val ptr = handle.get()
        if (ptr != 0L) RealtimeSpatialBridge.updateMultiGlobal(ptr, config)
    }

    fun updateListenerOrientation(yawDeg: Float, pitchDeg: Float) = rwLock.read {
        val ptr = handle.get()
        if (ptr != 0L) RealtimeSpatialBridge.updateMultiListenerOrientation(ptr, yawDeg, pitchDeg)
    }

    fun updateObject(index: Int, pose: LayerSpatialPose) = rwLock.read {
        val ptr = handle.get()
        if (ptr != 0L) RealtimeSpatialBridge.updateMultiObject(ptr, index, pose)
    }

    fun setHeadphoneEq(eq: HeadphoneEqProfile) = rwLock.read {
        val ptr = handle.get()
        if (ptr != 0L) RealtimeSpatialBridge.setMultiHeadphoneEq(ptr, eq)
    }

    fun processMultiInterleaved(flatInputs: FloatArray, output: FloatArray, numFrames: Int) = rwLock.read {
        val ptr = handle.get()
        if (ptr != 0L) {
            RealtimeSpatialBridge.processMultiInterleaved(ptr, flatInputs, output, numFrames)
        }
    }

    fun latencyFrames(): Int = rwLock.read {
        val ptr = handle.get()
        if (ptr != 0L) RealtimeSpatialBridge.multiLatencyFrames(ptr) else 0
    }

    fun drainFrames(): Int = rwLock.read {
        val ptr = handle.get()
        if (ptr != 0L) RealtimeSpatialBridge.multiDrainFrames(ptr) else 0
    }

    fun isSofaLoaded(): Boolean = rwLock.read {
        val ptr = handle.get()
        ptr != 0L && RealtimeSpatialBridge.isMultiSofaLoaded(ptr)
    }

    fun reset() = rwLock.read {
        val ptr = handle.get()
        if (ptr != 0L) RealtimeSpatialBridge.resetMultiSession(ptr)
    }

    override fun close() = rwLock.write {
        val ptr = handle.getAndSet(0L)
        if (ptr != 0L) try { RealtimeSpatialBridge.destroyMultiSession(ptr) } finally { resourceLease.close() }
    }
}
