package com.aistudio.mediatool.core.spatial.environment

import com.aistudio.mediatool.core.spatial.SpatialLoopSeam
import java.io.File
import java.io.RandomAccessFile

/** Prepared at import, not in the audio callback. A stereo pair shares the
 * decision and envelope, so a discontinuity in either ear cannot move the image.
 * No PCM is rewritten; only actual loop boundaries are smoothed. */
class EnvironmentLoopSeam internal constructor(private val seam: SpatialLoopSeam, private val channel: Int) {
    internal fun apply(samples: FloatArray, offset: Int, count: Int, cursor: Long,
                       headWrap: Boolean, tailWrap: Boolean) =
        seam.applyMono(samples, offset, count, cursor, headWrap, tailWrap, channel)

    companion object {
        internal fun read(files: List<File>, frames: Long, sampleRate: Int): List<EnvironmentLoopSeam> {
            require(files.size in 1..2 && frames > 0)
            val endpoints = files.map { file ->
                RandomAccessFile(file, "r").use { reader ->
                    require(reader.length() == Math.multiplyExact(frames, 4L))
                    fun sample(frame: Long): Float {
                        reader.seek(frame * 4L)
                        return Float.fromBits(Integer.reverseBytes(reader.readInt())).also {
                            require(it.isFinite()) { "PCM nguồn có mẫu không hợp lệ ở mép vòng lặp." }
                        }
                    }
                    floatArrayOf(sample(0), sample(minOf(1L, frames - 1)),
                        sample(maxOf(0L, frames - 2)), sample(frames - 1))
                }
            }
            val l = endpoints.first()
            val r = endpoints.last()
            val seam = SpatialLoopSeam(frames, sampleRate,
                floatArrayOf(l[0], r[0], l[1], r[1]),
                floatArrayOf(l[2], r[2], l[3], r[3]))
            return files.indices.map { EnvironmentLoopSeam(seam, it) }
        }
    }
}
