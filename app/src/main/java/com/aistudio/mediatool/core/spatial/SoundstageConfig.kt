package com.aistudio.mediatool.core.spatial

import android.content.Context
import java.io.File
import java.util.zip.GZIPInputStream
import kotlin.math.pow

enum class SoundstageMode(val label: String) {
    FULL_MIX("Toàn bản nhạc (3D tự do)"),
    BRIR_ROOM("Phòng thu thật (BRIR)"),
    MULTI_LAYER("Đa lớp"),
    MULTI_SPEAKER("Phòng nhiều loa (tối đa 6 loa)"),
    ENVIRONMENT_3D("Môi trường 3D (Steam Audio)"),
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

enum class SoundstageMotionMode(val label: String) {
    STATIC("Cố định"),
    ORBIT_360("Quay 360° (8D)"),
    SWAY_FRONT("Lắc sân khấu trước"),
    HEAD_TRACKING("Xoay theo điện thoại"),
    ;

    companion object {
        fun fromName(value: String?): SoundstageMotionMode =
            entries.firstOrNull { it.name == value } ?: STATIC
    }
}

enum class SpatialAuxEffect(val label: String) {
    OFF("Tắt"),
    ECHO_3D("Echo 3D"),
    CHORUS("Chorus dày tiếng"),
    ;

    companion object {
        fun fromName(value: String?): SpatialAuxEffect =
            entries.firstOrNull { it.name == value } ?: OFF
    }
}

enum class SoundstageExportFormat(
    val label: String,
    val ext: String?,
    val ffmpegArgs: String?,
) {
    DEFAULT("Theo cài đặt chung", null, null),
    WAV("WAV không nén 24-bit", "wav", "-c:a pcm_s24le"),
    MP3_320("MP3 320 kbps", "mp3", "-c:a libmp3lame -b:a 320k"),
    FLAC("FLAC lossless 24-bit", "flac", "-c:a flac -sample_fmt s32 -bits_per_raw_sample 24"),
    WAV_FLOAT32("WAV float32", "wav", "-c:a pcm_f32le"),
    WAV16("WAV 16-bit", "wav", "-c:a pcm_s16le"),
    FLAC16("FLAC lossless 16-bit", "flac", "-c:a flac -sample_fmt s16"),
    ;

    companion object {
        fun fromName(value: String?): SoundstageExportFormat =
            entries.firstOrNull { it.name == value } ?: DEFAULT
    }
}

enum class SoundstageQuickPreset(val label: String) {
    CUSTOM("Tùy chỉnh"),
    STUDIO_NEAR("Phòng thu gần"),
    VOCAL_FOCUS("Vocal nổi bật"),
    LIVE_STAGE("Sân khấu Live"),
    ORBIT_8D("8D Quay vòng"),
    CONCERT_HALL("Rạp hòa nhạc"),
    SLOWED_REVERB("Slowed + Reverb"),
    NIGHTCORE("Nightcore"),
    ;

