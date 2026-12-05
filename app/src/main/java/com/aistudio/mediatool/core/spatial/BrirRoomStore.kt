package com.aistudio.mediatool.core.spatial

import android.content.Context
import java.io.File
import java.util.UUID
import org.json.JSONArray
import org.json.JSONObject

data class SavedBrirRoom(
    val id: String,
    val name: String,
    val assetFileName: String? = null,
    val filePath: String? = null,
)

/**
 * Persistent library for True-Stereo BRIR rooms (4 bundled studio rooms + user-imported .wav/.irs).
 * Built-in rooms are materialized into the library JSON on first load so every entry supports
 * rename, delete, export (.wav/.irs), and import uniformly.
 */
object BrirRoomStore {
    private const val FILE_NAME = "brir_rooms_library.json"
    private const val ROOMS_DIR = "brir_rooms"
    private const val SCHEMA_VERSION = 3
    private val lock = Any()

    fun defaultRooms(): List<SavedBrirRoom> =
        BundledBrirPreset.entries
            .filter { it.assetFileName != null }
            .map { preset ->
                SavedBrirRoom(
                    id = "builtin_${preset.name.lowercase()}",
                    name = preset.label,
                    assetFileName = preset.assetFileName,
                    filePath = null,
                )
            }

    fun loadAll(context: Context): List<SavedBrirRoom> = synchronized(lock) {
        val file = storeFile(context)
        if (!file.isFile) {
            val defaults = defaultRooms()
            saveLocked(file, defaults)
            return@synchronized defaults
        }
        runCatching {
            val root = JSONObject(file.readText())
            val schema = root.optInt("schema", 1)
            val loaded = fromJsonArray(root.optJSONArray("rooms") ?: JSONArray())
            if (schema < SCHEMA_VERSION) {
                val defaultById = defaultRooms().associateBy { it.id }
                val refreshed = loaded.map { room ->
                    val def = defaultById[room.id]
                    if (def != null && room.id in setOf(
                            "builtin_wdr_broadcast_hall",
                            "builtin_ilmenau_tv_hall",
                            "builtin_auditorium_berlin",
                        ) && !room.name.contains("7.1")
                    ) {
                        room.copy(name = def.name)
                    } else {
                        room
                    }
                }
                val existingIds = refreshed.map { it.id }.toSet()
                val newlyBundled = defaultRooms().filterNot { it.id in existingIds }
                val merged = newlyBundled + refreshed
                saveLocked(file, merged)
                merged
            } else {
                loaded
            }
        }.getOrElse {
            val defaults = defaultRooms()
            saveLocked(file, defaults)
            defaults
        }
    }

    fun addRoom(
        context: Context,
        name: String,
        sourceFile: File,
        extension: String = "wav",
    ): Pair<SavedBrirRoom, List<SavedBrirRoom>> = synchronized(lock) {
        val cleanName = name.trim().take(60)
        require(cleanName.isNotEmpty()) { "Vui lòng nhập tên phòng BRIR" }
        require(sourceFile.isFile && sourceFile.length() >= 44L) { "Tệp BRIR không hợp lệ" }
        val cleanExt = extension.lowercase().trimStart('.').takeIf { it == "wav" || it == "irs" } ?: "wav"
        val dir = File(context.applicationContext.filesDir, ROOMS_DIR).apply { mkdirs() }
        val id = "user_${UUID.randomUUID().toString().take(8)}"
        val target = File(dir, "$id.$cleanExt")
        sourceFile.copyTo(target, overwrite = true)
        val created = SavedBrirRoom(
            id = id,
            name = cleanName,
            assetFileName = null,
            filePath = target.absolutePath,
        )
        val updated = loadAll(context) + created
        saveLocked(storeFile(context), updated)
        created to updated
    }

    fun renameRoom(context: Context, id: String, newName: String): List<SavedBrirRoom> =
        synchronized(lock) {
            val cleanName = newName.trim().take(60)
            require(cleanName.isNotEmpty()) { "Tên phòng không được để trống" }
            val updated = loadAll(context).map { room ->
                if (room.id == id) room.copy(name = cleanName) else room
            }
            saveLocked(storeFile(context), updated)
            updated
        }

    fun deleteRoom(context: Context, id: String): List<SavedBrirRoom> =
        synchronized(lock) {
            val current = loadAll(context)
            val removed = current.firstOrNull { it.id == id }
            val updated = current.filterNot { it.id == id }
            saveLocked(storeFile(context), updated)
            removed?.filePath?.let(::File)?.takeIf {
                it.isFile && it.parentFile?.name == ROOMS_DIR
            }?.delete()
            updated
        }

    fun restoreDefaults(context: Context): List<SavedBrirRoom> =
        synchronized(lock) {
            val defaults = defaultRooms()
            saveLocked(storeFile(context), defaults)
            defaults
        }

    fun resolveFile(context: Context, room: SavedBrirRoom): File? {
        room.filePath?.let { path ->
            val f = File(path)
            if (f.isFile && f.length() >= 44L) return f
        }
        room.assetFileName?.let { asset ->
            return BrirAssetStore.materializeBundledBrir(context.applicationContext, asset)
        }
        return null
    }

    fun resolveFilePath(context: Context, roomId: String?): String? {
        if (roomId.isNullOrBlank()) return null
        val room = loadAll(context).firstOrNull { it.id == roomId } ?: return null
        return resolveFile(context, room)?.absolutePath
    }

    fun exportExtension(room: SavedBrirRoom): String {
        val raw = room.filePath ?: room.assetFileName ?: "wav"
        val ext = raw.substringAfterLast('.', "wav").lowercase()
        return if (ext == "irs") "irs" else "wav"
    }

    fun toJsonArray(rooms: List<SavedBrirRoom>): JSONArray = JSONArray().apply {
        rooms.forEach { room ->
            put(
                JSONObject().apply {
                    put("id", room.id)
                    put("name", room.name)
                    if (room.assetFileName != null) put("asset_file_name", room.assetFileName)
                    if (room.filePath != null) put("file_path", room.filePath)
                },
            )
        }
    }

    fun fromJsonArray(arr: JSONArray): List<SavedBrirRoom> = buildList {
        for (i in 0 until arr.length()) {
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id", "").trim()
            val name = obj.optString("name", "").trim().take(60)
            if (id.isEmpty() || name.isEmpty()) continue
            val asset = obj.optString("asset_file_name", "").trim().ifEmpty { null }
            val path = obj.optString("file_path", "").trim().ifEmpty { null }
            if (asset == null && path == null) continue
            add(SavedBrirRoom(id = id, name = name, assetFileName = asset, filePath = path))
        }
    }

    private fun storeFile(context: Context): File =
        File(context.applicationContext.filesDir, FILE_NAME)

    private fun saveLocked(file: File, rooms: List<SavedBrirRoom>) {
        val root = JSONObject().apply {
            put("schema", SCHEMA_VERSION)
            put("rooms", toJsonArray(rooms))
        }
        file.parentFile?.mkdirs()
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeText(root.toString(2))
        if (!tmp.renameTo(file)) {
            tmp.copyTo(file, overwrite = true)
            tmp.delete()
        }
    }
}
