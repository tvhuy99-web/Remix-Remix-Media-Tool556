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

    fun markTrackIdle() {
        lastTrackUnderrun = -1
        trackSampleAt = 0L
    }

    fun sampleTrack(track: AudioTrack) {
        if (Build.VERSION.SDK_INT < 24) return
        val now = System.nanoTime()
        if (now - trackSampleAt < 1_000_000_000L) return
        trackSampleAt = now
        val value = track.underrunCount
        if (lastTrackUnderrun >= 0 && value >= lastTrackUnderrun) {
            underruns.addAndGet((value - lastTrackUnderrun).toLong())
        }
        lastTrackUnderrun = value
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
