package com.aistudio.mediatool.core.spatial

import android.content.Context
import java.io.File

enum class SoundstageMode(val label: String) {
    FULL_MIX("Toàn bản nhạc"),
    MULTI_LAYER("Đa lớp"),
    ;

    companion object {
        fun fromName(value: String?): SoundstageMode =
            entries.firstOrNull { it.name == value } ?: FULL_MIX
    }
}

enum class AcousticRoomPreset(val label: String) {
    OFF("Tắt"),
    STUDIO("Phòng thu"),
    LIVING_ROOM("Phòng khách"),
    CONCERT_HALL("Hòa nhạc"),
    CLUB_STAGE("Sân khấu Live"),
    ARENA("Đấu trường lớn"),
    ;

    companion object {
        fun fromName(value: String?): AcousticRoomPreset =
            entries.firstOrNull { it.name == value } ?: STUDIO
    }
}

enum class SpatialMotionMode(val label: String) {
    STATIC("Cố định"),
    ORBIT_360("Quay 360° (8D)"),
    SWAY_FRONT("Lắc sân khấu trước"),
    HEAD_TRACKING("Xoay theo điện thoại"),
    ;

    companion object {
        fun fromName(value: String?): SpatialMotionMode =
            entries.firstOrNull { it.name == value } ?: STATIC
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

enum class BundledBrirPreset(val assetFileName: String?, val label: String) {
    NONE(null, "Mô phỏng 3D (OpenAL Soft)"),
    WDR_CONTROL_ROOM("wdr_control_room_ku100.wav", "Phòng thu WDR (KU100)"),
    BINAURAL_LISTENING_ROOM("binaural_listening_room.wav", "Phòng nghe Binaural"),
    KU100_STUDIO("ku100_anechoic_stereo.wav", "Loa kiểm âm KU100"),
    FABIAN_STUDIO("fabian_studio_stereo.wav", "Loa kiểm âm FABIAN"),
    CUSTOM(null, "Tệp BRIR tùy chọn"),
    ;

    companion object {
        fun fromName(value: String?): BundledBrirPreset =
            entries.firstOrNull { it.name == value } ?: NONE
    }
}

enum class SoundstageLayer(val label: String) {
    FULL_MIX("Toàn bản nhạc"),
    VOCALS("Giọng hát"),
    MUSIC("Nhạc nền"),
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
    val solo: Boolean = false,
    val reverbSend: Float = 1.0f,
) {
    fun normalized(): LayerSpatialPose {
        fun finite(v: Float, fallback: Float): Float = if (v.isFinite()) v else fallback
        return copy(
            widthPercent = finite(widthPercent, 100f).coerceIn(0f, 150f),
            elevationDeg = finite(elevationDeg, 0f).coerceIn(-45f, 45f),
            azimuthDeg = finite(azimuthDeg, 0f).coerceIn(-90f, 90f),
            distanceM = finite(distanceM, 1.5f).coerceIn(0.8f, 5.0f),
            gainDb = finite(gainDb, 0f).coerceIn(-12f, 6f),
            reverbSend = finite(reverbSend, 1.0f).coerceIn(0f, 1f),
        )
    }
}

data class SoundstageConfig(
    val mode: SoundstageMode = SoundstageMode.FULL_MIX,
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
    val brirPreset: BundledBrirPreset = BundledBrirPreset.NONE,
    val customBrirPath: String? = null,
    val headphoneEqPreset: HeadphoneEqPreset = HeadphoneEqPreset.OFF,
    val customEqPath: String? = null,
    val sourceRadiusM: Float = 0.35f,
    val reverbDecayScale: Float = 1.0f,
    val reverbBrightness: Float = 1.0f,
    val motionMode: SpatialMotionMode = SpatialMotionMode.STATIC,
    val motionSpeedHz: Float = 0.08f,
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
            sourceRadiusM = finite(sourceRadiusM, 0.35f).coerceIn(0f, 1.5f),
            reverbDecayScale = finite(reverbDecayScale, 1.0f).coerceIn(0.4f, 2.0f),
            reverbBrightness = finite(reverbBrightness, 1.0f).coerceIn(0.2f, 1.5f),
            motionSpeedHz = finite(motionSpeedHz, 0.08f).coerceIn(0.02f, 0.35f),
            customSofaPath = customSofaPath?.trim()?.takeIf(String::isNotEmpty),
            customBrirPath = customBrirPath?.trim()?.takeIf(String::isNotEmpty),
            customEqPath = customEqPath?.trim()?.takeIf(String::isNotEmpty),
            layerPoses = layerPoses.mapValues { (_, pose) -> pose.normalized() },
        )
    }

