package com.aistudio.mediatool.core.spatial

import java.io.Closeable
import java.io.File
import java.util.concurrent.atomic.AtomicLong

object RealtimeSpatialBridge {
    private val loadResult: Result<Unit> by lazy {
        runCatching {
            System.loadLibrary("phonon")
            System.loadLibrary("mediatool_spatial")
        }
    }

    fun createSession(
        sampleRate: Int,
        frameSize: Int = DEFAULT_FRAME_SIZE,
        sofaPath: String? = null,
        brirPath: String? = null,
    ): RealtimeSpatialSessionHandle {
        loadResult.getOrThrow()
        val handle = nativeCreateSession(
            sampleRate = sampleRate.coerceAtLeast(8_000),
            frameSize = frameSize.coerceIn(128, 2_048),
            sofaPath = sofaPath.orEmpty(),
            brirPath = brirPath.orEmpty(),
        )
        check(handle != 0L) { "Không khởi tạo được phiên Không gian 3D Steam Audio" }
        return RealtimeSpatialSessionHandle(handle)
    }

    fun renderFile(
        inputPcm: File,
        outputPcm: File,
        config: SoundstageConfig,
        brirPath: String? = null,
        sampleRate: Int = 48_000,
        frameSize: Int = 1_024,
        flushTail: Boolean = true,
    ) {
        loadResult.getOrThrow()
        require(inputPcm.isFile && inputPcm.length() >= 8L) { "PCM stereo đầu vào không hợp lệ" }
        outputPcm.parentFile?.mkdirs()
        outputPcm.delete()
        val v = config.normalized()
        val ok = nativeRenderFile(
            inputPath = inputPcm.absolutePath,
            outputPath = outputPcm.absolutePath,
            sofaPath = v.customSofaPath.orEmpty(),
            brirPath = brirPath.orEmpty(),
            sampleRate = sampleRate,
            frameSize = frameSize,
            enabled = v.enabled,
            widthPercent = v.widthPercent,
            elevationDeg = v.elevationDeg,
            azimuthDeg = v.azimuthDeg,
            distanceM = v.distanceM,
            roomPreset = v.roomPreset.ordinal,
            roomWet = v.roomWet,
            preserveBass = v.preserveBass,
            hoaOrder = v.hoaOrder.order,
            flushTail = flushTail,
        )
        check(ok && outputPcm.isFile && outputPcm.length() > 0L) {
            "Không thể render Không gian 3D ra tệp"
        }
    }

    internal fun updateParams(handle: Long, config: SoundstageConfig) {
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
            preserveBass = v.preserveBass,
            hoaOrder = v.hoaOrder.order,
        )
    }

    internal fun processInterleaved(handle: Long, input: FloatArray, output: FloatArray, numFrames: Int) {
        nativeProcessInterleaved(handle, input, output, numFrames)
    }

    internal fun resetSession(handle: Long) {
        nativeResetSession(handle)
    }

    internal fun destroySession(handle: Long) {
        nativeDestroySession(handle)
    }

    const val DEFAULT_FRAME_SIZE = 512

    private external fun nativeCreateSession(
        sampleRate: Int,
        frameSize: Int,
        sofaPath: String,
        brirPath: String,
    ): Long

    private external fun nativeUpdateParams(
        handle: Long,
        enabled: Boolean,
        widthPercent: Float,
        elevationDeg: Float,
        azimuthDeg: Float,
        distanceM: Float,
        roomPreset: Int,
        roomWet: Float,
        preserveBass: Boolean,
        hoaOrder: Int,
    )

    private external fun nativeProcessInterleaved(
        handle: Long,
        input: FloatArray,
        output: FloatArray,
        numFrames: Int,
    )

    private external fun nativeResetSession(handle: Long)

    private external fun nativeDestroySession(handle: Long)

    private external fun nativeRenderFile(
        inputPath: String,
        outputPath: String,
        sofaPath: String,
        brirPath: String,
        sampleRate: Int,
        frameSize: Int,
        enabled: Boolean,
        widthPercent: Float,
        elevationDeg: Float,
        azimuthDeg: Float,
        distanceM: Float,
        roomPreset: Int,
        roomWet: Float,
        preserveBass: Boolean,
        hoaOrder: Int,
        flushTail: Boolean,
    ): Boolean
}

class RealtimeSpatialSessionHandle internal constructor(initialHandle: Long) : Closeable {
    private val handle = AtomicLong(initialHandle)

    fun updateParams(config: SoundstageConfig) {
        val ptr = handle.get()
        if (ptr != 0L) RealtimeSpatialBridge.updateParams(ptr, config)
    }

    fun processInterleaved(input: FloatArray, output: FloatArray, numFrames: Int) {
        val ptr = handle.get()
        if (ptr != 0L) {
            RealtimeSpatialBridge.processInterleaved(ptr, input, output, numFrames)
        } else if (numFrames > 0) {
            input.copyInto(output, 0, 0, numFrames * 2)
        }
    }

    fun reset() {
        val ptr = handle.get()
        if (ptr != 0L) RealtimeSpatialBridge.resetSession(ptr)
    }

    override fun close() {
        val ptr = handle.getAndSet(0L)
        if (ptr != 0L) RealtimeSpatialBridge.destroySession(ptr)
    }
}
