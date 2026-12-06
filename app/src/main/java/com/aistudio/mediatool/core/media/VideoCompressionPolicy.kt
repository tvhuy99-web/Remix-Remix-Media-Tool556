package com.aistudio.mediatool.core.media

import kotlin.math.roundToInt

object VideoCompressionPolicy {
    /** AAC target used by the hardware compressor. Kept explicit so file-size percentages are predictable. */
    const val TARGET_AUDIO_BITRATE = 128_000

    data class SizePlan(
        val sourceBytes: Long,
        val targetBytes: Long,
        val targetTotalBitrate: Int,
        val videoBitrate: Int,
        val audioBitrate: Int,
        val minimumVideoBitrate: Int,
        val estimatedFromMetadata: Boolean,
    ) {
        val feasible: Boolean get() = videoBitrate >= minimumVideoBitrate
        fun requireFeasible(): SizePlan {
            require(feasible) {
                "Dung lượng mục tiêu quá thấp để giữ chất lượng ở độ phân giải này. " +
                    "Hãy tăng tỷ lệ dung lượng hoặc chọn độ phân giải thấp hơn."
            }
            return this
        }
    }

    /**
     * Size-first planning. Reserve 2% of the target for mux overhead; do not inflate
     * the bitrate beyond the user's budget to satisfy a quality floor.
     * An impossible quality/size combination must be explicitly changed by the user.
     */
    fun plan(
        sourceBytes: Long, durationMs: Long, sourceBitrate: Int, sourceHeight: Int,
        outputHeight: Int?, targetPercent: Int, hasAudio: Boolean,
    ): SizePlan {
        require(durationMs > 0L) { "Không đọc được thời lượng video" }
        val sourceSize = if (sourceBytes > 0L) sourceBytes else {
            require(sourceBitrate > 0) { "Không đọc được dung lượng hoặc bitrate nguồn" }
            (sourceBitrate.toDouble() * durationMs / 8_000.0).toLong().coerceAtLeast(1L)
        }
        val targetSize = (sourceSize.toDouble() * targetPercent.coerceIn(10, 100) / 100.0)
            .toLong().coerceAtLeast(1L)
        val payloadRate = (targetSize.toDouble() * 8_000.0 * 0.98 / durationMs)
            .toLong().coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
        val audio = if (hasAudio) TARGET_AUDIO_BITRATE else 0
        val video = (payloadRate - audio).coerceAtLeast(0)
        return SizePlan(sourceSize, targetSize, payloadRate, video, audio,
            minVideoBitrateForHeight((outputHeight ?: sourceHeight).takeIf { it > 0 } ?: 1080),
            sourceBytes <= 0L)
    }

    fun resultMessage(sourceBytes: Long, outputBytes: Long, targetBytes: Long): String {
        if (sourceBytes <= 0L || outputBytes <= 0L) return "Nén video hoàn tất"
        val ratio = outputBytes.toDouble() * 100.0 / sourceBytes
        val size = java.lang.String.format(java.util.Locale.US, "%.1f%%", ratio)
        return when {
            outputBytes >= sourceBytes -> "Đầu ra $size bản gốc, không tiết kiệm dung lượng. Hãy kiểm tra trước khi lưu."
            targetBytes > 0L && outputBytes.toDouble() > targetBytes.toDouble() * 1.05 ->
                "Đầu ra $size bản gốc, vượt mục tiêu dung lượng. Hãy kiểm tra trước khi lưu."
            else -> "Nén hoàn tất: $size dung lượng bản gốc"
        }
    }

    fun requestedHeight(resolutionIndex: Int): Int? = when (resolutionIndex) {
        1 -> 720
        2 -> 480
        else -> null
    }

    /**
     * Resolves display height accounting for container rotation metadata (90/270 deg portrait videos).
     */
    fun displayHeight(rawWidth: Int, rawHeight: Int, rotationDegrees: Int): Int {
        val normalizedRotation = ((rotationDegrees % 360) + 360) % 360
        return if ((normalizedRotation == 90 || normalizedRotation == 270) && rawWidth > 0) {
            rawWidth
        } else {
            rawHeight
        }
    }

    fun effectiveHeight(sourceHeight: Int, resolutionIndex: Int): Int? {
        val requested = requestedHeight(resolutionIndex) ?: return null
        if (sourceHeight <= 0 || sourceHeight <= requested) return null
        return requested
    }

    /** Resolution-aware minimum video bitrate floor to avoid severe macroblocking at high resolutions. */
    fun minVideoBitrateForHeight(height: Int): Int = when {
        height <= 0 -> 300_000
        height <= 480 -> 300_000
        height <= 720 -> 600_000
        height <= 1080 -> 1_200_000
        else -> 2_000_000
    }

    /**
     * The UI percentage is a target FILE-SIZE ratio, not a subjective quality score.
     *
     * For a video whose duration is unchanged, output size is approximately proportional to
     * total bitrate. Therefore 70% means target total bitrate ~= 70% of the source total bitrate.
     * The AAC budget is subtracted so video + audio together stay close to the requested ratio.
     * Container overhead and device encoder behaviour can still introduce a small deviation.
     */
    fun targetVideoBitrate(
        sourceBitrate: Int,
        sourceHeight: Int,
        outputHeight: Int?,
        qualityPercent: Int,
    ): Int {
        val targetPercent = qualityPercent.coerceIn(10, 100)
        val effectiveOutHeight = (outputHeight ?: sourceHeight).takeIf { it > 0 } ?: 1080
        val minVideoBitrate = minVideoBitrateForHeight(effectiveOutHeight)
        val minTotalBitrate = minVideoBitrate + TARGET_AUDIO_BITRATE

        if (sourceBitrate > 0) {
            val targetTotalBitrate = (sourceBitrate.toLong() * targetPercent / 100L)
                .coerceAtLeast(minTotalBitrate.toLong())
            return (targetTotalBitrate - TARGET_AUDIO_BITRATE)
                .coerceAtLeast(minVideoBitrate.toLong())
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
        }

        // Metadata bitrate is occasionally unavailable. In that case use a conservative
        // resolution-aware baseline, still scaled linearly by the requested size percentage.
        val baselineTotalBitrate = when {
            effectiveOutHeight <= 480 -> 2_000_000
            effectiveOutHeight <= 720 -> 4_000_000
            effectiveOutHeight <= 1080 -> 8_000_000
            effectiveOutHeight <= 1440 -> 12_000_000
            else -> 20_000_000
        }
        val targetTotalBitrate = (baselineTotalBitrate * (targetPercent / 100.0)).roundToInt()
        return (targetTotalBitrate - TARGET_AUDIO_BITRATE).coerceAtLeast(minVideoBitrate)
    }

    fun targetTotalBitrate(sourceBitrate: Int, targetPercent: Int): Int =
        if (sourceBitrate > 0) {
            (sourceBitrate.toLong() * targetPercent.coerceIn(10, 100) / 100L)
                .coerceAtLeast(MIN_TOTAL_BITRATE.toLong())
                .coerceAtMost(Int.MAX_VALUE.toLong())
                .toInt()
        } else {
            0
        }

    private const val MIN_VIDEO_BITRATE = 300_000
    private const val MIN_TOTAL_BITRATE = MIN_VIDEO_BITRATE + TARGET_AUDIO_BITRATE
}
