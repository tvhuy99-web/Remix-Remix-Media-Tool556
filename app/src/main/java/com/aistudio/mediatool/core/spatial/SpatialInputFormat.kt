package com.aistudio.mediatool.core.spatial

/** Modes 1/2 render at source rate, with identical supported channel counts.
 * Mono is duplicated at unity (not FFmpeg's default mono-to-stereo rematrix).
 * Other layouts must be converted explicitly before entering this pipeline.
 */
internal data class SpatialInputFormat(val sampleRate: Int, val channels: Int, val channelMask: Int? = null) {
    init {
        require(supports(channels, sampleRate)) {
            "Không gian 3D hỗ trợ mono, stereo, 5.1 và 7.1 ở 8–192 kHz; nguồn này có $channels kênh, $sampleRate Hz."
        }
    }

    val engineChannels: Int get() = if (channels == 1) 2 else channels

    fun ffmpegDecodeArgs(): String = buildString {
        if (channels == 1) append("-af \"pan=stereo|c0=c0|c1=c0\" ")
        if (channels > 2 && channelMask != null) {
            requireKnownLayout(channels, channelMask)
            val layout = when (channelMask) {
                0xFC -> "5.1"
                0x183C -> "5.1(side)"
                0x18FC -> "7.1"
                else -> error("Sơ đồ kênh không hợp lệ")
            }
            val map = (0 until channels).joinToString("|") { "c$it=c$it" }
            append("-af \"pan=$layout|$map\" -channel_layout \"$layout\" ")
        }
        append("-ac $engineChannels -ar $sampleRate")
    }

    companion object {
        // Android position masks: FL/FR/FC/LFE/BL/BR = 0xFC,
        // FL/FR/FC/LFE/SL/SR = 0x183C; 7.1 = both pairs.
        // The renderer expects the Android ascending-position order.
        fun channelsForMask(mask: Int): Int? = when(mask) {
            0xFC, 0x183C -> 6
            0x18FC -> 8
            else -> null
        }

        fun requireKnownLayout(channels: Int, mask: Int?) {
            if (channels == 6) require(mask == 0xFC || mask == 0x183C) {
                "Không xác định được sơ đồ 5.1 (Side/Back); hãy chuyển nguồn sang sơ đồ kênh chuẩn."
            }
            if (channels == 8) require(mask == 0x18FC) {
                "Không xác định được sơ đồ 7.1 chuẩn; hãy chuyển nguồn sang sơ đồ kênh chuẩn."
            }
        }
        fun supports(channels: Int, sampleRate: Int): Boolean =
            sampleRate in 8_000..192_000 && (channels == 1 || channels == 2 || channels == 6 || channels == 8)
    }
}