    fun poseFor(layer: SoundstageLayer): LayerSpatialPose =
        (layerPoses[layer] ?: defaultLayerPose(layer)).normalized()

    fun withLayerPose(layer: SoundstageLayer, pose: LayerSpatialPose): SoundstageConfig =
        copy(layerPoses = layerPoses + (layer to pose.normalized())).normalized()

    fun virtualSpeakerHalfAngleDeg(): Float = (48f * (normalized().widthPercent / 100f)).coerceAtMost(85f)

    fun diagnosticFields(): Map<String, Any?> = normalized().let { v ->
        mapOf(
            "mode" to v.mode.name,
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
            "brir_preset" to v.brirPreset.name,
            "headphone_eq" to v.headphoneEqPreset.name,
        )
    }

    companion object {
        fun defaultLayerPose(layer: SoundstageLayer): LayerSpatialPose = when (layer) {
            SoundstageLayer.VOCALS -> LayerSpatialPose(widthPercent = 40f, elevationDeg = 5f, azimuthDeg = 0f, distanceM = 1.3f, reverbSend = 0.55f)
            SoundstageLayer.DRUMS -> LayerSpatialPose(widthPercent = 90f, elevationDeg = -5f, azimuthDeg = 0f, distanceM = 2.0f, reverbSend = 0.85f)
            SoundstageLayer.BASS -> LayerSpatialPose(widthPercent = 50f, elevationDeg = -10f, azimuthDeg = 0f, distanceM = 1.7f, reverbSend = 0.25f)
            SoundstageLayer.OTHER -> LayerSpatialPose(widthPercent = 120f, elevationDeg = 5f, azimuthDeg = 0f, distanceM = 1.8f, reverbSend = 1.0f)
            SoundstageLayer.MUSIC -> LayerSpatialPose(widthPercent = 115f, elevationDeg = 0f, azimuthDeg = 0f, distanceM = 1.8f, reverbSend = 0.90f)
            SoundstageLayer.FULL_MIX -> LayerSpatialPose()
        }
    }
}

object BrirAssetStore {
    fun resolveBrirPath(context: Context, config: SoundstageConfig): String? {
        val v = config.normalized()
        return when (v.brirPreset) {
            BundledBrirPreset.NONE -> null
            BundledBrirPreset.CUSTOM -> v.customBrirPath?.takeIf { File(it).isFile }
            else -> {
                val assetName = v.brirPreset.assetFileName ?: return null
                materializeBundledBrir(context.applicationContext, assetName)?.absolutePath
            }
        }
    }

    private fun materializeBundledBrir(context: Context, assetFileName: String): File? = runCatching {
        val dir = File(context.filesDir, "brir_bundled").apply { mkdirs() }
        val target = File(dir, assetFileName)
        if (!target.isFile || target.length() == 0L) {
            context.assets.open("brir/$assetFileName").use { input ->
                target.outputStream().use(input::copyTo)
            }
        }
        target.takeIf { it.isFile && it.length() > 0L }
    }.getOrNull()
}

object SoundstagePreferences {
    private const val PREFS_NAME = "soundstage_3d_prefs"

