package com.aistudio.mediatool.core.ml

import kotlin.math.min

/** Validates AI PCM and applies short linear crossfades across segment boundaries. */
internal object VoiceCleanupPcmOutput {
    /** 16 ms crossfade at 48 kHz eliminates audible clicks at segment seams. */
    const val DEFAULT_SEAM_CROSSFADE_SAMPLES = 768

    fun validatedSample(sample: Float): Float {
        require(sample.isFinite()) { "Đầu ra MossFormer2 chứa giá trị không hữu hạn" }
        return sample
    }

    /**
     * Blends the start of a newly enhanced segment with the overlapping tail from the previous
     * segment in-place, preserving exact sample count and continuity.
     */
    fun applySeamCrossfade(
        previousOverlapTail: FloatArray,
        previousTailLength: Int,
        currentSegment: FloatArray,
        currentOffset: Int,
        currentCount: Int,
    ): Int {
        val fadeSamples = min(previousTailLength, currentCount)
        if (fadeSamples <= 0) return 0
        val denominator = (fadeSamples + 1).toFloat()
        for (index in 0 until fadeSamples) {
            val weight = (index + 1).toFloat() / denominator
            val targetIndex = currentOffset + index
            currentSegment[targetIndex] =
                previousOverlapTail[index] * (1f - weight) + currentSegment[targetIndex] * weight
        }
        return fadeSamples
    }
}
