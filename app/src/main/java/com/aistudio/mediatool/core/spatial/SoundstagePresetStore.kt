package com.aistudio.mediatool.core.spatial

import android.content.Context
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

data class SavedSoundstagePreset(
    val id: String,
    val name: String,
    val config: SoundstageConfig,
) {
    fun applyTo(current: SoundstageConfig): SoundstageConfig = config.copy(
        mode = current.mode,
        enabled = true,
        customSofaPath = current.customSofaPath,
        brirPreset = current.brirPreset,
        customBrirPath = current.customBrirPath,
        selectedBrirRoomId = current.selectedBrirRoomId,
        brirSurroundUpmix = current.brirSurroundUpmix,
        preferredStemModelId = current.preferredStemModelId,
        exportFormat = current.exportFormat,
        autoPlayOnSelect = current.autoPlayOnSelect,
        headphoneEqPreset = current.headphoneEqPreset,
        customEqPath = current.customEqPath,
    ).normalized()
}

/**
 * Persistent store for 3D Soundstage presets (built-in defaults + user-created).
 * Built-in presets are materialized on first load so every entry supports rename, delete,
 * JSON export, and JSON import uniformly.
 */
object SoundstagePresetStore {
    private const val FILE_NAME = "soundstage_presets.json"
    private const val SCHEMA_VERSION = 1
    private val lock = Any()

    fun defaultPresets(): List<SavedSoundstagePreset> =
        SoundstageQuickPreset.entries
            .filter { it != SoundstageQuickPreset.CUSTOM }
            .map { builtIn ->
                SavedSoundstagePreset(
                    id = "builtin_${builtIn.name.lowercase()}",
                    name = builtIn.label,
                    config = builtIn.applyTo(SoundstageConfig()),
                )
            }

    fun loadAll(context: Context): List<SavedSoundstagePreset> = synchronized(lock) {
        val file = storeFile(context)
        if (!file.isFile) {
            val defaults = defaultPresets()
            saveLocked(file, defaults)
            return@synchronized defaults
        }
        runCatching {
            val root = JSONObject(file.readText())
            val arr = root.optJSONArray("presets") ?: JSONArray()
            buildList {
                for (i in 0 until arr.length()) {
                    val item = arr.optJSONObject(i) ?: continue
                    runCatching { fromJsonObject(item) }.getOrNull()?.let(::add)
                }
            }
        }.getOrElse {
            val defaults = defaultPresets()
            saveLocked(file, defaults)
            defaults
        }
    }

    fun addPreset(context: Context, name: String, config: SoundstageConfig): Pair<SavedSoundstagePreset, List<SavedSoundstagePreset>> =
        synchronized(lock) {
            val cleanName = name.trim().take(60)
            require(cleanName.isNotEmpty()) { "Vui lòng nhập tên cấu hình" }
            val current = loadAll(context).toMutableList()
            val created = SavedSoundstagePreset(
                id = "user_${UUID.randomUUID().toString().take(8)}",
                name = cleanName,
                config = config.normalized(),
            )
            current += created
            saveLocked(storeFile(context), current)
            created to current
        }

    fun renamePreset(context: Context, id: String, newName: String): List<SavedSoundstagePreset> =
        synchronized(lock) {
            val cleanName = newName.trim().take(60)
            require(cleanName.isNotEmpty()) { "Tên cấu hình không được để trống" }
            val updated = loadAll(context).map { preset ->
                if (preset.id == id) preset.copy(name = cleanName) else preset
            }
            saveLocked(storeFile(context), updated)
            updated
        }

    fun deletePreset(context: Context, id: String): List<SavedSoundstagePreset> =
        synchronized(lock) {
            val updated = loadAll(context).filterNot { it.id == id }
            saveLocked(storeFile(context), updated)
            updated
        }

    fun restoreDefaults(context: Context): List<SavedSoundstagePreset> =
        synchronized(lock) {
            val defaults = defaultPresets()
            saveLocked(storeFile(context), defaults)
            defaults
        }

    fun importPreset(context: Context, jsonText: String): Pair<SavedSoundstagePreset, List<SavedSoundstagePreset>> =
        synchronized(lock) {
            val imported = importFromJson(jsonText)
            val current = loadAll(context).toMutableList()
            current += imported
            saveLocked(storeFile(context), current)
            imported to current
        }

    fun exportToJson(preset: SavedSoundstagePreset): String =
        JSONObject().apply {
            put("schema", SCHEMA_VERSION)
            put("preset", toJsonObject(preset))
        }.toString(2)

    fun importFromJson(jsonText: String): SavedSoundstagePreset {
        val root = JSONObject(jsonText.trim())
        val obj = root.optJSONObject("preset") ?: root
        val parsed = fromJsonObject(obj)
        return parsed.copy(id = "import_${UUID.randomUUID().toString().take(8)}")
    }

    private fun storeFile(context: Context): File =
        File(context.applicationContext.filesDir, FILE_NAME)

    private fun saveLocked(file: File, presets: List<SavedSoundstagePreset>) {
        val root = JSONObject().apply {
            put("schema", SCHEMA_VERSION)
            put("presets", JSONArray().apply {
                presets.forEach { put(toJsonObject(it)) }
            })
        }
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(root.toString(2))
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }

    private fun toJsonObject(preset: SavedSoundstagePreset): JSONObject {
        val c = preset.config.normalized()
        return JSONObject().apply {
            put("id", preset.id)
            put("name", preset.name)
            put("config", JSONObject().apply {
                put("width_percent", c.widthPercent.toDouble())
                put("elevation_deg", c.elevationDeg.toDouble())
                put("azimuth_deg", c.azimuthDeg.toDouble())
                put("distance_m", c.distanceM.toDouble())
                put("room_preset", c.roomPreset.name)
                put("room_wet", c.roomWet.toDouble())
                put("preserve_bass", c.preserveBass)
                put("source_radius_m", c.sourceRadiusM.toDouble())
                put("reverb_decay_scale", c.reverbDecayScale.toDouble())
                put("reverb_brightness", c.reverbBrightness.toDouble())
                put("externalization", c.externalization.toDouble())
                put("motion_mode", c.motionMode.name)
                put("motion_speed_hz", c.motionSpeedHz.toDouble())
                put("aux_effect", c.auxEffect.name)
                put("aux_effect_mix", c.auxEffectMix.toDouble())
                put("playback_speed", c.playbackSpeed.toDouble())
                put("pitch_semitones", c.pitchSemitones.toDouble())
                put("bass_boost_db", c.bassBoostDb.toDouble())
                put("treble_boost_db", c.trebleBoostDb.toDouble())
                put("layer_poses", JSONObject().apply {
                    c.layerPoses.forEach { (layer, pose) ->
                        val p = pose.normalized()
                        put(layer.name, JSONObject().apply {
                            put("width", p.widthPercent.toDouble())
                            put("el", p.elevationDeg.toDouble())
                            put("az", p.azimuthDeg.toDouble())
                            put("dist", p.distanceM.toDouble())
                            put("gain", p.gainDb.toDouble())
                            put("mute", p.muted)
                            put("solo", p.solo)
                            put("reverb", p.reverbSend.toDouble())
                            put("loop", p.loop)
                        })
                    }
                })
            })
        }
    }

    private fun fromJsonObject(obj: JSONObject): SavedSoundstagePreset {
        val name = obj.optString("name", "").trim().take(60)
        require(name.isNotEmpty()) { "Tệp preset không có tên hợp lệ" }
        val id = obj.optString("id", "").ifBlank { "user_${UUID.randomUUID().toString().take(8)}" }
        val cfgObj = obj.optJSONObject("config") ?: obj
        val posesObj = cfgObj.optJSONObject("layer_poses")
        val layerPoses = buildMap {
            if (posesObj != null) {
                for (layer in SoundstageLayer.entries) {
                    val pObj = posesObj.optJSONObject(layer.name) ?: continue
                    val def = SoundstageConfig.defaultLayerPose(layer)
                    put(
                        layer,
                        LayerSpatialPose(
                            widthPercent = pObj.optDouble("width", def.widthPercent.toDouble()).toFloat(),
                            elevationDeg = pObj.optDouble("el", def.elevationDeg.toDouble()).toFloat(),
                            azimuthDeg = pObj.optDouble("az", def.azimuthDeg.toDouble()).toFloat(),
                            distanceM = pObj.optDouble("dist", def.distanceM.toDouble()).toFloat(),
                            gainDb = pObj.optDouble("gain", def.gainDb.toDouble()).toFloat(),
                            muted = pObj.optBoolean("mute", def.muted),
                            solo = pObj.optBoolean("solo", def.solo),
                            reverbSend = pObj.optDouble("reverb", def.reverbSend.toDouble()).toFloat(),
                            loop = pObj.optBoolean("loop", def.loop),
                        ).normalized(),
                    )
                }
            }
        }
        val cfg = SoundstageConfig(
            widthPercent = cfgObj.optDouble("width_percent", 100.0).toFloat(),
            elevationDeg = cfgObj.optDouble("elevation_deg", 0.0).toFloat(),
            azimuthDeg = cfgObj.optDouble("azimuth_deg", 0.0).toFloat(),
            distanceM = cfgObj.optDouble("distance_m", 1.5).toFloat(),
            roomPreset = AcousticRoomPreset.fromName(cfgObj.optString("room_preset", null)),
            roomWet = cfgObj.optDouble("room_wet", 0.25).toFloat(),
            preserveBass = cfgObj.optBoolean("preserve_bass", true),
            sourceRadiusM = cfgObj.optDouble("source_radius_m", 0.35).toFloat(),
            reverbDecayScale = cfgObj.optDouble("reverb_decay_scale", 1.0).toFloat(),
            reverbBrightness = cfgObj.optDouble("reverb_brightness", 1.0).toFloat(),
            externalization = cfgObj.optDouble("externalization", 0.50).toFloat(),
            motionMode = SoundstageMotionMode.fromName(cfgObj.optString("motion_mode", null)),
            motionSpeedHz = cfgObj.optDouble("motion_speed_hz", 0.08).toFloat(),
            auxEffect = SpatialAuxEffect.fromName(cfgObj.optString("aux_effect", null)),
            auxEffectMix = cfgObj.optDouble("aux_effect_mix", 0.25).toFloat(),
            playbackSpeed = cfgObj.optDouble("playback_speed", 1.0).toFloat(),
            pitchSemitones = cfgObj.optDouble("pitch_semitones", 0.0).toFloat(),
            bassBoostDb = cfgObj.optDouble("bass_boost_db", 0.0).toFloat(),
            trebleBoostDb = cfgObj.optDouble("treble_boost_db", 0.0).toFloat(),
            layerPoses = layerPoses,
        ).normalized()
        return SavedSoundstagePreset(id = id, name = name, config = cfg)
    }
}
