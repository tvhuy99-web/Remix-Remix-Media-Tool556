package com.aistudio.mediatool.core.media

import java.io.File
import java.io.RandomAccessFile

/** Repair only our fixed-format, 44-byte PCM recording files. */
internal object WavRecovery {
    const val SAMPLE_RATE = 44_100
    const val CHANNELS = 2
    const val BITS_PER_SAMPLE = 16
    private const val FRAME_BYTES = CHANNELS * BITS_PER_SAMPLE / 8
    val maxAlignedPcmBytes = WavHeader.MAX_PCM_BYTES / FRAME_BYTES * FRAME_BYTES

    fun repair(file: File): Long {
        require(file.isFile) { "Không tìm thấy bản ghi WAV" }
        RandomAccessFile(file, "rw").use { raf ->
            val bytes = raf.length() - WavHeader.HEADER_SIZE
            require(bytes >= FRAME_BYTES && bytes <= WavHeader.MAX_PCM_BYTES) {
                "Bản ghi WAV không có dữ liệu PCM hợp lệ"
            }
            val old = ByteArray(WavHeader.HEADER_SIZE)
            raf.readFully(old)
            val expected = WavHeader.create(0, SAMPLE_RATE, CHANNELS, BITS_PER_SAMPLE)
            // Old builds wrote a zero header. Ignore only the two size fields.
            val knownHeader = old.all { it == 0.toByte() } ||
                old.indices.all { i -> i in 4..7 || i in 40..43 || old[i] == expected[i] }
            require(knownHeader) { "Định dạng WAV không phải bản ghi PCM của ứng dụng" }
            val aligned = bytes / FRAME_BYTES * FRAME_BYTES
            raf.setLength(WavHeader.HEADER_SIZE + aligned)
            raf.seek(0)
            raf.write(WavHeader.create(aligned, SAMPLE_RATE, CHANNELS, BITS_PER_SAMPLE))
            raf.fd.sync()
            return aligned
        }
    }
}
