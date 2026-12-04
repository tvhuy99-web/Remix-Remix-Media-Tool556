package com.aistudio.mediatool.core

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext

data class RecentMediaEntry(
    val file: File,
    val displayName: String,
    val sourceLabel: String,
    val mimeType: String,
    val updatedAtMs: Long,
) {
    val isVideo: Boolean
        get() = mimeType.startsWith("video/", ignoreCase = true)

    fun contentUri(context: Context): Uri =
        FileProvider.getUriForFile(context, "${context.packageName}.provider", file)
}

/**
 * Persistent single-slot temporary media buffer stored in app-private filesDir.
 * Keeps the most recent processed audio/video until overwritten by a newer result so users can
 * chain tools without saving intermediate files to device storage.
 */
object RecentMediaBuffer {
    private const val PREFS_NAME = "recent_media_buffer_prefs"
    private const val DIR_NAME = "recent_media_buffer"

    private val SUPPORTED_EXTENSIONS = setOf(
        "mp3", "wav", "m4a", "flac", "ogg", "aac", "opus",
        "mp4", "mkv", "mov", "webm", "3gp",
    )

    private val ioLock = Any()
    private val handoffLock = Any()
    @Volatile private var loaded = false
    private var pendingHandoffRoute: String? = null
    private var pendingHandoffEntry: RecentMediaEntry? = null

    private val _latest = MutableStateFlow<RecentMediaEntry?>(null)
    val latest: StateFlow<RecentMediaEntry?> = _latest.asStateFlow()

    fun ensureLoaded(context: Context) {
        if (loaded) return
        synchronized(ioLock) {
            if (loaded) return
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val path = prefs.getString("file_path", null)
            val displayName = prefs.getString("display_name", null)
            val sourceLabel = prefs.getString("source_label", null)
            val mimeType = prefs.getString("mime_type", null)
            val updatedAt = prefs.getLong("updated_at_ms", 0L)
            if (!path.isNullOrBlank() && !displayName.isNullOrBlank() && !mimeType.isNullOrBlank()) {
                val f = File(path)
                if (f.isFile && f.length() > 0L) {
                    _latest.value = RecentMediaEntry(
                        file = f,
                        displayName = displayName,
                        sourceLabel = sourceLabel ?: "Xử lý gần nhất",
                        mimeType = mimeType,
                        updatedAtMs = updatedAt,
                    )
                }
            }
            loaded = true
        }
    }

    fun isSupportedMediaFile(file: File): Boolean =
        file.extension.lowercase(Locale.US) in SUPPORTED_EXTENSIONS

    fun isSupportedMediaMime(mimeType: String?): Boolean {
        val m = mimeType?.lowercase(Locale.US) ?: return false
        return m.startsWith("audio/") || m.startsWith("video/")
    }

    fun inferSourceLabel(fileName: String): String {
        val lower = fileName.lowercase(Locale.US)
        return when {
            lower.contains("khong_gian_3d") || lower.contains("spatial") -> "Không gian 3D"
            lower.contains("trimmed") || lower.contains("trim") -> "Cắt"
            lower.contains("joined") || lower.contains("join") -> "Nối"
            lower.contains("mixed") || lower.contains("mix") -> "Trộn"
            lower.contains("record") -> "Ghi âm"
            lower.contains("clean") || lower.contains("voice") -> "Lọc ồn"
            lower.contains("vocals") || lower.contains("music") ||
                lower.contains("drums") || lower.contains("bass") || lower.contains("stem") -> "Tách nhạc"
            lower.contains("img2vid") -> "Tạo video"
            lower.contains("sub") -> "Phụ đề"
            else -> "Xử lý gần nhất"
        }
    }