    fun applyTo(base: SoundstageConfig): SoundstageConfig = when (this) {
        CUSTOM -> base
        STUDIO_NEAR -> base.copy(
            playbackSpeed = 1.0f,
            pitchSemitones = 0.0f,
            bassBoostDb = 0.0f,
            trebleBoostDb = 0.0f,
            enabled = true,
            widthPercent = 100f,
            elevationDeg = 0f,
            azimuthDeg = 0f,
            distanceM = 1.4f,
            roomPreset = AcousticRoomPreset.STUDIO,
            roomWet = 0.20f,
            reverbDecayScale = 0.85f,
            reverbBrightness = 1.0f,
            externalization = 0.65f,
            sourceRadiusM = 0.35f,
            motionMode = SoundstageMotionMode.STATIC,
            auxEffect = SpatialAuxEffect.OFF,
            layerPoses = mapOf(
                SoundstageLayer.VOCALS to LayerSpatialPose(widthPercent = 40f, elevationDeg = 4f, distanceM = 1.25f, reverbSend = 0.45f),
                SoundstageLayer.DRUMS to LayerSpatialPose(widthPercent = 90f, elevationDeg = -4f, distanceM = 1.85f, reverbSend = 0.75f),
                SoundstageLayer.BASS to LayerSpatialPose(widthPercent = 45f, elevationDeg = -8f, distanceM = 1.6f, reverbSend = 0.20f),
                SoundstageLayer.OTHER to LayerSpatialPose(widthPercent = 115f, elevationDeg = 4f, distanceM = 1.75f, reverbSend = 0.90f),
                SoundstageLayer.MUSIC to LayerSpatialPose(widthPercent = 110f, elevationDeg = 0f, distanceM = 1.75f, reverbSend = 0.80f),
            ),
        )
        VOCAL_FOCUS -> base.copy(
            playbackSpeed = 1.0f,
            pitchSemitones = 0.0f,
            bassBoostDb = 0.0f,
            trebleBoostDb = 0.0f,
            enabled = true,
            widthPercent = 110f,
            elevationDeg = 4f,
            azimuthDeg = 0f,
            distanceM = 1.2f,
            roomPreset = AcousticRoomPreset.STUDIO,
            roomWet = 0.22f,
            reverbDecayScale = 0.95f,
            reverbBrightness = 1.05f,
            externalization = 0.60f,
            sourceRadiusM = 0.30f,
            motionMode = SoundstageMotionMode.STATIC,
            auxEffect = SpatialAuxEffect.OFF,
            layerPoses = mapOf(
                SoundstageLayer.VOCALS to LayerSpatialPose(widthPercent = 30f, elevationDeg = 6f, distanceM = 1.05f, gainDb = 1.5f, reverbSend = 0.30f),
                SoundstageLayer.DRUMS to LayerSpatialPose(widthPercent = 100f, elevationDeg = -6f, distanceM = 2.2f, gainDb = -0.5f, reverbSend = 0.90f),
                SoundstageLayer.BASS to LayerSpatialPose(widthPercent = 50f, elevationDeg = -10f, distanceM = 1.9f, reverbSend = 0.20f),
                SoundstageLayer.OTHER to LayerSpatialPose(widthPercent = 135f, elevationDeg = 8f, distanceM = 2.3f, gainDb = -1.0f, reverbSend = 1.0f),
                SoundstageLayer.MUSIC to LayerSpatialPose(widthPercent = 130f, elevationDeg = 2f, distanceM = 2.2f, gainDb = -1.0f, reverbSend = 0.95f),
            ),
        )
        LIVE_STAGE -> base.copy(
            playbackSpeed = 1.0f,
            pitchSemitones = 0.0f,
            bassBoostDb = 0.0f,
            trebleBoostDb = 0.0f,
            enabled = true,
            widthPercent = 120f,
            elevationDeg = 6f,
            azimuthDeg = 0f,
            distanceM = 1.9f,
            roomPreset = AcousticRoomPreset.CLUB_STAGE,
            roomWet = 0.34f,
            reverbDecayScale = 1.15f,
            reverbBrightness = 1.05f,
            externalization = 0.78f,
            sourceRadiusM = 0.55f,
            motionMode = SoundstageMotionMode.STATIC,
            auxEffect = SpatialAuxEffect.CHORUS,
            auxEffectMix = 0.16f,
            layerPoses = mapOf(
                SoundstageLayer.VOCALS to LayerSpatialPose(widthPercent = 45f, elevationDeg = 6f, distanceM = 1.45f, reverbSend = 0.60f),
                SoundstageLayer.DRUMS to LayerSpatialPose(widthPercent = 105f, elevationDeg = -4f, distanceM = 2.3f, reverbSend = 0.95f),
                SoundstageLayer.BASS to LayerSpatialPose(widthPercent = 55f, elevationDeg = -8f, distanceM = 2.0f, reverbSend = 0.30f),
                SoundstageLayer.OTHER to LayerSpatialPose(widthPercent = 135f, elevationDeg = 8f, distanceM = 2.1f, reverbSend = 1.0f),
                SoundstageLayer.MUSIC to LayerSpatialPose(widthPercent = 130f, elevationDeg = 4f, distanceM = 2.1f, reverbSend = 0.95f),
            ),
        )
        ORBIT_8D -> base.copy(
            playbackSpeed = 1.0f,
            pitchSemitones = 0.0f,
            bassBoostDb = 0.0f,
            trebleBoostDb = 0.0f,
            enabled = true,
            widthPercent = 105f,
            elevationDeg = 4f,
            azimuthDeg = 0f,
            distanceM = 1.6f,
            roomPreset = AcousticRoomPreset.CONCERT_HALL,
            roomWet = 0.30f,
            reverbDecayScale = 1.0f,
            reverbBrightness = 1.0f,
            externalization = 0.75f,
            sourceRadiusM = 0.40f,
            motionMode = SoundstageMotionMode.ORBIT_360,
            motionSpeedHz = 0.08f,
            auxEffect = SpatialAuxEffect.OFF,
        )
        CONCERT_HALL -> base.copy(
            playbackSpeed = 1.0f,
            pitchSemitones = 0.0f,
            bassBoostDb = 0.0f,
            trebleBoostDb = 0.0f,
            enabled = true,
            widthPercent = 130f,
            elevationDeg = 10f,
            azimuthDeg = 0f,
            distanceM = 2.4f,
            roomPreset = AcousticRoomPreset.CONCERT_HALL,
            roomWet = 0.42f,
            reverbDecayScale = 1.30f,
            reverbBrightness = 0.92f,
            externalization = 0.85f,
            sourceRadiusM = 0.70f,
            motionMode = SoundstageMotionMode.STATIC,
            auxEffect = SpatialAuxEffect.OFF,
            layerPoses = mapOf(
                SoundstageLayer.VOCALS to LayerSpatialPose(widthPercent = 50f, elevationDeg = 8f, distanceM = 1.8f, reverbSend = 0.65f),
                SoundstageLayer.DRUMS to LayerSpatialPose(widthPercent = 110f, elevationDeg = -2f, distanceM = 2.8f, reverbSend = 1.0f),
                SoundstageLayer.BASS to LayerSpatialPose(widthPercent = 60f, elevationDeg = -6f, distanceM = 2.4f, reverbSend = 0.35f),
                SoundstageLayer.OTHER to LayerSpatialPose(widthPercent = 140f, elevationDeg = 12f, distanceM = 2.6f, reverbSend = 1.0f),
                SoundstageLayer.MUSIC to LayerSpatialPose(widthPercent = 135f, elevationDeg = 8f, distanceM = 2.5f, reverbSend = 1.0f),
            ),
        )
        SLOWED_REVERB -> base.copy(
            enabled = true,
            playbackSpeed = 0.85f,
            pitchSemitones = -2.0f,
            bassBoostDb = 2.5f,
            trebleBoostDb = -1.5f,
            widthPercent = 120f,
            elevationDeg = 6f,
            azimuthDeg = 0f,
            distanceM = 2.0f,
            roomPreset = AcousticRoomPreset.CONCERT_HALL,
            roomWet = 0.44f,
            reverbDecayScale = 1.35f,
            reverbBrightness = 0.78f,
            externalization = 0.80f,
            sourceRadiusM = 0.55f,
            motionMode = SoundstageMotionMode.STATIC,
            auxEffect = SpatialAuxEffect.OFF,
        )
        NIGHTCORE -> base.copy(
            enabled = true,
            playbackSpeed = 1.22f,
            pitchSemitones = 3.0f,
            bassBoostDb = 1.5f,
            trebleBoostDb = 2.0f,
            widthPercent = 110f,
            elevationDeg = 2f,
            azimuthDeg = 0f,
            distanceM = 1.35f,
            roomPreset = AcousticRoomPreset.STUDIO,
            roomWet = 0.18f,
            reverbDecayScale = 0.85f,
            reverbBrightness = 1.15f,
            externalization = 0.60f,
            sourceRadiusM = 0.35f,
            motionMode = SoundstageMotionMode.STATIC,
            auxEffect = SpatialAuxEffect.OFF,
        )
    }.normalized()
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
    AULA_CAROLINA_CATHEDRAL("air_aula_carolina_cathedral.wav", "Thánh đường lớn Aula Carolina (570 m²)"),
    WDR_BROADCAST_HALL("ash_wdr_broadcast_hall.wav", "Hội trường phát thanh WDR 7.1 (17×11 m)"),
    ILMENAU_TV_HALL("ash_ilmenau_tv_hall.wav", "Trường quay lớn TV Ilmenau 7.1 (19,5×11,5 m)"),
    AUDITORIUM_BERLIN("ash_auditorium_berlin.wav", "Khán phòng Auditorium Berlin 7.1 (10×9 m)"),
    SURREY_SEMINAR_HALL("ash_surrey_seminar_hall.wav", "Hội trường lớn Surrey (8×9 m)"),
    AACHEN_STAIRWAY_HALL("air_aachen_stairway_hall.wav", "Sảnh vòm cầu thang Aachen"),
    AACHEN_LECTURE_HALL("air_aachen_lecture_hall.wav", "Giảng đường lớn Aachen"),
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
    val loop: Boolean = false,
) {
    fun normalized(): LayerSpatialPose {
        fun finite(v: Float, fallback: Float): Float = if (v.isFinite()) v else fallback
        return copy(
            widthPercent = finite(widthPercent, 100f).coerceIn(0f, 150f),
            elevationDeg = finite(elevationDeg, 0f).coerceIn(-60f, 90f),
            azimuthDeg = finite(azimuthDeg, 0f).coerceIn(-180f, 180f),
            distanceM = finite(distanceM, 1.5f).coerceIn(0.8f, 5.0f),
            gainDb = finite(gainDb, 0f).coerceIn(-12f, 6f),
            reverbSend = finite(reverbSend, 1.0f).coerceIn(0f, 1f),
        )
    }
}

enum class SpeakerPositionPreset(
    val label: String,
    val azimuthDeg: Float,
    val elevationDeg: Float,
    val distanceM: Float,
    val widthPercent: Float,
) {
    FRONT("Trước mặt (0°)", 0f, 0f, 1.4f, 70f),
    LEFT("Bên trái (-85°)", -85f, 0f, 1.5f, 50f),
    RIGHT("Bên phải (+85°)", 85f, 0f, 1.5f, 50f),
    OVERHEAD("Trên đầu (+80°)", 0f, 80f, 1.5f, 65f),
    REAR("Sau lưng (180°)", 180f, 0f, 1.7f, 65f),
    FRONT_HIGH("Trước cao (+35°)", 0f, 35f, 1.6f, 80f),
    ;

    fun toPose(base: LayerSpatialPose = LayerSpatialPose()): LayerSpatialPose = base.copy(
        azimuthDeg = azimuthDeg,
        elevationDeg = elevationDeg,
        distanceM = distanceM,
        widthPercent = widthPercent,
    ).normalized()

    companion object {
        fun defaultForIndex(index: Int): SpeakerPositionPreset =
            entries[index.coerceAtLeast(0) % entries.size]
    }
}

data class SoundstageSpeakerSlot(
    val id: String,
    val displayName: String,
    val sourceUriText: String,
    val positionPreset: SpeakerPositionPreset,
    val pose: LayerSpatialPose,
)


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
    // Source compatibility only: no JNI OpenAL renderer uses this old field.
    @Deprecated("Legacy unused field. Steam Audio HOA is controlled by EnvironmentQualityTier.")
    val hoaOrder: HoaOrder = HoaOrder.ORDER_2,
    val customSofaPath: String? = null,
    val brirPreset: BundledBrirPreset = BundledBrirPreset.NONE,
    val customBrirPath: String? = null,
    val selectedBrirRoomId: String? = null,
    val selectedEnvironmentPresetId: String? = null,
    val brirSurroundUpmix: Boolean = true,
    val brirWet: Float = 1.0f,
    // Null preserves the legacy shared preference for older saved settings.
    val brirPreserveBass: Boolean? = null,
    // The discrete surround bed defaults to full-band HRTF, independently of stereo.
    val surroundPreserveBass: Boolean = false,
    val preferredStemModelId: String? = null,
    val exportFormat: SoundstageExportFormat = SoundstageExportFormat.DEFAULT,
    val autoPlayOnSelect: Boolean = false,
    val headphoneEqPreset: HeadphoneEqPreset = HeadphoneEqPreset.OFF,
    val customEqPath: String? = null,
    val sourceRadiusM: Float = 0.35f,
    val reverbDecayScale: Float = 1.0f,
    val reverbBrightness: Float = 1.0f,
    val motionMode: SoundstageMotionMode = SoundstageMotionMode.STATIC,
    val motionSpeedHz: Float = 0.08f,
    val externalization: Float = 0.50f,
    val auxEffect: SpatialAuxEffect = SpatialAuxEffect.OFF,
    val auxEffectMix: Float = 0.25f,
    val playbackSpeed: Float = 1.0f,
    val pitchSemitones: Float = 0.0f,
    val bassBoostDb: Float = 0.0f,
    val trebleBoostDb: Float = 0.0f,
    val layerPoses: Map<SoundstageLayer, LayerSpatialPose> = emptyMap(),
) {
    fun normalized(): SoundstageConfig {
        fun finite(v: Float, fallback: Float): Float = if (v.isFinite()) v else fallback
        return copy(
            widthPercent = finite(widthPercent, 100f).coerceIn(0f, 150f),
            elevationDeg = finite(elevationDeg, 0f).coerceIn(-60f, 90f),
            azimuthDeg = finite(azimuthDeg, 0f).coerceIn(-180f, 180f),
            distanceM = finite(distanceM, 1.5f).coerceIn(0.8f, 5.0f),
            roomWet = finite(roomWet, 0.25f).coerceIn(0f, 1f),
            // Old HOA selections never affected DSP. Canonicalize so they cannot
            // trigger spurious updates or masquerade as an active quality setting.
            hoaOrder = HoaOrder.ORDER_2,
            brirWet = finite(brirWet, 1.0f).coerceIn(0f, 1f),
            sourceRadiusM = finite(sourceRadiusM, 0.35f).coerceIn(0f, 1.5f),
            reverbDecayScale = finite(reverbDecayScale, 1.0f).coerceIn(0.4f, 2.0f),
            reverbBrightness = finite(reverbBrightness, 1.0f).coerceIn(0.2f, 1.5f),
            motionSpeedHz = finite(motionSpeedHz, 0.08f).coerceIn(0.02f, 0.35f),
            externalization = finite(externalization, 0.50f).coerceIn(0f, 1f),
            auxEffectMix = finite(auxEffectMix, 0.25f).coerceIn(0f, 0.8f),
            playbackSpeed = finite(playbackSpeed, 1.0f).coerceIn(0.5f, 2.0f),
            pitchSemitones = finite(pitchSemitones, 0.0f).coerceIn(-12f, 12f),
            bassBoostDb = finite(bassBoostDb, 0.0f).coerceIn(-6f, 9f),
            trebleBoostDb = finite(trebleBoostDb, 0.0f).coerceIn(-6f, 6f),
            customSofaPath = customSofaPath?.trim()?.takeIf(String::isNotEmpty),
            customBrirPath = customBrirPath?.trim()?.takeIf(String::isNotEmpty),
            selectedBrirRoomId = selectedBrirRoomId?.trim()?.takeIf(String::isNotEmpty),
            preferredStemModelId = preferredStemModelId?.trim()?.takeIf(String::isNotEmpty),
            customEqPath = customEqPath?.trim()?.takeIf(String::isNotEmpty),
            layerPoses = layerPoses.mapValues { (_, pose) -> pose.normalized() },
        )
    }

    fun poseFor(layer: SoundstageLayer): LayerSpatialPose =
        (layerPoses[layer] ?: defaultLayerPose(layer)).normalized()

    fun withLayerPose(layer: SoundstageLayer, pose: LayerSpatialPose): SoundstageConfig =
        copy(layerPoses = layerPoses + (layer to pose.normalized())).normalized()

    fun effectivePreserveBass(discreteSurround: Boolean = false): Boolean = when {
        mode == SoundstageMode.BRIR_ROOM -> brirPreserveBass ?: preserveBass
        mode == SoundstageMode.FULL_MIX && discreteSurround -> surroundPreserveBass
        else -> preserveBass
    }

    fun virtualSpeakerHalfAngleDeg(): Float = (48f * (normalized().widthPercent / 100f)).coerceAtMost(85f)

    fun pitchFactor(): Float = 2.0.pow(normalized().pitchSemitones.toDouble() / 12.0).toFloat()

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
            "preserve_bass" to v.effectivePreserveBass(),
            "brir_preserve_bass" to v.brirPreserveBass,
            "surround_preserve_bass" to v.surroundPreserveBass,
            "hrtf_type" to when (v.customSofaPath) {
                null -> "engine_default"
                HrtfSelection.STEAM_DEFAULT -> "steam_default"
                else -> "custom_sofa"
            },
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
        if (v.mode != SoundstageMode.BRIR_ROOM) return null
        // An explicit room is authoritative. A missing asset must not change the
        // measured room/HRTF, including when opening an old preset.
        v.selectedBrirRoomId?.takeIf { it.isNotBlank() }?.let { roomId ->
            return BrirRoomStore.resolveFilePath(context, roomId)
        }
        return when (v.brirPreset) {
            BundledBrirPreset.NONE -> BrirRoomStore.loadAll(context).firstOrNull()
                ?.let { BrirRoomStore.resolveFile(context, it)?.absolutePath }
            BundledBrirPreset.CUSTOM -> v.customBrirPath?.takeIf { File(it).isFile }
            else -> v.brirPreset.assetFileName?.let { materializeBundledBrir(context.applicationContext, it)?.absolutePath }
        }
    }

    // Bump when bundled BRIR assets change so upgraded apps refresh materialized WAVs.
    private const val BUNDLED_BRIR_REVISION = 2

    @Synchronized
    internal fun materializeBundledBrir(context: Context, assetFileName: String): File? = runCatching {
        val dir = File(context.filesDir, "brir_bundled_v$BUNDLED_BRIR_REVISION").apply { mkdirs() }
        val target = File(dir, assetFileName)
        if (!target.isFile || target.length() == 0L) {
            val tmp = File(dir, "$assetFileName.tmp")
            val extracted = runCatching {
                GZIPInputStream(context.assets.open("brir/$assetFileName.brirgz")).use { input ->
                    tmp.outputStream().use(input::copyTo)
                }
                true
            }.getOrElse {
                context.assets.open("brir/$assetFileName").use { input ->
                    tmp.outputStream().use(input::copyTo)
                }
                true
            }
            if (extracted && tmp.isFile && tmp.length() > 0L) {
                if (!tmp.renameTo(target)) {
                    tmp.copyTo(target, overwrite = true)
                    tmp.delete()
                }
            } else {
                tmp.delete()
            }
        }
        target.takeIf { it.isFile && it.length() > 0L }
    }.getOrNull()

    fun cleanOrphanedSpatialCaches(context: Context, maxAgeMs: Long = 2L * 60L * 60L * 1000L) {
        runCatching {
            val app = context.applicationContext
            val cutoff = System.currentTimeMillis() - maxAgeMs
            val prefixes = listOf(
                "soundstage_export_",
                "soundstage_multi_export_",
                "soundstage_speakers_export_",
                "soundstage_multilayer_",
                "soundstage_speakers_",
                "spatial_",
                "env_audio_",
                "env_export_",
            )
            app.cacheDir.listFiles()?.forEach { entry ->
                if (entry.isDirectory &&
                    prefixes.any { entry.name.startsWith(it) } &&
                    entry.lastModified() < cutoff
                ) {
                    com.aistudio.mediatool.core.MediaCachePins.deleteIfUnpinned(entry, recursively = true)
                }
            }
            // Remove legacy v1 unpacked BRIR directory after upgrading to v2 (4-ch Lecture Hall)
            val legacyDir = File(app.filesDir, "brir_bundled")
            if (legacyDir.isDirectory) {
                legacyDir.deleteRecursively()
            }
        }
    }
}

