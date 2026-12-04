package com.aistudio.mediatool.core.ml

import ai.onnxruntime.OnnxJavaType
import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtSession
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer

/**
 * Shared ONNX Runtime mobile performance helpers:
 * - Bounded intra-op spinning (500 us + force_spinning_stop) to cut futex wake overhead without idle drain.
 * - CPU arena + post-run arena shrinkage ("cpu:0") to keep Arena speed without native RAM growth.
 * - Direct native ByteBuffer float view to avoid redundant JNI heap copies on output tensors.
 */
internal object OnnxPerfHelper {
    private const val DEFAULT_SPIN_DURATION_US = 500

    private val tensorBufferMethod = runCatching {
        OnnxTensor::class.java.getDeclaredMethod("getBuffer").apply { isAccessible = true }
    }.getOrNull()

    fun applyBoundedSpinning(options: OrtSession.SessionOptions, cpuThreads: Int, usingXnnpack: Boolean) {
        if (!usingXnnpack && cpuThreads > 1) {
            options.addConfigEntry("session.intra_op.allow_spinning", "1")
            options.addConfigEntry("session.intra_op.spin_duration_us", DEFAULT_SPIN_DURATION_US.toString())
            options.addConfigEntry("session.force_spinning_stop", "1")
        } else {
            options.addConfigEntry("session.intra_op.allow_spinning", "0")
        }
    }

    fun enableSharedEnvAllocators(options: OrtSession.SessionOptions) {
        runCatching { options.addConfigEntry("session.use_env_allocators", "1") }
    }

    fun configureArenaShrink(runOptions: OrtSession.RunOptions) {
        runCatching { runOptions.addRunConfigEntry("memory.enable_memory_arena_shrinkage", "cpu:0") }
    }

    fun readFloatView(tensor: OnnxTensor): FloatBuffer {
        val method = tensorBufferMethod
        if (method != null && tensor.info.type == OnnxJavaType.FLOAT) {
            val view = runCatching {
                (method.invoke(tensor) as ByteBuffer)
                    .order(ByteOrder.nativeOrder())
                    .asFloatBuffer()
                    .asReadOnlyBuffer()
            }.getOrNull()
            if (view != null) return view
        }
        return tensor.floatBuffer
    }
}
