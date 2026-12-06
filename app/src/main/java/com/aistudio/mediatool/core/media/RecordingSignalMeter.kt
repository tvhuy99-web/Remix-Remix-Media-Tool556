package com.aistudio.mediatool.core.media

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

data class RecordingSignalSnapshot(
    val peakDbfs: List<Float>,
    val rmsDbfs: List<Float>,
    val fullScaleSamples: Long,
    val frames: Long,
    val sampleRate: Int,
    val remainingSeconds: Long?,
    val captureSource: String,
)

internal class RecordingSignalAccumulator(private val channels: Int) {
    private val peak = DoubleArray(channels)
    private val sum = DoubleArray(channels)
    private var samplesPerChannel = 0L
    var fullScaleSamples = 0L
        private set
    var totalFrames = 0L
        private set

    fun addFrame(samples: FloatArray, offset: Int, fullScale: Float) {
        for (channel in 0 until channels) {
            val sample = samples[offset+channel].toDouble()
            require(sample.isFinite())
            val magnitude = abs(sample)
            peak[channel] = maxOf(peak[channel],magnitude)
            sum[channel] += sample*sample
            if (magnitude >= fullScale) fullScaleSamples++
        }
        samplesPerChannel++
        totalFrames++
    }
    private fun db(value: Double) = if (value <= 1e-6) -120f else (20*log10(value)).toFloat()
    fun snapshot(sampleRate: Int, remainingSeconds: Long?, source: String): RecordingSignalSnapshot {
        val result = RecordingSignalSnapshot(
            peak.map(::db),
            sum.map { db(sqrt(it / samplesPerChannel.coerceAtLeast(1))) },
            fullScaleSamples, totalFrames, sampleRate, remainingSeconds, source,
        )
        peak.fill(0.0); sum.fill(0.0); samplesPerChannel = 0L
        return result
    }
}

internal object RecordingStoragePolicy {
    const val RESERVE_BYTES = 32L * 1024 * 1024
    fun remainingPcmBytes(freeBytes: Long, writtenBytes: Long, format: RecordingPcmFormat, flac: Boolean): Long {
        val usable = (freeBytes - RESERVE_BYTES).coerceAtLeast(0L)
        // Reserve space for a verified FLAC candidate while retaining the original WAV.
        val disk = if (flac) ((usable - writtenBytes*1.05)/2.05).toLong().coerceAtLeast(0L) else usable
        return minOf(disk, (format.maxPcmBytes-writtenBytes).coerceAtLeast(0L)) / format.frameBytes * format.frameBytes
    }
}
