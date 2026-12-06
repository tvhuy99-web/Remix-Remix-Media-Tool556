package com.aistudio.mediatool.core.media

/** Stable IDs: the first four entries retain the existing settings indices.
 * FLAC_AUTO preserves the legacy encoder's sample-format negotiation.
 */
enum class AudioOutputFormat(val extension: String, val label: String, val codecArgs: String) {
    M4A("m4a", "M4A (AAC)", "-c:a aac"),
    MP3("mp3", "MP3", "-c:a libmp3lame"),
    WAV16("wav", "WAV 16-bit", "-c:a pcm_s16le"),
    FLAC_AUTO("flac", "FLAC (tự động)", "-c:a flac"),
    WAV24("wav", "WAV 24-bit", "-c:a pcm_s24le"),
    WAV_FLOAT32("wav", "WAV float32", "-c:a pcm_f32le"),
    FLAC24("flac", "FLAC 24-bit", "-c:a flac -sample_fmt s32 -bits_per_raw_sample 24"),
    FLAC16("flac", "FLAC 16-bit", "-c:a flac -sample_fmt s16");

    val lossless: Boolean get() = extension == "wav" || extension == "flac"

    fun bitrateArgs(bitrate: Int): String = if (lossless) "" else "-b:a ${bitrate / 1000}k"
    fun encodingArgs(bitrate: Int): String = listOf(codecArgs, bitrateArgs(bitrate))
        .filter { it.isNotBlank() }.joinToString(" ")

    companion object {
        val conversionOptions = listOf(M4A, WAV16, MP3, WAV24, WAV_FLOAT32, FLAC24, FLAC16, FLAC_AUTO)
        fun fromSettings(index: Int, losslessSelected: Boolean): AudioOutputFormat {
            val format = entries.getOrElse(index) { M4A }
            return if (losslessSelected && !format.lossless) FLAC_AUTO else format
        }
    }
}
