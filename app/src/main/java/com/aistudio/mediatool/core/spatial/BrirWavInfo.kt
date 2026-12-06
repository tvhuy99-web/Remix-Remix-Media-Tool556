package com.aistudio.mediatool.core.spatial

import android.content.Context
import com.aistudio.mediatool.core.MediaResourceManager

/** Shared estimate for the complete impulse response, not a duration cutoff. */
internal data class BrirWavInfo(
    val sampleRate: Int,
    val channels: Int,
    val frames: Long,
    val dataBytes: Long,
) {
    fun targetFrames(rate: Int): Long {
        require(rate in 8_000..192_000 && sampleRate in 8_000..192_000 && frames > 0L)
        return maxOf(1L, (frames * rate + sampleRate - 1) / sampleRate)
    }

    // Keep this conservative calculation in sync with TrueStereoBrirConvolver.
    fun peakBytes(rate: Int, blockSize: Int): Long {
        val target = targetFrames(rate)
        val speakers = if (channels >= 14) 7L else 2L
        val filters = speakers * 2
        return 32L * MIB + dataBytes + 4L * filters * (frames + target) +
            16L * (filters + speakers) * (target + 8L * blockSize) + 20L * target
    }

    fun requireAdmission(context: Context, rate: Int, blockSize: Int) {
        val bytes = peakBytes(rate, blockSize)
        val memory = MediaResourceManager.memory(context)
        require(bytes <= 256L * MIB && !memory.lowMemory &&
            memory.availableBytes - memory.thresholdBytes >= bytes + 64L * MIB) {
            "Không đủ tài nguyên để nạp toàn bộ BRIR (ước tính ${(bytes + MIB - 1) / MIB} MiB). Không cắt bớt đuôi vang."
        }
    }

    private companion object { const val MIB = 1024L * 1024L }
}
