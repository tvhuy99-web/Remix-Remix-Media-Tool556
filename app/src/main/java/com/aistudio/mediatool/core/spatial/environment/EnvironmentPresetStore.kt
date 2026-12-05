package com.aistudio.mediatool.core.spatial.environment

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID

/**
 * Saved user or default 3D Acoustic Environment preset for Mode #5 (`Môi trường 3D`).
 *
 * Unchecked boundaries (`hasNorthWall == false`, etc.) map directly to
 * [AcousticMaterialPreset.OPEN_AIR] (99% absorption / open sky or open side).
 */
data class SavedEnvironmentPreset(
    val id: String,
    val name: String,
    val widthX: Float = 6.0f,
    val lengthY: Float = 8.0f,
    val heightZ: Float = 3.2f,
    val hasNorthWall: Boolean = true,
    val hasSouthWall: Boolean = true,
    val hasEastWall: Boolean = true,
    val hasWestWall: Boolean = true,
    val hasCeiling: Boolean = true,
    val hasFloor: Boolean = true,
    val defaultMaterial: AcousticMaterialPreset = AcousticMaterialPreset.PLASTER,
    val northMaterial: AcousticMaterialPreset? = null,
    val southMaterial: AcousticMaterialPreset? = null,
    val eastMaterial: AcousticMaterialPreset? = null,
    val westMaterial: AcousticMaterialPreset? = null,
    val ceilingMaterial: AcousticMaterialPreset? = null,
    val floorMaterial: AcousticMaterialPreset? = null,
    val walls: List<WallObstacle> = emptyList(),
) {
    fun normalized(): SavedEnvironmentPreset {
        val dims = RoomDimensions(widthX = widthX, lengthY = lengthY, heightZ = heightZ).sanitized()
        return copy(
            name = name.trim().ifBlank { "Môi trường mới" },
            widthX = dims.widthX,
            lengthY = dims.lengthY,
            heightZ = dims.heightZ,
            walls = walls.take(32).map { it.clampedTo(dims) },
        )
    }

    val builtSurfaceCount: Int
        get() = listOf(hasNorthWall, hasSouthWall, hasEastWall, hasWestWall, hasCeiling, hasFloor).count { it }

    fun summaryText(): String {
        val n = normalized()
        val dimsText = "${formatMeters(n.widthX)} × ${formatMeters(n.lengthY)} × ${formatMeters(n.heightZ)} m"
        val openSides = buildList {
            if (!n.hasNorthWall) add("Bắc")
            if (!n.hasSouthWall) add("Nam")
            if (!n.hasEastWall) add("Đông")
            if (!n.hasWestWall) add("Tây")
            if (!n.hasCeiling) add("Trần")
            if (!n.hasFloor) add("Sàn")
        }
        val structureText = when {
            openSides.isEmpty() -> "Kín 6/6 mặt"
            openSides.size == 6 -> "Trống hoàn toàn"
            else -> "Mở: ${openSides.joinToString(", ")}"
        }
        val wallsPart = if (n.walls.isNotEmpty()) " · ${n.walls.size} vách ngăn" else ""
        return "$dimsText · $structureText · ${n.defaultMaterial.displayNameVi}$wallsPart"
    }

    fun toEnvironmentConfig(): AcousticEnvironmentConfig {
        val n = normalized()
        val dims = RoomDimensions(widthX = n.widthX, lengthY = n.lengthY, heightZ = n.heightZ)
        fun resolve(enabled: Boolean, overrideMat: AcousticMaterialPreset?): AcousticMaterial =
            if (!enabled) {
                AcousticMaterialPreset.OPEN_AIR.toMaterial()
            } else {
                (overrideMat ?: n.defaultMaterial).toMaterial()
            }

        val surfaces = RoomSurfaceMaterials(
            floor = resolve(n.hasFloor, n.floorMaterial),
            ceiling = resolve(n.hasCeiling, n.ceilingMaterial),
            frontWall = resolve(n.hasNorthWall, n.northMaterial),
            backWall = resolve(n.hasSouthWall, n.southMaterial),
            leftWall = resolve(n.hasWestWall, n.westMaterial),
            rightWall = resolve(n.hasEastWall, n.eastMaterial),
        )
        return AcousticEnvironmentConfig(
            room = dims,
            surfaces = surfaces,
            walls = n.walls,
            listener = ListenerPose(x = 0.0f, y = 0.0f, z = 1.65f.coerceAtMost(dims.heightZ - 0.2f)).clampedTo(dims),
            sources = AcousticEnvironmentConfig.defaultStereoSources(dims),
        )
    }

    fun toJsonObject(): JSONObject = JSONObject().apply {
        val n = normalized()
        put("id", n.id)
        put("name", n.name)
        put("width_x", n.widthX.toDouble())
        put("length_y", n.lengthY.toDouble())
        put("height_z", n.heightZ.toDouble())
        put("has_north_wall", n.hasNorthWall)
        put("has_south_wall", n.hasSouthWall)
        put("has_east_wall", n.hasEastWall)
        put("has_west_wall", n.hasWestWall)
        put("has_ceiling", n.hasCeiling)
        put("has_floor", n.hasFloor)
        put("default_material", n.defaultMaterial.name)
        n.northMaterial?.let { put("north_material", it.name) }
        n.southMaterial?.let { put("south_material", it.name) }
        n.eastMaterial?.let { put("east_material", it.name) }
        n.westMaterial?.let { put("west_material", it.name) }
        n.ceilingMaterial?.let { put("ceiling_material", it.name) }
        n.floorMaterial?.let { put("floor_material", it.name) }
        if (n.walls.isNotEmpty()) {
            val wallsArr = JSONArray()
            n.walls.forEach { w ->
                wallsArr.put(
                    JSONObject().apply {
                        put("id", w.id)
                        put("label", w.label)
                        put("center_x", w.centerX.toDouble())
                        put("center_y", w.centerY.toDouble())
                        put("center_z", w.centerZ.toDouble())
                        put("width", w.width.toDouble())
                        put("height", w.height.toDouble())
                        put("thickness", w.thickness.toDouble())
                        put("yaw_deg", w.yawDeg.toDouble())
                        put("material", (w.material.preset ?: AcousticMaterialPreset.CONCRETE).name)
                    },
                )
            }
            put("walls", wallsArr)
        }
    }

    companion object {
        private fun parseMaterial(name: String?): AcousticMaterialPreset? =
            if (name.isNullOrBlank()) null else AcousticMaterialPreset.entries.firstOrNull { it.name == name }

        private fun parseWalls(arr: JSONArray?): List<WallObstacle> {
            if (arr == null || arr.length() == 0) return emptyList()
            return buildList {
                for (i in 0 until minOf(arr.length(), 32)) {
                    val wObj = arr.optJSONObject(i) ?: continue
                    val matPreset = parseMaterial(wObj.optString("material", null))
                        ?.takeIf { it != AcousticMaterialPreset.OPEN_AIR }
                        ?: AcousticMaterialPreset.CONCRETE
                    add(
                        WallObstacle(
                            id = wObj.optString("id").ifBlank { "wall_${UUID.randomUUID().toString().take(8)}" },
                            label = wObj.optString("label").ifBlank { "Vách ngăn ${i + 1}" },
                            centerX = wObj.optDouble("center_x", 0.0).toFloat(),
                            centerY = wObj.optDouble("center_y", 0.0).toFloat(),
                            centerZ = wObj.optDouble("center_z", 1.5).toFloat(),
                            width = wObj.optDouble("width", 2.0).toFloat(),
                            height = wObj.optDouble("height", 3.0).toFloat(),
                            thickness = wObj.optDouble("thickness", 0.2).toFloat(),
                            yawDeg = wObj.optDouble("yaw_deg", 0.0).toFloat(),
                            material = matPreset.toMaterial(),
                        ),
                    )
                }
            }
        }

        private fun formatMeters(v: Float): String {
            val rounded = kotlin.math.round(v * 10f) / 10f
            return if (rounded == rounded.toInt().toFloat()) rounded.toInt().toString() else rounded.toString()
        }

        fun fromJsonObject(obj: JSONObject, fallbackId: String? = null): SavedEnvironmentPreset {
            val id = obj.optString("id").ifBlank { fallbackId ?: UUID.randomUUID().toString() }
            val defaultMat = parseMaterial(obj.optString("default_material"))
                ?.takeIf { it != AcousticMaterialPreset.OPEN_AIR }
                ?: AcousticMaterialPreset.PLASTER
            return SavedEnvironmentPreset(
                id = id,
                name = obj.optString("name", "Môi trường mới"),
                widthX = obj.optDouble("width_x", 6.0).toFloat(),
                lengthY = obj.optDouble("length_y", 8.0).toFloat(),
                heightZ = obj.optDouble("height_z", 3.2).toFloat(),
                hasNorthWall = obj.optBoolean("has_north_wall", true),
                hasSouthWall = obj.optBoolean("has_south_wall", true),
                hasEastWall = obj.optBoolean("has_east_wall", true),
                hasWestWall = obj.optBoolean("has_west_wall", true),
                hasCeiling = obj.optBoolean("has_ceiling", true),
                hasFloor = obj.optBoolean("has_floor", true),
                defaultMaterial = defaultMat,
                northMaterial = parseMaterial(obj.optString("north_material", null)),
                southMaterial = parseMaterial(obj.optString("south_material", null)),
                eastMaterial = parseMaterial(obj.optString("east_material", null)),
                westMaterial = parseMaterial(obj.optString("west_material", null)),
                ceilingMaterial = parseMaterial(obj.optString("ceiling_material", null)),
                floorMaterial = parseMaterial(obj.optString("floor_material", null)),
                walls = parseWalls(obj.optJSONArray("walls")),
            ).normalized()
        }
    }
}

