package com.aistudio.mediatool.core.ml

/** Opt-in conservative detail protection; not a trained voice activity detector. */
enum class VoiceDetailProtection(val label: String, val maxDryRetention: Float) {
    OFF("Tắt", 0f),
    NATURAL("Bảo vệ phụ âm / chi tiết", 0.30f),
    SINGING("Bảo vệ hòa âm giọng hát (thử nghiệm)", 0.40f);

    companion object {
        fun fromName(name: String?) = entries.firstOrNull { it.name == name } ?: OFF
    }
}

enum class VoiceCleanupPreset(val label: String, val strength: Int, val protection: VoiceDetailProtection) {
    NATURAL("Bảo toàn giọng tự nhiên", 40, VoiceDetailProtection.NATURAL),
    BALANCED("Cân bằng", 65, VoiceDetailProtection.OFF),
    STRONG("Làm sạch mạnh", 85, VoiceDetailProtection.OFF),
    SINGING("Giọng hát (thử nghiệm)", 30, VoiceDetailProtection.SINGING);
}

internal object VoicePreservationPolicy {
    /** Smooth spectral taper protects attenuated detail in 2–8 kHz. It never
     * raises a model's >unity mask or changes FFT, segment size or overlap.
     * The amount of residual background noise can increase, hence opt-in.
     */
    fun protectMaskInPlace(mask: FloatArray, bins: Int, sampleRate: Int, fftSize: Int, mode: VoiceDetailProtection) {
        if (mode == VoiceDetailProtection.OFF) return
        require(bins > 0 && mask.size % bins == 0 && sampleRate > 0 && fftSize > 0)
        val weights = FloatArray(bins) { bin ->
            val hz = bin.toFloat() * sampleRate / fftSize
            val band = minOf(((hz - 1_000f) / 1_000f).coerceIn(0f,1f),
                ((12_000f-hz)/4_000f).coerceIn(0f,1f))
            val base = if (mode == VoiceDetailProtection.SINGING) 0.35f else 0f
            mode.maxDryRetention * (base + (1f-base)*band)
        }
        for (index in mask.indices) {
            val raw = mask[index]
            require(raw.isFinite())
            if (raw < 1f) {
                val dry = weights[index % bins]
                mask[index] = 1f - (1f-raw.coerceAtLeast(0f))*(1f-dry)
            }
        }
    }

    /** Matching a loud noisy source should not amplify residual noise without limit. */
    fun automaticGain(requested: Double, mode: VoiceDetailProtection, loudness: VoiceCleanupLoudnessMode): Double =
        if (mode != VoiceDetailProtection.OFF && loudness == VoiceCleanupLoudnessMode.MATCH_SOURCE)
            requested.coerceAtMost(6.0)
        else requested

    fun comparisonGains(sourceLufs: Double?, outputLufs: Double?): Pair<Float,Float>? {
        if (sourceLufs == null || outputLufs == null || !sourceLufs.isFinite() || !outputLufs.isFinite()) return null
        val target = minOf(sourceLufs, outputLufs)
        fun attenuation(lufs: Double) = Math.pow(10.0,(target-lufs)/20.0).toFloat().coerceIn(0f,1f)
        return attenuation(sourceLufs) to attenuation(outputLufs)
    }
}
