package com.aistudio.mediatool.core.media

import kotlin.math.roundToLong

internal enum class JoinAudioMode(val label: String) {
    SETTINGS("Theo cài đặt (mã hóa một lần)"),
    COPY("Nối nguyên bản (stream copy)"),
    LOSSLESS("Nối lossless (tự bảo toàn độ sâu bit)"),
    CROSSFADE("Nối lossless có crossfade"),
}

internal enum class JoinFadeCurve(val label: String, val ffmpeg: String) {
    LINEAR("Linear", "tri"),
    EQUAL_POWER("Equal Power", "qsin"),
    S_CURVE("Chữ S", "hsin"),
}

internal data class JoinAudioSource(
    val path: String,
    val codec: String,
    val sampleRate: Int,
    val channels: Int,
    val layout: String,
    val sampleFormat: String,
    val bits: Int,
    val durationMs: Long,
) {
    val floating: Boolean get() = sampleFormat.startsWith("flt") || sampleFormat.startsWith("dbl") || codec.startsWith("pcm_f")
    val precision: Int get() = when {
        sampleFormat.startsWith("dbl") || codec.startsWith("pcm_f64") -> 64
        floating -> 32
        bits > 0 -> bits
        sampleFormat.startsWith("s32") -> 32
        sampleFormat.startsWith("s16") -> 16
        sampleFormat.startsWith("u8") -> 8
        else -> 64 // unknown must never silently be quantized in strict lossless mode
    }
}

