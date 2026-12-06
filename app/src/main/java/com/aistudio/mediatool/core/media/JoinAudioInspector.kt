package com.aistudio.mediatool.core.media

import com.arthenica.ffmpegkit.FFprobeKit
import kotlin.math.roundToLong

internal object JoinAudioInspector {
    fun probe(path: String): JoinAudioSource {
        val media = FFprobeKit.getMediaInformation(path).mediaInformation
            ?: error("Không đọc được thông tin âm thanh nguồn")
        val stream = media.streams.firstOrNull { it.type == "audio" } ?: error("Tệp không chứa âm thanh")
        val properties = stream.allProperties
        val channels = properties.optInt("channels",0)
        val sampleRate = stream.sampleRate?.toIntOrNull() ?: 0
        val layout = properties.optString("channel_layout").takeIf { it.isNotBlank() && it != "unknown" }
            ?: when (channels) { 1 -> "mono"; 2 -> "stereo"; else -> "" }
        val codec = properties.optString("codec_name")
        val bits = properties.optString("bits_per_raw_sample").toIntOrNull()?.takeIf { it > 0 }
            ?: properties.optInt("bits_per_sample",0).takeIf { it > 0 }
            ?: when (codec) {
                "pcm_u8" -> 8; "pcm_s16le" -> 16; "pcm_s24le" -> 24
                "pcm_s32le","pcm_f32le" -> 32; "pcm_f64le" -> 64; else -> 0
            }
        val duration = properties.optString("duration").toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }
            ?: media.duration?.toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 } ?: 0.0
        require(sampleRate in 8_000..192_000 && channels > 0) { "Không đọc được sample rate hoặc số kênh nguồn" }
        return JoinAudioSource(path,codec,sampleRate,channels,layout,
            properties.optString("sample_fmt"),bits,(duration*1000).roundToLong())
    }
}
