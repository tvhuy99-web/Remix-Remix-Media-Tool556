package com.aistudio.mediatool.core.spatial

import com.aistudio.mediatool.core.MediaResourceManager
import android.content.Context
import java.io.Closeable
import java.util.concurrent.Executors

/**
 * One outstanding preparation, with ownership transferred only by take().
 * Native create/dispose runs off the render thread; reset invalidates stale results.
 * The caller must take/discard the result before requesting a replacement.
 */
internal class SpatialPreparation<T>(
    name: String,
    private val dispose: (T) -> Unit = {},
) : Closeable {
    data class Completed<T>(val key: String, val result: Result<T>)

    private val lock = Any()
    private val executor = Executors.newSingleThreadExecutor { task ->
        Thread(task, name).apply { isDaemon = true }
    }
    private var busy = false
    private var inFlightKey: String? = null
    private var closed = false
    private var generation = 0L
    private var ready: Completed<T>? = null

    fun request(key: String, create: () -> T) = synchronized(lock) {
        if (closed) return@synchronized
        if (busy) {
            if (inFlightKey != key) {
                generation++
                inFlightKey = key
            }
            return@synchronized
        }
        if (ready != null) return@synchronized
        busy = true
        inFlightKey = key
        val token = generation
        executor.execute {
            val result = runCatching(create)
            val stale = synchronized(lock) {
                val invalid = closed || token != generation
                if (!invalid) {
                    ready = Completed(key, result)
                    busy = false
                    inFlightKey = null
                }
                invalid
            }
            if (stale) {
                result.getOrNull()?.let { runCatching { dispose(it) } }
                synchronized(lock) { busy = false; inFlightKey = null }
            }
        }
    }

    fun take(): Completed<T>? = synchronized(lock) {
        ready.also { ready = null }
    }

    fun retire(value: T) = synchronized(lock) {
        if (!closed) executor.execute { runCatching { dispose(value) } }
        else runCatching { dispose(value) }
        Unit
    }

    fun invalidateIfPending() = synchronized(lock) {
        if (busy || ready != null) invalidate()
    }

    fun invalidate() = synchronized(lock) {
        generation++
        ready?.result?.getOrNull()?.let { value ->
            executor.execute { runCatching { dispose(value) } }
        }
        ready = null
    }

    override fun close() = synchronized(lock) {
        if (!closed) {
            invalidate()
            closed = true
            executor.shutdown()
        }
    }
}

/** Render the old stream during warm-up. Equal delays permit a linear blend;
 * different delays use a short fade-through-zero to avoid comb filtering.
 */
internal class SpatialTransition(
    oldLatency: Int,
    newLatency: Int,
    sampleRate: Int,
    blockFrames: Int,
) {
    private var warmup = newLatency.coerceAtLeast(0) + blockFrames
    private val sameDelay = oldLatency == newLatency
    private val fadeFrames = (sampleRate * if (sameDelay) 0.10f else 0.04f).toInt().coerceAtLeast(2)
    private var position = 0

    val finished: Boolean get() = position >= fadeFrames

    fun mix(previous: FloatArray, next: FloatArray, frames: Int) {
        for (i in 0 until frames) {
            val p = if (warmup > 0) {
                warmup--
                0f
            } else {
                val value = (position.toFloat() / (fadeFrames - 1)).coerceIn(0f, 1f)
                if (position < fadeFrames) position++
                value
            }
            val oldGain = if (sameDelay) 1f - p else (1f - 2f * p).coerceAtLeast(0f)
            val newGain = if (sameDelay) p else (2f * p - 1f).coerceAtLeast(0f)
            next[2 * i] = previous[2 * i] * oldGain + next[2 * i] * newGain
            next[2 * i + 1] = previous[2 * i + 1] * oldGain + next[2 * i + 1] * newGain
        }
    }
}

/** Preserve center, LFE and surrounds even when the native session is unavailable. */
internal fun spatialFallbackStereo(input: FloatArray, output: FloatArray, frames: Int, channels: Int) {
    fun safe(v: Float): Float = if (v.isFinite()) v else 0f
    for (i in 0 until frames) {
        val base = i * channels
        var left = safe(input[base])
        var right = safe(input[base + 1])
        if (channels >= 6) {
            val center = safe(input[base + 2]) * 0.7071f
            val lfe = safe(input[base + 3]) * 0.5f
            left += center + lfe + safe(input[base + 4]) * 0.7071f
            right += center + lfe + safe(input[base + 5]) * 0.7071f
            if (channels >= 8) {
                left += safe(input[base + 6]) * 0.7071f
                right += safe(input[base + 7]) * 0.7071f
            }
            left *= 0.70f
            right *= 0.70f
        }
        val peak = maxOf(1f, kotlin.math.abs(left), kotlin.math.abs(right))
        output[i * 2] = left / peak
        output[i * 2 + 1] = right / peak
    }
}

/** Check system memory on the preparation thread, not on the audio thread. */
internal fun spatialCanOverlapSessions(context: Context): Boolean {
    return MediaResourceManager.canOverlapNative(context)
}
