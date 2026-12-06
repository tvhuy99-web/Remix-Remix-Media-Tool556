package com.aistudio.mediatool.core.spatial

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

internal enum class HrtfStimulus(val label: String) {
    BROADBAND("Nhiễu băng rộng"),
    TRANSIENT("Tiếng gõ ngắn"),
    HARMONIC("Âm hòa âm tổng hợp"),
}

internal data class HrtfDirection(val azimuth: Float, val elevation: Float, val label: String) {
    init {
        require(azimuth.isFinite() && azimuth in -180f..180f)
        require(elevation.isFinite() && elevation in -90f..90f)
    }
    companion object {
        val standard = listOf(
            HrtfDirection(0f, 0f, "Trước"),
            HrtfDirection(45f, 0f, "Trước phải"),
            HrtfDirection(90f, 0f, "Phải"),
            HrtfDirection(135f, 0f, "Sau phải"),
            HrtfDirection(180f, 0f, "Sau"),
            HrtfDirection(-135f, 0f, "Sau trái"),
            HrtfDirection(-90f, 0f, "Trái"),
            HrtfDirection(-45f, 0f, "Trước trái"),
            HrtfDirection(0f, 30f, "Trước trên 30°"),
            HrtfDirection(0f, 60f, "Trước trên 60°"),
            HrtfDirection(0f, -30f, "Trước dưới 30°"),
            HrtfDirection(180f, 30f, "Sau trên 30°"),
            HrtfDirection(180f, -30f, "Sau dưới 30°"),
            HrtfDirection(0f, 90f, "Trên đầu"),
        )
    }
}

internal data class HrtfTrialSpec(
    val direction: HrtfDirection,
    val stimulus: HrtfStimulus = HrtfStimulus.BROADBAND,
    val seed: Int = 2026,
)

/** Deterministic, original mono signals. No directional cue before HRTF rendering. */
internal object HrtfTrialSignals {
    const val SAMPLE_RATE = 48_000
    const val FRAMES = 48_000
    const val BLOCK = 512
    const val MAX_TAIL_BLOCKS = 128
    const val MAX_BATCH = 12
    const val PEAK_DBFS = -12.0
    const val RMS_DBFS = -28.0
    val peakLimit = 10.0.pow(PEAK_DBFS / 20.0)
    val rmsTarget = 10.0.pow(RMS_DBFS / 20.0)

    fun generate(type: HrtfStimulus, seed: Int): FloatArray {
        val rng = Random(seed)
        val out = FloatArray(FRAMES)
        var low = 0.0
        var dc = 0.0
        val lp = 1.0 - kotlin.math.exp(-2.0 * PI * 12_000 / SAMPLE_RATE)
        val hp = 1.0 - kotlin.math.exp(-2.0 * PI * 160 / SAMPLE_RATE)
        // Fixed 1 s timeline: 3 broadband bursts or 4 short transients, with
        // cosine ramps to avoid clicks and a harmonic alternative (not speech).
        for (i in out.indices) {
            val t = i.toDouble() / SAMPLE_RATE
            val white = rng.nextDouble(-1.0, 1.0)
            low += lp * (white - low)
            dc += hp * (low - dc)
            val noise = low - dc
            val sample = when (type) {
                HrtfStimulus.BROADBAND -> {
                    val local = t - 0.05 - (if (t >= 0.69) 0.64 else if (t >= 0.37) 0.32 else 0.0)
                    noise * envelope(local, 0.23, 0.015)
                }
                HrtfStimulus.TRANSIENT -> {
                    val local = t - 0.06 - (if (t >= 0.72) 0.66 else if (t >= 0.50) 0.44 else if (t >= 0.28) 0.22 else 0.0)
                    noise * envelope(local, 0.045, 0.004) * kotlin.math.exp(-local.coerceAtLeast(0.0) * 55.0)
                }
                HrtfStimulus.HARMONIC -> {
                    // A broad harmonic series with identical modulation for all candidates.
                    val phase = 2.0 * PI * (180.0 * t + 1.5 * sin(2.0 * PI * 1.7 * t))
                    var harmonic = 0.0
                    for (h in 1..24) harmonic += sin(h * phase + h * 0.41) / h.toDouble()
                    (0.7 * harmonic + 0.15 * noise) * envelope(t - 0.05, 0.85, 0.025)
                }
            }
            out[i] = (0.16 * sample).coerceIn(-0.8, 0.8).toFloat()
        }
        return out
    }

    private fun envelope(t: Double, duration: Double, ramp: Double): Double {
        if (t <= 0.0 || t >= duration) return 0.0
        val edge = minOf(t, duration - t)
        return if (edge >= ramp) 1.0 else 0.5 - 0.5 * cos(PI * edge / ramp)
    }

    data class Level(val rms: Double, val peak: Double)
    /** Fixed measurement interval; appended SDK tail contributes energy, not duration.
     *  Different HRIR lengths therefore do not artificially lower measured RMS.
     */
    fun level(stereo: FloatArray, referenceFrames: Int = FRAMES): Level {
        require(stereo.isNotEmpty() && stereo.size % 2 == 0 && referenceFrames > 0)
        var sum = 0.0
        var peak = 0.0
        for (value in stereo) {
            require(value.isFinite()) { "Tín hiệu HRTF không hữu hạn." }
            val v = value.toDouble()
            sum += v * v
            peak = maxOf(peak, abs(v))
        }
        val rms = sqrt(sum / (referenceFrames * 2.0))
        require(rms > 1e-8 && peak > 1e-8) { "Tín hiệu HRTF không có năng lượng." }
        return Level(rms, peak)
    }

    /**
     * Match joint stereo RMS across the supplied clips. One scalar per clip
     * preserves both ears' relative level, phase, time delay and spectrum.
     * If any clip has a high crest factor, lower the COMMON target for all.
     * No clipping, limiter, compressor, independent ear gains or EQ.
     */
    fun matchLevels(clips: List<FloatArray>, referenceFrames: Int = FRAMES): List<FloatArray> {
        require(clips.isNotEmpty())
        val stats = clips.map { level(it, referenceFrames) }
        val target = minOf(rmsTarget, stats.minOf { peakLimit * it.rms / it.peak })
        return clips.mapIndexed { index, clip ->
            val gain = target / stats[index].rms
            FloatArray(clip.size) { i -> (clip[i] * gain).toFloat() }
        }
    }

    /** Direct L/R check bypasses HRTF by design. */
    fun channelCheck(left: Boolean): FloatArray {
        val mono = generate(HrtfStimulus.BROADBAND, 2026)
        val stereo = FloatArray(mono.size * 2)
        for (i in mono.indices) stereo[2*i + if (left) 0 else 1] = mono[i]
        return matchLevels(listOf(stereo)).single()
    }
}