internal data class JoinAudioPlan(
    val mode: JoinAudioMode,
    val outputFormat: AudioOutputFormat,
    val inputRate: Int,
    val outputLayout: String,
    val graph: String,
    val expectedDurationMs: Long,
    val appliedCrossfadesMs: List<Long>,
    val copyExtension: String? = null,
    val verifyPcmCodec: String? = null,
) {
    val extension get() = copyExtension ?: outputFormat.extension

    companion object {
        private val copyCodecs = setOf("pcm_u8","pcm_s16le","pcm_s24le","pcm_s32le","pcm_f32le","pcm_f64le","flac")
        fun build(sources: List<JoinAudioSource>, mode: JoinAudioMode, preferred: AudioOutputFormat,
                  globalFadeSeconds: Double, crossfadeSeconds: Double, curve: JoinFadeCurve): JoinAudioPlan {
            require(sources.size >= 2)
            require(sources.all { it.sampleRate > 0 && it.channels > 0 && it.durationMs >= 0 })
            val first = sources.first()
            val totalMs = if (sources.all { it.durationMs > 0 }) sources.sumOf { it.durationMs } else 0L
            if (mode == JoinAudioMode.COPY) {
                require(first.codec in copyCodecs && first.bits > 0 && first.layout.isNotBlank() &&
                    sources.all { it.codec == first.codec && it.sampleRate == first.sampleRate &&
                        it.channels == first.channels && it.layout == first.layout &&
                        it.sampleFormat == first.sampleFormat && it.bits == first.bits }) {
                    "Nối nguyên bản chỉ dùng khi các luồng PCM/FLAC giống codec, sample rate, kênh và độ sâu bit. Hãy chọn Nối lossless."
                }
                val verify = if (first.codec == "flac") when (first.bits) {
                    in 1..16 -> "pcm_s16le"
                    in 17..24 -> "pcm_s24le"
                    in 25..32 -> "pcm_s32le"
                    else -> error("Độ sâu bit FLAC không được hỗ trợ")
                } else first.codec
                return JoinAudioPlan(mode, preferred, first.sampleRate, first.layout, "", totalMs,
                    emptyList(), if (first.codec == "flac") "flac" else "wav", verify)
            }

            val rate = if (mode == JoinAudioMode.SETTINGS) 48000 else sources.maxOf { it.sampleRate }
            val sameLayout = sources.all { it.layout == first.layout && it.channels == first.channels }
            val layout = when {
                mode == JoinAudioMode.SETTINGS -> "stereo"
                sameLayout && first.layout.isNotBlank() -> first.layout
                sources.all { it.channels in 1..2 } -> if (sources.all { it.channels == 1 }) "mono" else "stereo"
                else -> error("Không tự chuyển đổi bố trí kênh đa kênh khác nhau. Hãy chọn các tệp cùng bố trí kênh.")
            }
            require(layout.matches(Regex("[A-Za-z0-9_.()]+"))) { "Bố trí kênh không được hỗ trợ: $layout" }
            val maxBits = sources.maxOf { it.precision }
            val anyFloat = sources.any { it.floating }
            val changedRateOrLayout = sources.any { it.sampleRate != rate || it.layout != layout }
            val useFade = mode != JoinAudioMode.COPY && globalFadeSeconds > 0 && totalMs > 0
            val processed = changedRateOrLayout || mode == JoinAudioMode.CROSSFADE || useFade
            if (mode == JoinAudioMode.CROSSFADE) require(maxBits <= 32 &&
                sources.none { !it.floating && it.precision > 24 }) {
                "Crossfade float32 không bảo toàn toàn bộ độ chính xác PCM nguyên >24-bit hoặc float64."
            }
            val output = when (mode) {
                JoinAudioMode.SETTINGS -> preferred
                JoinAudioMode.CROSSFADE -> {
                    // A crossfade changes samples; keep float by default. User-selected
                    // 24-bit output is an explicit final quantization choice.
                    if (preferred in setOf(AudioOutputFormat.WAV24, AudioOutputFormat.FLAC24, AudioOutputFormat.WAV_FLOAT32))
                        preferred else AudioOutputFormat.WAV_FLOAT32
                }
                JoinAudioMode.LOSSLESS -> {
                    require(maxBits <= 32 && (anyFloat || maxBits <= 24) &&
                        sources.none { !it.floating && it.precision > 24 }) {
                        "Nguồn có PCM >24-bit số nguyên hoặc float64; dùng Nối nguyên bản nếu tương thích để giữ toàn bộ dữ liệu."
                    }
                    if (anyFloat || processed) AudioOutputFormat.WAV_FLOAT32
                    else if (maxBits > 16) {
                        if (preferred.extension == "flac") AudioOutputFormat.FLAC24
                        else if (preferred == AudioOutputFormat.WAV_FLOAT32) preferred else AudioOutputFormat.WAV24
                    } else when {
                        preferred.lossless && preferred != AudioOutputFormat.FLAC_AUTO -> preferred
                        preferred.extension == "flac" -> AudioOutputFormat.FLAC16
                        else -> AudioOutputFormat.WAV16
                    }
                }
                else -> error("invalid mode")
            }

            val fmt = when {
                mode == JoinAudioMode.SETTINGS -> "fltp"
                processed || anyFloat || output == AudioOutputFormat.WAV_FLOAT32 -> "flt"
                maxBits <= 16 -> "s16"
                else -> "s32"
            }
            val filters = mutableListOf<String>()
            sources.forEachIndexed { i, source ->
                val chain = mutableListOf<String>()
                if (source.sampleRate != rate) chain += "aresample=$rate:filter_size=64"
                chain += "aformat=sample_fmts=$fmt:sample_rates=$rate:channel_layouts=$layout"
                chain += "asetpts=N/SR/TB"
                filters += "[$i:a:0]${chain.joinToString(",")}[a$i]"
            }
            val fades = mutableListOf<Long>()
            var expected = totalMs
            if (mode == JoinAudioMode.CROSSFADE) {
                require(totalMs > 0 && crossfadeSeconds.isFinite() && crossfadeSeconds in 0.1..10.0)
                var previous = "[a0]"
                for (i in 1 until sources.size) {
                    val ms = minOf((crossfadeSeconds*1000).roundToLong(), sources[i-1].durationMs/2, sources[i].durationMs/2)
                    require(ms > 0) { "Đoạn quá ngắn để crossfade" }
                    val frames = (ms*rate.toDouble()/1000).roundToLong().coerceAtLeast(1)
                    fades += (frames*1000.0/rate).roundToLong()
                    val next = "[join_$i]"
                    filters += "$previous[a$i]acrossfade=ns=$frames:o=1:c1=${curve.ffmpeg}:c2=${curve.ffmpeg}$next"
                    previous = next
                }
                expected -= fades.sum()
                filters += "${previous}anull[out_concat]"
            } else {
                val labels = sources.indices.joinToString("") { "[a$it]" }
                filters += "${labels}concat=n=${sources.size}:v=0:a=1[out_concat]"
            }
            val last = mutableListOf<String>()
            // The explicit original and strict lossless paths never use global fades.
            if (mode == JoinAudioMode.SETTINGS && useFade) {
                val fade = AudioMath.clampedFadeDuration(globalFadeSeconds, expected/1000.0)
                last += "afade=t=in:st=0:d=$fade"
                last += "afade=t=out:st=${expected/1000.0-fade}:d=$fade"
            }
            if (mode == JoinAudioMode.CROSSFADE) last += TruePeakLimiter.filters(rate,-1.0)
            if (last.isEmpty()) last += "anull"
            filters += "[out_concat]${last.joinToString(",")}[outa]"
            return JoinAudioPlan(mode,output,rate,layout,filters.joinToString(";"),expected,fades)
        }
    }
}