object EnvironmentPresetStore {
    private const val FILE_NAME = "environment_presets_v1.json"

    val selectableMaterials: List<AcousticMaterialPreset> =
        AcousticMaterialPreset.entries.filter { it != AcousticMaterialPreset.OPEN_AIR }

    fun defaultPresets(): List<SavedEnvironmentPreset> = listOf(
        SavedEnvironmentPreset(
            id = "env_mastering_studio",
            name = "Phòng thu Mastering",
            widthX = 4.5f,
            lengthY = 5.5f,
            heightZ = 2.8f,
            defaultMaterial = AcousticMaterialPreset.ACOUSTIC_FOAM,
            floorMaterial = AcousticMaterialPreset.WOOD,
            southMaterial = AcousticMaterialPreset.HEAVY_CURTAIN,
        ),
        SavedEnvironmentPreset(
            id = "env_living_room",
            name = "Phòng khách gia đình",
            widthX = 5.0f,
            lengthY = 6.5f,
            heightZ = 3.0f,
            defaultMaterial = AcousticMaterialPreset.PLASTER,
            floorMaterial = AcousticMaterialPreset.CARPET,
            westMaterial = AcousticMaterialPreset.GLASS,
            southMaterial = AcousticMaterialPreset.HEAVY_CURTAIN,
        ),
        SavedEnvironmentPreset(
            id = "env_recital_hall",
            name = "Phòng hòa nhạc vừa",
            widthX = 10.0f,
            lengthY = 14.0f,
            heightZ = 6.0f,
            defaultMaterial = AcousticMaterialPreset.WOOD,
            eastMaterial = AcousticMaterialPreset.PLASTER,
            westMaterial = AcousticMaterialPreset.PLASTER,
        ),
        SavedEnvironmentPreset(
            id = "env_concert_hall",
            name = "Nhà hát lớn",
            widthX = 18.0f,
            lengthY = 26.0f,
            heightZ = 12.0f,
            defaultMaterial = AcousticMaterialPreset.PLASTER,
            floorMaterial = AcousticMaterialPreset.WOOD,
            northMaterial = AcousticMaterialPreset.WOOD,
            southMaterial = AcousticMaterialPreset.CARPET,
        ),
        SavedEnvironmentPreset(
            id = "env_open_stage",
            name = "Sân khấu ngoài trời (Mở trần)",
            widthX = 16.0f,
            lengthY = 20.0f,
            heightZ = 10.0f,
            hasNorthWall = true,
            hasSouthWall = false,
            hasEastWall = false,
            hasWestWall = false,
            hasCeiling = false,
            hasFloor = true,
            defaultMaterial = AcousticMaterialPreset.WOOD,
        ),
    )

