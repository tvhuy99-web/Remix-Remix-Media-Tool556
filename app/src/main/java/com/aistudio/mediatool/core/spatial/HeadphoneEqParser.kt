package com.aistudio.mediatool.core.spatial

import java.io.File

enum class EqFilterType(val nativeCode: Int) {
    PEAKING(0),
    LOW_SHELF(1),
    HIGH_SHELF(2),
}

data class EqBand(
    val type: EqFilterType,
    val freqHz: Float,
    val gainDb: Float,
    val q: Float,
)

data class HeadphoneEqProfile(
    val preampDb: Float = 0f,
    val bands: List<EqBand> = emptyList(),
) {
    val isActive: Boolean
        get() = bands.isNotEmpty() || preampDb != 0f
}

enum class HeadphoneEqPreset(val label: String) {
    OFF("Tắt"),
    STUDIO_NEUTRAL("Trung tính Studio"),
    HARMAN_BALANCED("Harman cân bằng"),
    CUSTOM_AUTOEQ("Tệp AutoEQ (.txt)"),
    ;

    companion object {
        fun fromName(value: String?): HeadphoneEqPreset =
            entries.firstOrNull { it.name == value } ?: OFF
    }
}

/**
 * Parses standard AutoEQ Parametric EQ `.txt` files (Preamp + up to 10 ON PK/LSC/HSC filters).
 */
object HeadphoneEqParser {
    const val MAX_BANDS = 10

    private data class EqFileKey(val path: String, val size: Long, val modified: Long)
    private val parsedFiles = object : LinkedHashMap<EqFileKey, HeadphoneEqProfile>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<EqFileKey, HeadphoneEqProfile>?): Boolean = size > 12
    }

    @Synchronized private fun resolveCustom(file: File): HeadphoneEqProfile {
        val key = EqFileKey(file.canonicalPath, file.length(), file.lastModified())
        parsedFiles[key]?.let { return it }
        val profile = parse(file.readText())
        if (key.size == file.length() && key.modified == file.lastModified()) parsedFiles[key] = profile
        return profile
    }

    private val preampRegex = Regex("""(?i)^\s*Preamp:\s*([+-]?\d+(?:\.\d+)?)\s*dB""")
    private val filterRegex = Regex(
        """(?i)^\s*Filter\s+\d+:\s*ON\s+(PK|LSC|LS|HSC|HS)\s+Fc\s+(\d+(?:\.\d+)?)\s*Hz\s+Gain\s+([+-]?\d+(?:\.\d+)?)\s*dB(?:\s+Q\s+(\d+(?:\.\d+)?))?""",
    )

    fun parse(text: String): HeadphoneEqProfile {
        var preampDb = 0f
        val bands = mutableListOf<EqBand>()
        for (line in text.lineSequence()) {
            preampRegex.find(line)?.let { match ->
                preampDb = match.groupValues[1].toFloatOrNull()?.coerceIn(-18f, 12f) ?: 0f
                continue
            }
            if (bands.size >= MAX_BANDS) continue
            filterRegex.find(line)?.let { match ->
                val type = when (match.groupValues[1].uppercase()) {
                    "LSC", "LS" -> EqFilterType.LOW_SHELF
                    "HSC", "HS" -> EqFilterType.HIGH_SHELF
                    else -> EqFilterType.PEAKING
                }
                val freq = match.groupValues[2].toFloatOrNull()?.coerceIn(20f, 20_000f) ?: return@let
                val gain = match.groupValues[3].toFloatOrNull()?.coerceIn(-18f, 18f) ?: return@let
                val q = match.groupValues[4].toFloatOrNull()?.coerceIn(0.1f, 18f) ?: 0.707f
                bands += EqBand(type = type, freqHz = freq, gainDb = gain, q = q)
            }
        }
        return HeadphoneEqProfile(preampDb = preampDb, bands = bands)
    }

    fun resolve(preset: HeadphoneEqPreset, customPath: String?): HeadphoneEqProfile = when (preset) {
        HeadphoneEqPreset.OFF -> HeadphoneEqProfile()
        HeadphoneEqPreset.STUDIO_NEUTRAL -> HeadphoneEqProfile(
            preampDb = -1.5f,
            bands = listOf(
                EqBand(EqFilterType.LOW_SHELF, 90f, 1.0f, 0.71f),
                EqBand(EqFilterType.PEAKING, 3_200f, -1.5f, 1.8f),
                EqBand(EqFilterType.PEAKING, 7_500f, -2.0f, 2.5f),
                EqBand(EqFilterType.HIGH_SHELF, 11_000f, 1.0f, 0.71f),
            ),
        )
        HeadphoneEqPreset.HARMAN_BALANCED -> HeadphoneEqProfile(
            preampDb = -3.0f,
            bands = listOf(
                EqBand(EqFilterType.LOW_SHELF, 105f, 3.0f, 0.71f),
                EqBand(EqFilterType.PEAKING, 220f, -1.2f, 1.2f),
                EqBand(EqFilterType.PEAKING, 2_800f, 1.5f, 1.4f),
                EqBand(EqFilterType.PEAKING, 6_500f, -1.8f, 2.2f),
                EqBand(EqFilterType.HIGH_SHELF, 10_000f, -0.8f, 0.71f),
            ),
        )
        HeadphoneEqPreset.CUSTOM_AUTOEQ -> {
            val file = customPath?.let(::File)?.takeIf { it.isFile && it.length() in 1L..262_144L }
            if (file != null) runCatching { resolveCustom(file) }.getOrDefault(HeadphoneEqProfile())
            else HeadphoneEqProfile()
        }
    }

    fun resolveWithTone(
        preset: HeadphoneEqPreset,
        customPath: String?,
        bassBoostDb: Float,
        trebleBoostDb: Float,
    ): HeadphoneEqProfile {
        val base = resolve(preset, customPath)
        val safeBass = if (bassBoostDb.isFinite()) bassBoostDb.coerceIn(-6f, 9f) else 0f
        val safeTreble = if (trebleBoostDb.isFinite()) trebleBoostDb.coerceIn(-6f, 6f) else 0f
        if (kotlin.math.abs(safeBass) < 0.05f && kotlin.math.abs(safeTreble) < 0.05f) {
            return base
        }
        val extra = mutableListOf<EqBand>()
        if (kotlin.math.abs(safeBass) >= 0.05f) {
            extra += EqBand(EqFilterType.LOW_SHELF, 95f, safeBass, 0.707f)
        }
        if (kotlin.math.abs(safeTreble) >= 0.05f) {
            extra += EqBand(EqFilterType.HIGH_SHELF, 6_500f, safeTreble, 0.707f)
        }
        val maxPositiveBoost = maxOf(0f, safeBass, safeTreble)
        val headroomTrim = maxPositiveBoost * 0.45f
        return HeadphoneEqProfile(
            preampDb = (base.preampDb - headroomTrim).coerceIn(-18f, 12f),
            bands = base.bands + extra,
        )
    }
}