    fun load(context: Context): SoundstageConfig {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return SoundstageConfig(
            mode = SoundstageMode.fromName(prefs.getString("mode", null)),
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
            brirPreset = BundledBrirPreset.fromName(prefs.getString("brir_preset", null)),
            customBrirPath = prefs.getString("custom_brir_path", null),
            headphoneEqPreset = HeadphoneEqPreset.fromName(prefs.getString("headphone_eq_preset", null)),
            customEqPath = prefs.getString("custom_eq_path", null),
            sourceRadiusM = prefs.getFloat("source_radius_m", 0.35f),
            reverbDecayScale = prefs.getFloat("reverb_decay_scale", 1.0f),
            reverbBrightness = prefs.getFloat("reverb_brightness", 1.0f),
            motionMode = SpatialMotionMode.fromName(prefs.getString("motion_mode", null)),
            motionSpeedHz = prefs.getFloat("motion_speed_hz", 0.08f),
            layerPoses = buildMap {
                for (layer in SoundstageLayer.entries) {
                    val keyPrefix = "layer_${layer.name}_"
                    if (prefs.contains("${keyPrefix}width")) {
                        val def = SoundstageConfig.defaultLayerPose(layer)
                        put(
                            layer,
                            LayerSpatialPose(
                                widthPercent = prefs.getFloat("${keyPrefix}width", def.widthPercent),
                                elevationDeg = prefs.getFloat("${keyPrefix}el", def.elevationDeg),
                                azimuthDeg = prefs.getFloat("${keyPrefix}az", def.azimuthDeg),
                                distanceM = prefs.getFloat("${keyPrefix}dist", def.distanceM),
                                gainDb = prefs.getFloat("${keyPrefix}gain", def.gainDb),
                                muted = prefs.getBoolean("${keyPrefix}mute", def.muted),
                                solo = prefs.getBoolean("${keyPrefix}solo", def.solo),
                                reverbSend = prefs.getFloat("${keyPrefix}reverb", def.reverbSend),
                            ),
                        )
                    }
                }
            },
        ).normalized()
    }

    fun save(context: Context, config: SoundstageConfig) {
        val v = config.normalized()
        val editor = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
        for (layer in SoundstageLayer.entries) {
            val keyPrefix = "layer_${layer.name}_"
            val pose = v.layerPoses[layer]
            if (pose != null) {
                editor.putFloat("${keyPrefix}width", pose.widthPercent)
                editor.putFloat("${keyPrefix}el", pose.elevationDeg)
                editor.putFloat("${keyPrefix}az", pose.azimuthDeg)
                editor.putFloat("${keyPrefix}dist", pose.distanceM)
                editor.putFloat("${keyPrefix}gain", pose.gainDb)
                editor.putBoolean("${keyPrefix}mute", pose.muted)
                editor.putBoolean("${keyPrefix}solo", pose.solo)
                editor.putFloat("${keyPrefix}reverb", pose.reverbSend)
            } else {
                editor.remove("${keyPrefix}width")
                editor.remove("${keyPrefix}el")
                editor.remove("${keyPrefix}az")
                editor.remove("${keyPrefix}dist")
                editor.remove("${keyPrefix}gain")
                editor.remove("${keyPrefix}mute")
                editor.remove("${keyPrefix}solo")
                editor.remove("${keyPrefix}reverb")
            }
        }
        editor
            .putString("mode", v.mode.name)
            .putBoolean("enabled", v.enabled)
            .putFloat("width_percent", v.widthPercent)
            .putFloat("elevation_deg", v.elevationDeg)
            .putFloat("azimuth_deg", v.azimuthDeg)
            .putFloat("distance_m", v.distanceM)
            .putString("room_preset", v.roomPreset.name)
            .putFloat("room_wet", v.roomWet)
            .putBoolean("preserve_bass", v.preserveBass)
            .putInt("hoa_order", v.hoaOrder.order)
            .putString("brir_preset", v.brirPreset.name)
            .putString("headphone_eq_preset", v.headphoneEqPreset.name)
            .putFloat("source_radius_m", v.sourceRadiusM)
            .putFloat("reverb_decay_scale", v.reverbDecayScale)
            .putFloat("reverb_brightness", v.reverbBrightness)
            .putString("motion_mode", v.motionMode.name)
            .putFloat("motion_speed_hz", v.motionSpeedHz)
            .apply {
                if (v.customSofaPath == null) remove("custom_sofa_path")
                else putString("custom_sofa_path", v.customSofaPath)
                if (v.customBrirPath == null) remove("custom_brir_path")
                else putString("custom_brir_path", v.customBrirPath)
                if (v.customEqPath == null) remove("custom_eq_path")
                else putString("custom_eq_path", v.customEqPath)
            }
            .apply()
    }
}