    private fun storeFile(context: Context): File = File(context.filesDir, FILE_NAME)

    fun loadPresets(context: Context): List<SavedEnvironmentPreset> {
        val f = storeFile(context)
        if (!f.isFile) {
            val seeded = defaultPresets()
            savePresets(context, seeded)
            return seeded
        }
        return runCatching {
            val arr = JSONArray(f.readText())
            buildList {
                for (i in 0 until arr.length()) {
                    val obj = arr.optJSONObject(i) ?: continue
                    add(SavedEnvironmentPreset.fromJsonObject(obj))
                }
            }
        }.getOrElse {
            val seeded = defaultPresets()
            savePresets(context, seeded)
            seeded
        }
    }

    fun savePresets(context: Context, list: List<SavedEnvironmentPreset>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJsonObject()) }
        storeFile(context).writeText(arr.toString(2))
    }

    fun addPreset(context: Context, preset: SavedEnvironmentPreset): Pair<SavedEnvironmentPreset, List<SavedEnvironmentPreset>> {
        val current = loadPresets(context).toMutableList()
        val created = preset.copy(id = "env_${UUID.randomUUID().toString().take(8)}").normalized()
        current.add(created)
        savePresets(context, current)
        return created to current
    }

    fun updatePreset(context: Context, preset: SavedEnvironmentPreset): Pair<SavedEnvironmentPreset, List<SavedEnvironmentPreset>> {
        val current = loadPresets(context).toMutableList()
        val normalized = preset.normalized()
        val idx = current.indexOfFirst { it.id == normalized.id }
        if (idx >= 0) current[idx] = normalized else current.add(normalized)
        savePresets(context, current)
        return normalized to current
    }

    fun renamePreset(context: Context, id: String, newName: String): List<SavedEnvironmentPreset> {
        val trimmed = newName.trim()
        if (trimmed.isEmpty()) return loadPresets(context)
        val updated = loadPresets(context).map { if (it.id == id) it.copy(name = trimmed) else it }
        savePresets(context, updated)
        return updated
    }

    fun deletePreset(context: Context, id: String): List<SavedEnvironmentPreset> {
        val updated = loadPresets(context).filterNot { it.id == id }
        savePresets(context, updated)
        return updated
    }

    fun restoreDefaults(context: Context): List<SavedEnvironmentPreset> {
        val defaults = defaultPresets()
        savePresets(context, defaults)
        return defaults
    }

    fun exportToJson(preset: SavedEnvironmentPreset): String =
        JSONObject().apply {
            put("schema", "mediatool_environment_preset_v1")
            put("preset", preset.toJsonObject())
        }.toString(2)

    fun parseImportedPreset(rawJson: String): SavedEnvironmentPreset {
        val root = JSONObject(rawJson.trim())
        val presetObj = root.optJSONObject("preset") ?: root
        return SavedEnvironmentPreset.fromJsonObject(
            presetObj,
            fallbackId = "env_${UUID.randomUUID().toString().take(8)}",
        ).copy(id = "env_${UUID.randomUUID().toString().take(8)}")
    }

    fun importPreset(context: Context, rawJson: String): Pair<SavedEnvironmentPreset, List<SavedEnvironmentPreset>> {
        val imported = parseImportedPreset(rawJson)
        val current = loadPresets(context).toMutableList()
        current.add(imported)
        savePresets(context, current)
        return imported to current
    }
}
