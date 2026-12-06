package com.aistudio.mediatool.core.spatial

import android.media.AudioTrack
import android.os.Build
import com.aistudio.mediatool.core.diagnostics.DiagnosticLogger
import java.util.concurrent.atomic.AtomicLong

/**
 * One render-thread writer per instance. No per-block allocation or logging.
 * Media3 underrun events may arrive on another thread. Reports are queued by
 * DiagnosticLogger and use bounded histograms rather than storing audio samples.
 */
internal class SpatialPerformanceMonitor(private val mode: String) {
    private val buckets = LongArray(128) // 0.25 ms buckets, last is >=31.75 ms.
    private var count = 0L
    private var sumNs = 0L
    private var maxNs = 0L
    private var missed = 0L
    private var diskSumNs = 0L
    private var diskCount = 0L
    private var windowStart = 0L
    private var trackSampleAt = 0L
    private var lastTrackUnderrun = -1
    private val underruns = AtomicLong(0L)

    fun recordDiskRead(elapsedNs: Long) {
        diskSumNs += elapsedNs.coerceAtLeast(0L)
        diskCount++
    }

    fun recordUnderrun() { underruns.incrementAndGet() }
    fun recordUnderruns(count: Long) { if (count > 0) underruns.addAndGet(count) }

    fun markTrackIdle() {
        lastTrackUnderrun = -1
        trackSampleAt = 0L
    }

    fun sampleTrack(track: AudioTrack): Int {
        if (Build.VERSION.SDK_INT < 24) return 0
        val now = System.nanoTime()
        if (now - trackSampleAt < 1_000_000_000L) return 0
        trackSampleAt = now
        val value = track.underrunCount
        val delta = if (lastTrackUnderrun >= 0 && value >= lastTrackUnderrun) value - lastTrackUnderrun else 0
        if (delta > 0) underruns.addAndGet(delta.toLong())
        lastTrackUnderrun = value
        return delta
    }

    fun recordRender(elapsedNs: Long, frames: Int, sampleRate: Int, speed: Float = 1f) {
        if (frames <= 0 || sampleRate <= 0) return
        val elapsed = elapsedNs.coerceAtLeast(0L)
        val budget = (1_000_000_000.0 * frames / sampleRate / speed.coerceIn(0.5f, 2f)).toLong()
        val bucket = (elapsed / 250_000L).coerceAtMost(buckets.lastIndex.toLong()).toInt()
        buckets[bucket]++
        count++
        sumNs += elapsed
        maxNs = maxOf(maxNs, elapsed)
        if (elapsed > budget) missed++
        val now = System.nanoTime()
        if (windowStart == 0L) windowStart = now
        if (now - windowStart >= 5_000_000_000L) {
            report(budget, sampleRate, frames)
            windowStart = now
        }
    }

    private fun percentileUpperMs(fraction: Double): Double {
        val rank = kotlin.math.ceil(count * fraction).toLong()
        var total = 0L
        for (i in buckets.indices) {
            total += buckets[i]
            if (total >= rank) return if (i == buckets.lastIndex) maxNs / 1e6 else (i + 1) * 0.25
        }
        return 0.0
    }

    private fun report(budgetNs: Long, sampleRate: Int, frames: Int) {
        if (count == 0L) return
        DiagnosticLogger.info(
            component = "SpatialPerformance",
            event = "render_window",
            fields = mapOf(
                "mode" to mode, "sample_rate" to sampleRate, "block_frames" to frames,
                "blocks" to count, "render_mean_ms" to sumNs / count / 1e6,
                "render_p95_upper_ms" to percentileUpperMs(0.95),
                "render_p99_upper_ms" to percentileUpperMs(0.99),
                "render_max_ms" to maxNs / 1e6,
                "render_deadline_ms" to budgetNs / 1e6,
                "render_deadline_misses" to missed,
                "pcm_read_mean_ms" to if (diskCount > 0L) diskSumNs / diskCount / 1e6 else null,
                "audio_underruns" to underruns.getAndSet(0L),
            ),
        )
        buckets.fill(0L)
        count = 0; sumNs = 0; maxNs = 0; missed = 0; diskCount = 0; diskSumNs = 0
    }
}

/**
 * A latency-only adaptation: allocate bounded capacity, start at the original
 * effective buffer size, then grow one DSP block after repeated underruns.
 * Never changes HRTF, reflection quality, sample rate, or PCM precision.
 */
internal class SpatialAudioBufferController(
    private val track: AudioTrack,
    private val blockFrames: Int,
    initialFrames: Int,
    private val mode: String,
) {
    private var lastIncrease = 0L
    private var pendingUnderruns = 0
    private var pendingSince = 0L

    init {
        if (Build.VERSION.SDK_INT >= 24) {
            val requested = initialFrames.coerceIn(1, track.bufferCapacityInFrames.coerceAtLeast(1))
            track.setBufferSizeInFrames(requested)
        }
    }

    fun observe(delta: Int) {
        if (Build.VERSION.SDK_INT < 24 || delta <= 0) return
        val now = System.nanoTime()
        if (pendingSince == 0L || now - pendingSince > 5_000_000_000L) {
            pendingSince = now
            pendingUnderruns = 0
        }
        pendingUnderruns += delta
        if (pendingUnderruns < 2 || now - lastIncrease < 3_000_000_000L) return
        val before = track.bufferSizeInFrames
        val target = minOf(track.bufferCapacityInFrames, before + blockFrames)
        pendingUnderruns = 0
        pendingSince = now
        if (target > before) {
            val actual = track.setBufferSizeInFrames(target)
            if (actual > before) {
                lastIncrease = now
                DiagnosticLogger.info("SpatialPerformance", "audio_buffer_increased",
                    fields = mapOf("mode" to mode, "previous_frames" to before, "actual_frames" to actual))
            }
        }
    }

    fun markIdle() { pendingUnderruns = 0; pendingSince = 0L }
}
