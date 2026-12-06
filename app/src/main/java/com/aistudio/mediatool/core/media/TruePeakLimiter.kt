package com.aistudio.mediatool.core.media

import kotlin.math.pow

/** Oversampled lookahead limiter. The final decoded file is measured separately;
 * interpolation/resampling and perceptual codecs can still introduce overshoots.
 */
internal object TruePeakLimiter {
    const val DEFAULT_CEILING_DBTP = -1.0
    const val RESAMPLER_QUALITY = "filter_size=64:cutoff=0.97"

    fun filters(sampleRate: Int, ceilingDbtp: Double, extraMarginDb: Double = 0.0): List<String> {
        require(sampleRate in 8_000..192_000 && ceilingDbtp in -6.0..-0.1 && extraMarginDb in 0.0..18.0)
        val oversampled = sampleRate * 4
        val limit = 10.0.pow((ceilingDbtp - 0.3 - extraMarginDb) / 20.0).coerceAtLeast(0.0625)
        return listOf(
            "aresample=$oversampled:$RESAMPLER_QUALITY",
            "alimiter=limit=${"%.9f".format(java.util.Locale.US, limit)}:level=0:latency=1:attack=5:release=50",
            "aresample=$sampleRate:$RESAMPLER_QUALITY",
        )
    }

    private val inputTp = Regex(""""input_tp"\s*:\s*"([^"]+)"""")
    fun parseMeasuredPeak(logs: String): Double? {
        val raw = inputTp.findAll(logs).lastOrNull()?.groupValues?.get(1) ?: return null
        if (raw.equals("-inf", true)) return Double.NEGATIVE_INFINITY
        return raw.toDoubleOrNull()?.takeIf { it.isFinite() }
    }

    fun exceedsCeiling(measured: Double, ceiling: Double): Boolean = measured > ceiling + 0.005

    fun correctionMargin(measured: Double, ceiling: Double): Double =
        (measured - ceiling + 0.3).coerceIn(0.0, 18.0)
}
