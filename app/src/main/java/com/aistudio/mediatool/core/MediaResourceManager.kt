package com.aistudio.mediatool.core

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.os.SystemClock
import com.aistudio.mediatool.core.diagnostics.DiagnosticLogger
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex

/**
 * Process-wide coordination. Heavy offline operations never contend with each other.
 * Realtime engines keep their selected quality; the scheduler never modifies DSP parameters.
 */
internal object MediaResourceManager {
    private val offlineMutex = Mutex()
    private val nativeSessions = AtomicInteger(0)
    private val activeOffline = AtomicInteger(0)
    private val sessionCreationLock = Any()

    @Volatile private var lastPressureAt = -60_000L

    data class MemorySnapshot(
        val availableBytes: Long,
        val thresholdBytes: Long,
        val totalBytes: Long,
        val lowMemory: Boolean,
    )

    fun memory(context: Context): MemorySnapshot {
        val manager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        manager.getMemoryInfo(info)
        return MemorySnapshot(info.availMem, info.threshold, info.totalMem, info.lowMemory)
    }

    fun thermalStatus(context: Context): Int =
        if (Build.VERSION.SDK_INT >= 29) {
            (context.getSystemService(Context.POWER_SERVICE) as? PowerManager)?.currentThermalStatus ?: 0
        } else 0

    fun onMemoryPressure() { lastPressureAt = SystemClock.elapsedRealtime() }

    /** Cache cleanup must also respect offline jobs entered outside AI services. */
    fun hasActiveOffline(): Boolean = activeOffline.get() > 0

    fun canOverlapNative(context: Context): Boolean {
        val info = memory(context)
        val recentPressure = SystemClock.elapsedRealtime() - lastPressureAt < 15_000L
        val margin = if (activeOffline.get() > 0) 256L * 1024 * 1024 else 0L
        return !recentPressure && !info.lowMemory &&
            info.availableBytes > info.thresholdBytes + margin
    }

    fun <T> createNativeSession(create: () -> T): T = synchronized(sessionCreationLock) { create() }

    fun registerNativeSession(): Closeable {
        nativeSessions.incrementAndGet()
        val released = AtomicBoolean(false)
        return Closeable { if (released.compareAndSet(false, true)) nativeSessions.decrementAndGet() }
    }

    // Thread count only; model weights, precision, STFT and output contract stay unchanged.
    fun inferenceThreads(context: Context, requested: Int): Int {
        val cores = Runtime.getRuntime().availableProcessors().coerceAtLeast(1)
        val reserved = if (nativeSessions.get() > 0) 2 else 0
        val ceiling = (cores - reserved).coerceAtLeast(1)
        val thermalCeiling = if (thermalStatus(context) >= 3) 2 else 8
        return minOf(requested.coerceAtLeast(1), ceiling, thermalCeiling)
    }

    // Prefetch is a speed optimization only. Keep the same model, chunk, FFT and
    // precision when memory or thermal pressure requires sequential execution.
    fun allowSpectrogramPrefetch(context: Context, extraBytes: Long): Boolean {
        val info = memory(context)
        val runtime = Runtime.getRuntime()
        val heapFree = runtime.maxMemory() - (runtime.totalMemory() - runtime.freeMemory())
        val recentPressure = SystemClock.elapsedRealtime() - lastPressureAt < 15_000L
        return !recentPressure && !info.lowMemory && thermalStatus(context) < 3 &&
            nativeSessions.get() == 0 &&
            info.availableBytes - info.thresholdBytes > extraBytes + 384L * 1024 * 1024 &&
            heapFree > extraBytes + 64L * 1024 * 1024
    }

    private fun logSnapshot(context: Context, name: String, event: String) {
        runCatching {
            val info = memory(context)
            val runtime = Runtime.getRuntime()
            DiagnosticLogger.info("MediaResourceManager", event, fields = mapOf(
                "operation" to name,
                "native_spatial_sessions" to nativeSessions.get(),
                "offline_operations" to activeOffline.get(),
                "available_ram_bytes" to info.availableBytes,
                "ram_threshold_bytes" to info.thresholdBytes,
                "java_heap_bytes" to runtime.totalMemory() - runtime.freeMemory(),
                "native_heap_bytes" to Debug.getNativeHeapAllocatedSize(),
                "process_pss_kb" to Debug.getPss(),
                "thermal_status" to thermalStatus(context),
            ))
        }
    }

    suspend fun acquireOffline(context: Context, name: String): Closeable {
        val owner = Any()
        offlineMutex.lock(owner)
        activeOffline.incrementAndGet()
        logSnapshot(context, name, "offline_start")
        val released = AtomicBoolean(false)
        return Closeable {
            if (released.compareAndSet(false, true)) {
                try {
                    activeOffline.decrementAndGet()
                    logSnapshot(context, name, "offline_end")
                } finally {
                    offlineMutex.unlock(owner)
                }
            }
        }
    }

    fun <T> coordinateOffline(context: Context, name: String, upstream: Flow<T>): Flow<T> = flow {
        val lease = acquireOffline(context, name)
        try { emitAll(upstream) } finally { lease.close() }
    }.flowOn(Dispatchers.IO)
}