object SoundstagePreferences {
    private const val PREFS_NAME = "soundstage_3d_prefs"

    fun load(context: Context): SoundstageConfig {
        val prefs = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val rawMode = SoundstageMode.fromName(prefs.getString("mode", null))
        val rawBrirPreset = BundledBrirPreset.fromName(prefs.getString("brir_preset", null))
        val migratedMode = if (rawMode == SoundstageMode.FULL_MIX && rawBrirPreset != BundledBrirPreset.NONE) {
            SoundstageMode.BRIR_ROOM
        } else {
            rawMode
        }
        val savedRoomId = prefs.getString("selected_brir_room_id", null)
            ?: rawBrirPreset.takeIf { it.assetFileName != null }?.let { "builtin_${it.name.lowercase()}" }
        return SoundstageConfig(
            mode = migratedMode,
            enabled = prefs.getBoolean("enabled", true),
            widthPercent = prefs.getFloat("width_percent", 100f),
            elevationDeg = prefs.getFloat("elevation_deg", 0f),
            azimuthDeg = prefs.getFloat("azimuth_deg", 0f),
            distanceM = prefs.getFloat("distance_m", 1.5f),
            roomPreset = AcousticRoomPreset.fromName(prefs.getString("room_preset", null)),
            roomWet = prefs.getFloat("room_wet", 0.25f),
            preserveBass = prefs.getBoolean("preserve_bass", true),
            customSofaPath = prefs.getString("custom_sofa_path", null),
            brirPreset = rawBrirPreset,
            customBrirPath = prefs.getString("custom_brir_path", null),
            selectedBrirRoomId = savedRoomId,
            selectedEnvironmentPresetId = prefs.getString("selected_environment_preset_id", null),
            brirSurroundUpmix = prefs.getBoolean("brir_surround_upmix", true),
            brirWet = prefs.getFloat("brir_wet", 1.0f),
            brirPreserveBass = prefs.getBoolean("brir_preserve_bass", prefs.getBoolean("preserve_bass", true)),
            surroundPreserveBass = prefs.getBoolean("surround_preserve_bass", false),
            preferredStemModelId = prefs.getString("preferred_stem_model_id", null),
            exportFormat = SoundstageExportFormat.fromName(prefs.getString("export_format", null)),
            autoPlayOnSelect = prefs.getBoolean("auto_play_on_select", false),
            headphoneEqPreset = HeadphoneEqPreset.fromName(prefs.getString("headphone_eq_preset", null)),
            customEqPath = prefs.getString("custom_eq_path", null),
            sourceRadiusM = prefs.getFloat("source_radius_m", 0.35f),
            reverbDecayScale = prefs.getFloat("reverb_decay_scale", 1.0f),
            reverbBrightness = prefs.getFloat("reverb_brightness", 1.0f),
            motionMode = SoundstageMotionMode.fromName(prefs.getString("motion_mode", null)),
            motionSpeedHz = prefs.getFloat("motion_speed_hz", 0.08f),
            externalization = prefs.getFloat("externalization", 0.50f),
            auxEffect = SpatialAuxEffect.fromName(prefs.getString("aux_effect", null)),
            auxEffectMix = prefs.getFloat("aux_effect_mix", 0.25f),
            playbackSpeed = prefs.getFloat("playback_speed", 1.0f),
            pitchSemitones = prefs.getFloat("pitch_semitones", 0.0f),
            bassBoostDb = prefs.getFloat("bass_boost_db", 0.0f),
            trebleBoostDb = prefs.getFloat("treble_boost_db", 0.0f),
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
                                loop = prefs.getBoolean("${keyPrefix}loop", def.loop),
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
                editor.putBoolean("${keyPrefix}loop", pose.loop)
            } else {
                editor.remove("${keyPrefix}width")
                editor.remove("${keyPrefix}el")
                editor.remove("${keyPrefix}az")
                editor.remove("${keyPrefix}dist")
                editor.remove("${keyPrefix}gain")
                editor.remove("${keyPrefix}mute")
                editor.remove("${keyPrefix}solo")
                editor.remove("${keyPrefix}reverb")
                editor.remove("${keyPrefix}loop")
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
            .remove("hoa_order")
            .putString("brir_preset", v.brirPreset.name)
            .putBoolean("brir_surround_upmix", v.brirSurroundUpmix)
            .putFloat("brir_wet", v.brirWet)
            .putBoolean("brir_preserve_bass", v.brirPreserveBass ?: v.preserveBass)
            .putBoolean("surround_preserve_bass", v.surroundPreserveBass)
            .putString("export_format", v.exportFormat.name)
            .putBoolean("auto_play_on_select", v.autoPlayOnSelect)
            .putString("headphone_eq_preset", v.headphoneEqPreset.name)
            .putFloat("source_radius_m", v.sourceRadiusM)
            .putFloat("reverb_decay_scale", v.reverbDecayScale)
            .putFloat("reverb_brightness", v.reverbBrightness)
            .putString("motion_mode", v.motionMode.name)
            .putFloat("motion_speed_hz", v.motionSpeedHz)
            .putFloat("externalization", v.externalization)
            .putString("aux_effect", v.auxEffect.name)
            .putFloat("aux_effect_mix", v.auxEffectMix)
            .putFloat("playback_speed", v.playbackSpeed)
            .putFloat("pitch_semitones", v.pitchSemitones)
            .putFloat("bass_boost_db", v.bassBoostDb)
            .putFloat("treble_boost_db", v.trebleBoostDb)
            .apply {
                if (v.customSofaPath == null) remove("custom_sofa_path")
                else putString("custom_sofa_path", v.customSofaPath)
                if (v.customBrirPath == null) remove("custom_brir_path")
                else putString("custom_brir_path", v.customBrirPath)
                if (v.selectedBrirRoomId == null) remove("selected_brir_room_id")
                else putString("selected_brir_room_id", v.selectedBrirRoomId)
                if (v.selectedEnvironmentPresetId == null) remove("selected_environment_preset_id")
                else putString("selected_environment_preset_id", v.selectedEnvironmentPresetId)
                if (v.preferredStemModelId == null) remove("preferred_stem_model_id")
                else putString("preferred_stem_model_id", v.preferredStemModelId)
                if (v.customEqPath == null) remove("custom_eq_path")
                else putString("custom_eq_path", v.customEqPath)
            }
            .apply()
    }
}
