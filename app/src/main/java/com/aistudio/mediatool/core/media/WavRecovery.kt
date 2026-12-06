package com.aistudio.mediatool.core.media

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Repairs only canonical recording headers, including the legacy zero header. */
internal object WavRecovery {
    const val SAMPLE_RATE = 44_100
    const val CHANNELS = 2
    const val BITS_PER_SAMPLE = 16
    val maxAlignedPcmBytes = RecordingPcmFormat.LEGACY.maxPcmBytes

    fun repair(file: File, expectedFormat: RecordingPcmFormat? = null): Long {
        require(file.isFile) { "Không tìm thấy bản ghi WAV" }
        RandomAccessFile(file, "rw").use { raf ->
            require(raf.length() > WavHeader.HEADER_SIZE) { "Bản ghi không có PCM" }
            val first = ByteArray(WavHeader.HEADER_SIZE).also { raf.readFully(it) }
            val candidates = expectedFormat?.let { listOf(it) } ?: RecordingPcmFormat.supportedCaptures
            val format = if (first.all { it == 0.toByte() }) {
                require(expectedFormat == null || expectedFormat == RecordingPcmFormat.LEGACY)
                RecordingPcmFormat.LEGACY
            } else candidates.firstOrNull { candidate ->
                if (raf.length() < candidate.headerBytes) false else {
                    raf.seek(0L)
                    candidate.matchesHeader(ByteArray(candidate.headerBytes).also { raf.readFully(it) })
                }
            } ?: error("Định dạng WAV không phải bản ghi PCM của ứng dụng")
            val bytes = raf.length() - format.headerBytes
            require(bytes in format.frameBytes.toLong()..format.maxPcmBytes+1) { "Bản ghi WAV vượt giới hạn PCM" }
            raf.seek(0L)
            val old = ByteArray(format.headerBytes).also { raf.readFully(it) }
            val declared = ByteBuffer.wrap(old).order(ByteOrder.LITTLE_ENDIAN)
                .getInt(format.dataSizeOffset).toLong() and 0xffff_ffffL
            // Keep a valid odd-sized mono 24-bit data chunk's RIFF pad out of the PCM length.
            val aligned = if (declared > 0 && declared % format.frameBytes == 0L &&
                bytes == declared + declared % 2) declared else bytes / format.frameBytes * format.frameBytes
            require(aligned in format.frameBytes.toLong()..format.maxPcmBytes)
            raf.setLength(format.headerBytes + aligned + aligned % 2)
            if (aligned % 2 != 0L) { raf.seek(format.headerBytes + aligned); raf.write(0) }
            raf.seek(0)
            raf.write(format.header(aligned))
            raf.fd.sync()
            return aligned
        }
    }
}
