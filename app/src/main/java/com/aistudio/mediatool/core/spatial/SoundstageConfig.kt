package com.aistudio.mediatool.core.spatial

import android.content.Context

enum class AcousticRoomPreset(val label: String) {
    OFF("Tắt"),
    STUDIO("Phòng thu"),
    LIVING_ROOM("Phòng khách"),
    CONCERT_HALL("Hòa nhạc"),
    ;

    companion object {
        fun fromName(value: String?): AcousticRoomPreset =
            entries.firstOrNull { it.name == value } ?: STUDIO
    }
}

enum class HoaOrder(val order: Int, val label: String) {
    ORDER_2(2, "Tiêu chuẩn (HOA bậc 2)"),
    ORDER_3(3, "Tối đa (HOA bậc 3)"),
    ;

    companion object {
        fun fromOrder(order: Int): HoaOrder = if (order >= 3) ORDER_3 else ORDER_2
    }
}

/**
 * Extensible layer identifiers for Phase 2 multi-stem object-based 3D mixing.
 */
enum class SoundstageLayer(val label: String) {
    FULL_MIX("Toàn bản nhạc"),
    VOCALS("Giọng hát"),
    DRUMS("Trống"),
    BASS("Bass"),
    OTHER("Phần khác"),
}

data class LayerSpatialPose(
    val widthPercent: Float = 100f,
    val elevationDeg: Float = 0f,
    val azimuthDeg: Float = 0f,
    val distanceM: Float = 1.5f,
    val gainDb: Float = 0f,
    val muted: Boolean = false,
) {
    fun normalized(): LayerSpatialPose {
        fun finite(v: Float, fallback: Float): Float = if (v.isFinite()) v else fallback
        return copy(
            widthPercent = finite(widthPercent, 100f).coerceIn(0f, 150f),
            elevationDeg = finite(elevationDeg, 0f).coerceIn(-45f, 45f),
            azimuthDeg = finite(azimuthDeg, 0f).coerceIn(-90f, 90f),
            distanceM = finite(distanceM, 1.5f).coerceIn(0.8f, 5.0f),
            gainDb = finite(gainDb, 0f).coerceIn(-24f, 12f),
        )
    }
}

data class SoundstageConfig(
    val enabled: Boolean = true,
    val widthPercent: Float = 100f,
    val elevationDeg: Float = 0f,
    val azimuthDeg: Float = 0f,
    val distanceM: Float = 1.5f,
    val roomPreset: AcousticRoomPreset = AcousticRoomPreset.STUDIO,
    val roomWet: Float = 0.25f,
    val preserveBass: Boolean = true,
    val hoaOrder: HoaOrder = HoaOrder.ORDER_2,
    val customSofaPath: String? = null,
    val layerPoses: Map<SoundstageLayer, LayerSpatialPose> = emptyMap(),
) {
    fun normalized(): SoundstageConfig {
        fun finite(v: Float, fallback: Float): Float = if (v.isFinite()) v else fallback
        return copy(
            widthPercent = finite(widthPercent, 100f).coerceIn(0f, 150f),
            elevationDeg = finite(elevationDeg, 0f).coerceIn(-45f, 45f),
            azimuthDeg = finite(azimuthDeg, 0f).coerceIn(-90f, 90f),
            distanceM = finite(distanceM, 1.5f).coerceIn(0.8f, 5.0f),
            roomWet = finite(roomWet, 0.25f).coerceIn(0f, 1f),
            customSofaPath = customSofaPath?.trim()?.takeIf(String::isNotEmpty),
            layerPoses = layerPoses.mapValues { (_, pose) -> pose.normalized() },
        )
    }

    fun virtualSpeakerHalfAngleDeg(): Float = 35f * (normalized().widthPercent / 100f)

    fun diagnosticFields(): Map<String, Any?> = normalized().let { v ->
        mapOf(
            "enabled" to v.enabled,
            "width_percent" to v.widthPercent,
            "elevation_deg" to v.elevationDeg,
            "azimuth_deg" to v.azimuthDeg,
            "distance_m" to v.distanceM,
            "room_preset" to v.roomPreset.name,
            "room_wet" to v.roomWet,
            "preserve_bass" to v.preserveBass,
            "hoa_order" to v.hoaOrder.order,
            "hrtf_type" to if (v.customSofaPath == null) "built_in" else "custom_sofa",
        )
    }
}

object SoundstagePreferences {
    private const val PREFS_NAME = "soundstage_3d_prefs"

    fun load(context: Context): SoundstageConfig {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return SoundstageConfig(
            enabled = prefs.getBoolean("enabled", true),
            widthPercent = prefs.getFloat("width_percent", 100f),
            elevationDeg = prefs.getFloat("elevation_deg", 0f),
            azimuthDeg = prefs.getFloat("azimuth_deg", 0f),
            distanceM = prefs.getFloat("distance_m", 1.5f),
            roomPreset = AcousticRoomPreset.fromName(prefs.getString("room_preset", null)),
            roomWet = prefs.getFloat("room_wet", 0.25f),
            preserveBass = prefs.getBoolean("preserve_bass", true),
            hoaOrder = HoaOrder.fromOrder(prefs.getInt("hoa_order", 2)),
            customSofaPath = prefs.getString("custom_sofa_path", null),
        ).normalized()
    }

    fun save(context: Context, config: SoundstageConfig) {
        val v = config.normalized()
        context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean("enabled", v.enabled)
            .putFloat("width_percent", v.widthPercent)
            .putFloat("elevation_deg", v.elevationDeg)
            .putFloat("azimuth_deg", v.azimuthDeg)
            .putFloat("distance_m", v.distanceM)
            .putString("room_preset", v.roomPreset.name)
            .putFloat("room_wet", v.roomWet)
            .putBoolean("preserve_bass", v.preserveBass)
            .putInt("hoa_order", v.hoaOrder.order)
            .apply {
                if (v.customSofaPath == null) remove("custom_sofa_path")
                else putString("custom_sofa_path", v.customSofaPath)
            }
            .apply()
    }
}
