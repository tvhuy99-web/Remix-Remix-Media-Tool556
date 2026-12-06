package com.aistudio.mediatool.core.spatial

/**
 * Final encoder-side protection after all spatial and tempo processing. The
 * 4x oversampled limiter uses -1.5 dBFS ceiling and no automatic makeup gain.
 * This is a conservative inter-sample peak guard, not a guarantee of the
 * decoded peak of every lossy codec or a standards-certified true peak meter.
 */
internal object SpatialExportFilters {
    const val PEAK_GUARD = "aresample=192000,alimiter=limit=0.841395:attack=5:release=60:level=0:latency=1,aresample=48000"
    const val DITHER_24 = "aresample=osf=s32:output_sample_bits=24:dither_method=triangular"

    fun finalChain(speedPitch: String?, extension: String): String = buildList {
        speedPitch?.let { add(it) }
        add(PEAK_GUARD)
        if (extension.equals("wav", true) || extension.equals("flac", true)) add(DITHER_24)
    }.joinToString(",")

    fun codecArgs(extension: String, fallback: String): String = when (extension.lowercase()) {
        "wav" -> "-c:a pcm_s24le"
        "flac" -> "-c:a flac -sample_fmt s32 -bits_per_raw_sample 24"
        else -> fallback
    }
}
