package com.aistudio.mediatool.core.spatial

import com.aistudio.mediatool.core.media.AudioOutputFormat

/** Final encoder-side protection after all spatial and tempo processing.
 * Preserve the existing spatial peak guard. Dither only at the selected
 * integer bit depth; floating point output must not be quantized to 24 bits.
 */
internal object SpatialExportFilters {
    const val PEAK_GUARD = "aresample=192000,alimiter=limit=0.841395:attack=5:release=60:level=0:latency=1,aresample=48000"
    const val DITHER_24 = "aresample=osf=s32:output_sample_bits=24:dither_method=triangular"
    const val DITHER_16 = "aresample=osf=s16:dither_method=triangular"

    fun resolveFormat(selection: SoundstageExportFormat, global: AudioOutputFormat): AudioOutputFormat = when(selection) {
        SoundstageExportFormat.DEFAULT -> if (global == AudioOutputFormat.FLAC_AUTO) AudioOutputFormat.FLAC24 else global
        SoundstageExportFormat.WAV -> AudioOutputFormat.WAV24
        SoundstageExportFormat.MP3_320 -> AudioOutputFormat.MP3
        SoundstageExportFormat.FLAC -> AudioOutputFormat.FLAC24
        SoundstageExportFormat.WAV_FLOAT32 -> AudioOutputFormat.WAV_FLOAT32
        SoundstageExportFormat.WAV16 -> AudioOutputFormat.WAV16
        SoundstageExportFormat.FLAC16 -> AudioOutputFormat.FLAC16
    }

    fun finalChain(speedPitch: String?, format: AudioOutputFormat): String = buildList {
        speedPitch?.let { add(it) }
        add(PEAK_GUARD)
        when(format) {
            AudioOutputFormat.WAV24, AudioOutputFormat.FLAC24, AudioOutputFormat.FLAC_AUTO -> add(DITHER_24)
            AudioOutputFormat.WAV16, AudioOutputFormat.FLAC16 -> add(DITHER_16)
            else -> Unit
        }
    }.joinToString(",")

    fun codecArgs(selection: SoundstageExportFormat, format: AudioOutputFormat, bitrate: Int): String =
        format.encodingArgs(if (selection == SoundstageExportFormat.MP3_320) 320_000 else bitrate)
}
