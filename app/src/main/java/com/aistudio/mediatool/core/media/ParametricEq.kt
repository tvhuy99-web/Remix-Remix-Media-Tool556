package com.aistudio.mediatool.core.media

import kotlin.math.*

enum class EqFilterType(val label: String, val ffmpegName: String, val hasGain: Boolean) {
    BELL("Bell", "equalizer", true),
    LOW_SHELF("Low Shelf", "bass", true),
    HIGH_SHELF("High Shelf", "treble", true),
    HIGH_PASS("High Pass", "highpass", false),
    LOW_PASS("Low Pass", "lowpass", false),
    NOTCH("Notch", "bandreject", false),
}

data class ParametricEqBand(
    val enabled: Boolean,
    val type: EqFilterType,
    val frequencyHz: Float,
    val gainDb: Float,
    val q: Float,
) {
    init {
        require(frequencyHz in 20f..20_000f && gainDb in -15f..15f && q in 0.3f..10f)
    }

    val bypassed: Boolean get() = !enabled || (type.hasGain && abs(gainDb) < 0.0001f)

    fun filter(sampleRate: Int, timeline: String = ""): String? {
        if (bypassed) return null
        require(frequencyHz < sampleRate / 2f) {
            "EQ: tần số ${frequencyHz.roundToInt()} Hz vượt giới hạn của nguồn $sampleRate Hz"
        }
        val gain = if (type.hasGain) ":g=$gainDb" else ""
        return "${type.ffmpegName}=f=$frequencyHz:width_type=q:width=$q$gain:precision=f64$timeline"
    }

    fun encode(): String = listOf(enabled, type.name, frequencyHz, gainDb, q).joinToString("|")

    /** RBJ biquad magnitude for the on-screen reference response (48 kHz). */
    fun responseDb(hz: Double, sampleRate: Int): Double {
        if (bypassed || frequencyHz >= sampleRate / 2.0) return 0.0
        val w0 = 2 * PI * frequencyHz / sampleRate
        val c = cos(w0)
        val a = 10.0.pow(gainDb / 40.0)
        val alpha = sin(w0) / (2 * q)
        val beta = 2 * sqrt(a) * alpha
        val coeff = when (type) {
            EqFilterType.BELL -> doubleArrayOf(1+alpha*a,-2*c,1-alpha*a,1+alpha/a,-2*c,1-alpha/a)
            EqFilterType.LOW_PASS -> doubleArrayOf((1-c)/2,1-c,(1-c)/2,1+alpha,-2*c,1-alpha)
            EqFilterType.HIGH_PASS -> doubleArrayOf((1+c)/2,-(1+c),(1+c)/2,1+alpha,-2*c,1-alpha)
            EqFilterType.NOTCH -> doubleArrayOf(1.0,-2*c,1.0,1+alpha,-2*c,1-alpha)
            EqFilterType.LOW_SHELF -> doubleArrayOf(
                a*((a+1)-(a-1)*c+beta), 2*a*((a-1)-(a+1)*c), a*((a+1)-(a-1)*c-beta),
                (a+1)+(a-1)*c+beta,-2*((a-1)+(a+1)*c),(a+1)+(a-1)*c-beta)
            EqFilterType.HIGH_SHELF -> doubleArrayOf(
                a*((a+1)+(a-1)*c+beta),-2*a*((a-1)+(a+1)*c),a*((a+1)+(a-1)*c-beta),
                (a+1)-(a-1)*c+beta,2*((a-1)-(a+1)*c),(a+1)-(a-1)*c-beta)
        }
        val w = 2 * PI * hz.coerceIn(0.0, sampleRate * 0.499999) / sampleRate
        fun magnitude(i: Int): Double = hypot(
            coeff[i] + coeff[i+1]*cos(w) + coeff[i+2]*cos(2*w),
            coeff[i+1]*sin(w) + coeff[i+2]*sin(2*w),
        )
        return (20 * log10((magnitude(0) / magnitude(3)).coerceAtLeast(1e-12))).coerceIn(-120.0, 120.0)
    }

    companion object {
        fun defaults(): List<ParametricEqBand> = listOf(60,230,910,3600,14000,40,120,1000,5000,18000)
            .mapIndexed { i, hz -> ParametricEqBand(i < 5, EqFilterType.BELL, hz.toFloat(), 0f, 1f) }
        fun decode(value: String): ParametricEqBand {
            val parts = value.split('|')
            require(parts.size == 5)
            return ParametricEqBand(parts[0].toBooleanStrict(), EqFilterType.valueOf(parts[1]),
                parts[2].toFloat(), parts[3].toFloat(), parts[4].toFloat())
        }
    }
}
