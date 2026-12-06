package com.aistudio.mediatool.core.spatial

import android.content.Context
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import org.json.JSONArray
import org.json.JSONObject

data class SavedBrirRoom(
    val id: String,
    val name: String,
    val assetFileName: String? = null,
    val filePath: String? = null,
)

/**
 * Persistent library for True-Stereo & 7.1 BRIR rooms (11 bundled rooms + user-imported .wav/.irs).
 * Built-in rooms are materialized into the library JSON on first load so every entry supports
 * rename, delete, export (.wav/.irs), and import uniformly.
 */
object BrirRoomStore {
    private const val FILE_NAME = "brir_rooms_library.json"
    private const val ROOMS_DIR = "brir_rooms"
    private const val SCHEMA_VERSION = 3
    private const val MAX_BRIR_FILE_BYTES = 16L * 1024L * 1024L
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
        require(sourceFile.length() <= MAX_BRIR_FILE_BYTES) { "Tệp BRIR vượt quá giới hạn 16 MB" }
        validateWavFile(sourceFile)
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

    private val channelCountCache = ConcurrentHashMap<String, Int>()
    private val bundledSurroundAssets = setOf(
        "ash_wdr_broadcast_hall.wav",
        "ash_ilmenau_tv_hall.wav",
        "ash_auditorium_berlin.wav",
    )

    fun getChannelCount(context: Context, room: SavedBrirRoom?): Int {
        if (room == null) return 0
        channelCountCache[room.id]?.let { return it }
        val asset = room.assetFileName
        if (asset != null) {
            val ch = if (asset in bundledSurroundAssets) 14 else 4
            channelCountCache[room.id] = ch
            return ch
        }
        val file = room.filePath?.let(::File)?.takeIf { it.isFile && it.length() >= 44L } ?: return 4
        val detected = runCatching {
            RandomAccessFile(file, "r").use { raf ->
                val riff = ByteArray(12)
                raf.readFully(riff)
                if (String(riff, 0, 4, Charsets.US_ASCII) != "RIFF") return@use 4
                val hdr = ByteArray(8)
                while (raf.filePointer + 8L <= raf.length()) {
                    raf.readFully(hdr)
                    val id = String(hdr, 0, 4, Charsets.US_ASCII)
                    val sz = ByteBuffer.wrap(hdr, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                    if (id == "fmt " && sz >= 16L) {
                        val fmt = ByteArray(16)
                        raf.readFully(fmt)
                        return@use ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN).getShort(2).toInt() and 0xFFFF
                    }
                    val next = raf.filePointer + sz + (sz and 1L)
                    if (next > raf.length()) break
                    raf.seek(next)
                }
                4
            }
        }.getOrDefault(4)
        channelCountCache[room.id] = detected
        return detected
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

    internal fun validateWavFile(file: File) { readWavInfo(file) }

    internal fun readWavInfo(file: File): BrirWavInfo {
        require(file.isFile && file.length() in 44L..MAX_BRIR_FILE_BYTES) { "Tệp BRIR không hợp lệ hoặc vượt giới hạn 16 MB; không cắt bớt dữ liệu." }
        return RandomAccessFile(file, "r").use { raf ->
            val riff = ByteArray(12)
            raf.readFully(riff)
            val riffId = String(riff, 0, 4, Charsets.US_ASCII)
            val waveId = String(riff, 8, 4, Charsets.US_ASCII)
            require(riffId == "RIFF" && waveId == "WAVE") {
                "Tệp BRIR không đúng định dạng RIFF/WAVE"
            }
            var audioFormat = 0
            var numChannels = 0
            var sampleRate = 0
            var bitsPerSample = 0
            var dataBytes = 0L
            val header = ByteArray(8)
            while (raf.filePointer + 8L <= raf.length()) {
                raf.readFully(header)
                val chunkId = String(header, 0, 4, Charsets.US_ASCII)
                val chunkSize = ByteBuffer.wrap(header, 4, 4).order(ByteOrder.LITTLE_ENDIAN).int.toLong() and 0xFFFFFFFFL
                require(chunkSize <= raf.length() - raf.filePointer) { "Tệp BRIR bị cắt hoặc kích thước chunk không hợp lệ" }
                if (chunkId == "fmt " && chunkSize >= 16L) {
                    val fmtLen = minOf(chunkSize, 40L).toInt()
                    val fmt = ByteArray(fmtLen)
                    raf.readFully(fmt)
                    val bb = ByteBuffer.wrap(fmt).order(ByteOrder.LITTLE_ENDIAN)
                    audioFormat = bb.getShort(0).toInt() and 0xFFFF
                    numChannels = bb.getShort(2).toInt() and 0xFFFF
                    sampleRate = bb.getInt(4)
                    bitsPerSample = bb.getShort(14).toInt() and 0xFFFF
                    if (audioFormat == 0xFFFE) {
                        require(fmtLen >= 40) { "Header WAV extensible không đầy đủ" }
                        audioFormat = bb.getShort(24).toInt() and 0xFFFF
                    }
                    val remaining = chunkSize - fmtLen
                    if (remaining > 0L) raf.seek(raf.filePointer + remaining)
                } else if (chunkId == "data") {
                    dataBytes = chunkSize
                    break
                } else {
                    val nextPos = raf.filePointer + chunkSize
                    if (nextPos > raf.length()) break
                    raf.seek(nextPos)
                }
                if ((chunkSize and 1L) != 0L && raf.filePointer < raf.length()) {
                    raf.seek(raf.filePointer + 1L)
                }
            }
            require(dataBytes > 0L) { "Tệp BRIR không có dữ liệu âm thanh" }
            require(sampleRate in 8000..192000) { "Tần số lấy mẫu BRIR không hợp lệ ($sampleRate Hz)" }
            require(numChannels == 2 || numChannels == 4 || numChannels == 14 || numChannels == 16) {
                "Số kênh BRIR không được hỗ trợ ($numChannels kênh; cần 2, 4, 14 hoặc 16 kênh)"
            }
            require((audioFormat == 1 && bitsPerSample in setOf(16, 24, 32)) ||
                (audioFormat == 3 && bitsPerSample == 32)) {
                "Mã hóa WAV BRIR không được hỗ trợ (cần PCM 16/24/32-bit hoặc Float 32-bit)"
            }
            val frameBytes = numChannels * (bitsPerSample / 8)
            require(dataBytes % frameBytes.toLong() == 0L) { "Dữ liệu BRIR không đủ frame PCM" }
            BrirWavInfo(sampleRate, numChannels, dataBytes / frameBytes, dataBytes)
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
