package com.aistudio.mediatool.core.media

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

enum class RecordingSampleFormat(val bits: Int, val floatingPoint: Boolean) {
    PCM16(16,false), PCM24(24,false), FLOAT32(32,true)
}

enum class RecordingProfile(val label: String, val sampleFormat: RecordingSampleFormat?, val flac: Boolean) {
    AAC("AAC / M4A",null,false),
    WAV16("WAV 16-bit",RecordingSampleFormat.PCM16,false),
    WAV24("WAV 24-bit",RecordingSampleFormat.PCM24,false),
    WAV_FLOAT32("WAV float32",RecordingSampleFormat.FLOAT32,false),
    FLAC16("FLAC 16-bit",RecordingSampleFormat.PCM16,true),
    FLAC24("FLAC 24-bit",RecordingSampleFormat.PCM24,true);

    fun pcm(internal: Boolean): RecordingPcmFormat =
        RecordingPcmFormat(if (internal) 44_100 else 48_000, if (internal) 2 else 1,
            requireNotNull(sampleFormat))

    companion object {
        fun fromName(name: String?, internal: Boolean): RecordingProfile {
            val profile = entries.firstOrNull { it.name == name } ?: if (internal) WAV16 else AAC
            return if (internal && profile == AAC) WAV16 else profile
        }
    }
}

/** The recorder writes a canonical PCM or IEEE float RIFF header; float has a
 * WAVEFORMATEX fmt chunk and a fact chunk, not a PCM32 format tag.
 */
data class RecordingPcmFormat(val sampleRate: Int, val channels: Int, val sampleFormat: RecordingSampleFormat) {
    init { require(sampleRate in 8_000..192_000 && channels in 1..2) }
    val bytesPerSample = sampleFormat.bits / 8
    val frameBytes = channels * bytesPerSample
    val headerBytes = if (sampleFormat.floatingPoint) 58 else 44
    val dataSizeOffset = headerBytes - 4
    val maxPcmBytes = (0xffff_ffffL - (headerBytes-8) - 1) / frameBytes * frameBytes
    val bytesPerSecond = sampleRate.toLong() * frameBytes

    fun header(pcmBytes: Long): ByteArray {
        require(pcmBytes in 0..maxPcmBytes && pcmBytes % frameBytes == 0L)
        val buffer = ByteBuffer.allocate(headerBytes).order(ByteOrder.LITTLE_ENDIAN)
        fun ascii(s: String) { buffer.put(s.toByteArray(Charsets.US_ASCII)) }
        ascii("RIFF"); buffer.putInt((pcmBytes + headerBytes - 8 + pcmBytes % 2).toInt())
        ascii("WAVE"); ascii("fmt "); buffer.putInt(if (sampleFormat.floatingPoint) 18 else 16)
        buffer.putShort((if (sampleFormat.floatingPoint) 3 else 1).toShort())
        buffer.putShort(channels.toShort()); buffer.putInt(sampleRate)
        buffer.putInt(bytesPerSecond.toInt()); buffer.putShort(frameBytes.toShort())
        buffer.putShort(sampleFormat.bits.toShort())
        if (sampleFormat.floatingPoint) {
            buffer.putShort(0); ascii("fact"); buffer.putInt(4)
            buffer.putInt((pcmBytes / frameBytes).toInt())
        }
        ascii("data"); buffer.putInt(pcmBytes.toInt())
        return buffer.array()
    }

    internal fun matchesHeader(header: ByteArray): Boolean {
        if (header.size != headerBytes) return false
        val expected = header(0)
        return expected.indices.all { i ->
            i in 4..7 || i in dataSizeOffset..dataSizeOffset+3 ||
                (sampleFormat.floatingPoint && i in 46..49) || expected[i] == header[i]
        }
    }

    internal fun writeSample(value: Float, destination: ByteBuffer) {
        require(value.isFinite()) { "AudioRecord trả mẫu PCM không hữu hạn" }
        when (sampleFormat) {
            RecordingSampleFormat.PCM16 -> destination.putShort((value.coerceIn(-1f,1f)*32768f).roundToInt().coerceIn(-32768,32767).toShort())
            RecordingSampleFormat.PCM24 -> {
                val integer = (value.coerceIn(-1f,1f)*8388608f).roundToInt().coerceIn(-8388608,8388607)
                destination.put(integer.toByte()).put((integer shr 8).toByte()).put((integer shr 16).toByte())
            }
            RecordingSampleFormat.FLOAT32 -> destination.putFloat(value)
        }
    }

    companion object {
        val LEGACY = RecordingPcmFormat(44_100,2,RecordingSampleFormat.PCM16)
        internal val supportedCaptures = RecordingSampleFormat.entries.flatMap {
            listOf(RecordingPcmFormat(44_100,2,it), RecordingPcmFormat(48_000,1,it))
        }
    }
}
