package com.aistudio.mediatool.core.spatial

import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/** PCM regression metrics. No normalization, channel remapping, or fitted alignment. */
internal object SpatialQualityMetrics {
    data class Signal(val frames: Int, val peak: Double, val leftEnergy: Double, val rightEnergy: Double) {
        val energy get() = leftEnergy + rightEnergy
        val rms get() = sqrt(energy / (2.0 * frames))
        val ildDb get() = 10.0 * log10((leftEnergy + 1e-24) / (rightEnergy + 1e-24))
    }

    fun measure(pcm: FloatArray, firstFrame: Int = 0, endFrame: Int = pcm.size / 2): Signal {
        require(pcm.size % 2 == 0 && firstFrame >= 0 && endFrame > firstFrame && endFrame <= pcm.size / 2)
        var peak = 0.0
        var left = 0.0
        var right = 0.0
        for (i in firstFrame until endFrame) {
            val l = pcm[2*i].toDouble()
            val r = pcm[2*i+1].toDouble()
            require(l.isFinite() && r.isFinite()) { "Non-finite PCM at frame $i" }
            peak = maxOf(peak, abs(l), abs(r))
            left += l*l
            right += r*r
        }
        return Signal(endFrame - firstFrame, peak, left, right)
    }

    data class Difference(val relativeRmsError: Double, val levelDeltaDb: Double, val correlation: Double, val ildDeltaDb: Double)

    /** The caller must supply the declared latency-aligned, equal-length windows. */
    fun compare(reference: FloatArray, actual: FloatArray): Difference {
        require(reference.size == actual.size)
        val a = measure(reference)
        val b = measure(actual)
        require(a.energy > 1e-20 && b.energy > 1e-20) { "Cannot compare silent PCM" }
        var error = 0.0
        var dot = 0.0
        for (i in reference.indices) {
            val x = reference[i].toDouble()
            val y = actual[i].toDouble()
            val d = x - y
            error += d*d
            dot += x*y
        }
        return Difference(sqrt(error / a.energy), 10.0 * log10(b.energy / a.energy),
            (dot / sqrt(a.energy * b.energy)).coerceIn(-1.0, 1.0), b.ildDb - a.ildDb)
    }

    /** Integer-lag interaural correlation diagnostic; positive = right arrives later.
     * Not a perceptual or fractional-sample ITD estimator.
     */
    fun interauralLag(pcm: FloatArray, maxLag: Int): Int {
        val signal = measure(pcm)
        require(maxLag in 0..minOf(256, signal.frames / 4) && signal.leftEnergy > 1e-20 && signal.rightEnergy > 1e-20)
        var best = 0
        var bestCorrelation = Double.NEGATIVE_INFINITY
        for (lag in -maxLag..maxLag) {
            var dot = 0.0
            var left = 0.0
            var right = 0.0
            for (i in maxOf(0, -lag) until minOf(signal.frames, signal.frames - lag)) {
                val a = pcm[2*i].toDouble()
                val b = pcm[2*(i+lag)+1].toDouble()
                dot += a*b
                left += a*a
                right += b*b
            }
            if (left <= 1e-20 || right <= 1e-20) continue
            val correlation = dot / sqrt(left * right)
            if (correlation > bestCorrelation + 1e-12 ||
                (abs(correlation - bestCorrelation) <= 1e-12 && abs(lag) < abs(best))) {
                best = lag
                bestCorrelation = correlation
            }
        }
        check(bestCorrelation.isFinite()) { "No overlapping interaural energy" }
        return best
    }
}