    suspend fun saveFromFile(
        context: Context,
        sourceFile: File,
        sourceLabel: String? = null,
        displayName: String = sourceFile.name,
    ): RecentMediaEntry? = withContext(Dispatchers.IO) {
        if (!sourceFile.isFile || sourceFile.length() <= 0L || !isSupportedMediaFile(sourceFile)) {
            return@withContext null
        }
        val appContext = context.applicationContext
        ensureLoaded(appContext)
        val ext = sourceFile.extension.lowercase(Locale.US).ifBlank { "mp3" }
        val mime = FileExportManager.mimeTypeFor(sourceFile)
        val label = sourceLabel?.takeIf { it.isNotBlank() } ?: inferSourceLabel(displayName)

        synchronized(ioLock) {
            runCatching {
                val dir = File(appContext.filesDir, DIR_NAME).apply { mkdirs() }
                val tmp = File(dir, "latest_tmp_${System.currentTimeMillis()}.$ext")
                sourceFile.inputStream().use { input ->
                    tmp.outputStream().use { output -> input.copyTo(output) }
                }
                val target = File(dir, "latest.$ext")
                dir.listFiles()?.forEach { existing ->
                    if (existing != tmp && existing != target) existing.delete()
                }
                if (target.exists()) target.delete()
                check(tmp.renameTo(target)) { "Không thể cập nhật bộ nhớ tạm" }
                persistLocked(appContext, target, displayName, label, mime)
            }.getOrNull()
        }
    }

    suspend fun saveFromUri(
        context: Context,
        uri: Uri,
        displayName: String,
        mimeType: String,
        sourceLabel: String? = null,
    ): RecentMediaEntry? = withContext(Dispatchers.IO) {
        if (!isSupportedMediaMime(mimeType)) return@withContext null
        val appContext = context.applicationContext
        ensureLoaded(appContext)
        val ext = displayName.substringAfterLast('.', "").lowercase(Locale.US)
            .takeIf { it in SUPPORTED_EXTENSIONS }
            ?: if (mimeType.startsWith("video/", ignoreCase = true)) "mp4" else "mp3"
        val label = sourceLabel?.takeIf { it.isNotBlank() } ?: inferSourceLabel(displayName)

        synchronized(ioLock) {
            runCatching {
                val dir = File(appContext.filesDir, DIR_NAME).apply { mkdirs() }
                val tmp = File(dir, "latest_tmp_${System.currentTimeMillis()}.$ext")
                appContext.contentResolver.openInputStream(uri)?.use { input ->
                    tmp.outputStream().use { output -> input.copyTo(output) }
                } ?: return@runCatching null
                if (tmp.length() <= 0L) {
                    tmp.delete()
                    return@runCatching null
                }
                val target = File(dir, "latest.$ext")
                dir.listFiles()?.forEach { existing ->
                    if (existing != tmp && existing != target) existing.delete()
                }
                if (target.exists()) target.delete()
                check(tmp.renameTo(target)) { "Không thể cập nhật bộ nhớ tạm" }
                persistLocked(appContext, target, displayName, label, mimeType)
            }.getOrNull()
        }
    }

    fun stageHandoff(targetRoute: String, entry: RecentMediaEntry) {
        synchronized(handoffLock) {
            pendingHandoffRoute = targetRoute
            pendingHandoffEntry = entry
        }
    }

    fun consumePendingHandoff(targetRoute: String): RecentMediaEntry? {
        synchronized(handoffLock) {
            if (pendingHandoffRoute == targetRoute) {
                val entry = pendingHandoffEntry
                pendingHandoffRoute = null
                pendingHandoffEntry = null
                return entry?.takeIf { it.file.isFile && it.file.length() > 0L }
            }
            return null
        }
    }

    private fun persistLocked(
        appContext: Context,
        target: File,
        displayName: String,
        sourceLabel: String,
        mimeType: String,
    ): RecentMediaEntry {
        val now = System.currentTimeMillis()
        val entry = RecentMediaEntry(
            file = target,
            displayName = displayName,
            sourceLabel = sourceLabel,
            mimeType = mimeType,
            updatedAtMs = now,
        )
        appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString("file_path", target.absolutePath)
            .putString("display_name", displayName)
            .putString("source_label", sourceLabel)
            .putString("mime_type", mimeType)
            .putLong("updated_at_ms", now)
            .apply()
        _latest.value = entry
        return entry
    }
}
