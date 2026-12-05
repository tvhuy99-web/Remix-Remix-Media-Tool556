package com.aistudio.mediatool.core.spatial.environment

/**
 * Calibrated 3-band acoustic surface materials for Steam Audio (`IPLMaterial`).
 *
 * Frequency bands correspond to Steam Audio's standard bands:
 * - Low: ~400 Hz
 * - Mid: ~2.5 kHz
 * - High: ~15 kHz
 *
 * Standard architectural presets match Valve Steam Audio `phonon.h` reference values;
 * studio treatment materials (`ACOUSTIC_FOAM`, `HEAVY_CURTAIN`, `OPEN_AIR`) use standard
 * room-acoustics absorption/transmission coefficients.
 */
enum class AcousticMaterialPreset(
    val displayNameVi: String,
    val absorptionLow: Float,
    val absorptionMid: Float,
    val absorptionHigh: Float,
    val scattering: Float,
    val transmissionLow: Float,
    val transmissionMid: Float,
    val transmissionHigh: Float,
) {
    GENERIC(
        displayNameVi = "Tiêu chuẩn",
        absorptionLow = 0.10f, absorptionMid = 0.20f, absorptionHigh = 0.30f,
        scattering = 0.05f,
        transmissionLow = 0.100f, transmissionMid = 0.050f, transmissionHigh = 0.030f,
    ),
    CONCRETE(
        displayNameVi = "Bê tông",
        absorptionLow = 0.05f, absorptionMid = 0.07f, absorptionHigh = 0.08f,
        scattering = 0.05f,
        transmissionLow = 0.015f, transmissionMid = 0.002f, transmissionHigh = 0.001f,
    ),
    BRICK(
        displayNameVi = "Tường gạch",
        absorptionLow = 0.03f, absorptionMid = 0.04f, absorptionHigh = 0.07f,
        scattering = 0.05f,
        transmissionLow = 0.015f, transmissionMid = 0.015f, transmissionHigh = 0.015f,
    ),
    PLASTER(
        displayNameVi = "Thạch cao / Tường sơn",
        absorptionLow = 0.12f, absorptionMid = 0.06f, absorptionHigh = 0.04f,
        scattering = 0.05f,
        transmissionLow = 0.056f, transmissionMid = 0.056f, transmissionHigh = 0.004f,
    ),
    WOOD(
        displayNameVi = "Gỗ",
        absorptionLow = 0.11f, absorptionMid = 0.07f, absorptionHigh = 0.06f,
        scattering = 0.05f,
        transmissionLow = 0.070f, transmissionMid = 0.014f, transmissionHigh = 0.005f,
    ),
    GLASS(
        displayNameVi = "Kính",
        absorptionLow = 0.06f, absorptionMid = 0.03f, absorptionHigh = 0.02f,
        scattering = 0.05f,
        transmissionLow = 0.060f, transmissionMid = 0.044f, transmissionHigh = 0.011f,
    ),
    CERAMIC(
        displayNameVi = "Gạch men / Đá bóng",
        absorptionLow = 0.01f, absorptionMid = 0.02f, absorptionHigh = 0.02f,
        scattering = 0.05f,
        transmissionLow = 0.060f, transmissionMid = 0.044f, transmissionHigh = 0.011f,
    ),
    METAL(
        displayNameVi = "Kim loại",
        absorptionLow = 0.20f, absorptionMid = 0.07f, absorptionHigh = 0.06f,
        scattering = 0.05f,
        transmissionLow = 0.200f, transmissionMid = 0.025f, transmissionHigh = 0.010f,
    ),
    CARPET(
        displayNameVi = "Thảm dày",
        absorptionLow = 0.24f, absorptionMid = 0.69f, absorptionHigh = 0.73f,
        scattering = 0.05f,
        transmissionLow = 0.020f, transmissionMid = 0.005f, transmissionHigh = 0.003f,
    ),
    HEAVY_CURTAIN(
        displayNameVi = "Rèm nhung tiêu âm",
        absorptionLow = 0.18f, absorptionMid = 0.65f, absorptionHigh = 0.82f,
        scattering = 0.20f,
        transmissionLow = 0.350f, transmissionMid = 0.140f, transmissionHigh = 0.060f,
    ),
    ACOUSTIC_FOAM(
        displayNameVi = "Mút tiêu âm phòng thu",
        absorptionLow = 0.28f, absorptionMid = 0.85f, absorptionHigh = 0.94f,
        scattering = 0.35f,
        transmissionLow = 0.120f, transmissionMid = 0.030f, transmissionHigh = 0.010f,
    ),
    OPEN_AIR(
        displayNameVi = "Không gian mở (hấp thụ hoàn toàn)",
        absorptionLow = 0.99f, absorptionMid = 0.99f, absorptionHigh = 0.99f,
        scattering = 0.0f,
        transmissionLow = 1.0f, transmissionMid = 1.0f, transmissionHigh = 1.0f,
    );

    fun toMaterial(): AcousticMaterial = AcousticMaterial(
        absorptionLow = absorptionLow,
        absorptionMid = absorptionMid,
        absorptionHigh = absorptionHigh,
        scattering = scattering,
        transmissionLow = transmissionLow,
        transmissionMid = transmissionMid,
        transmissionHigh = transmissionHigh,
        preset = this,
    )
}

data class AcousticMaterial(
    val absorptionLow: Float,
    val absorptionMid: Float,
    val absorptionHigh: Float,
    val scattering: Float,
    val transmissionLow: Float,
    val transmissionMid: Float,
    val transmissionHigh: Float,
    val preset: AcousticMaterialPreset? = null,
) {
    fun sanitized(): AcousticMaterial = copy(
        absorptionLow = absorptionLow.coerceIn(0.005f, 0.995f),
        absorptionMid = absorptionMid.coerceIn(0.005f, 0.995f),
        absorptionHigh = absorptionHigh.coerceIn(0.005f, 0.995f),
        scattering = scattering.coerceIn(0.0f, 1.0f),
        transmissionLow = transmissionLow.coerceIn(0.0f, 1.0f),
        transmissionMid = transmissionMid.coerceIn(0.0f, 1.0f),
        transmissionHigh = transmissionHigh.coerceIn(0.0f, 1.0f),
    )

    internal fun packInto(target: FloatArray, offset: Int) {
        val s = sanitized()
        target[offset + 0] = s.absorptionLow
        target[offset + 1] = s.absorptionMid
        target[offset + 2] = s.absorptionHigh
        target[offset + 3] = s.scattering
        target[offset + 4] = s.transmissionLow
        target[offset + 5] = s.transmissionMid
        target[offset + 6] = s.transmissionHigh
    }
}
