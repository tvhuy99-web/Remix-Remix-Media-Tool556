package com.aistudio.mediatool.core

import android.content.Context
import android.net.Uri
import androidx.core.content.FileProvider
import java.io.File
import java.io.InputStream
import java.io.FileOutputStream
import java.util.UUID
import android.os.StatFs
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
                _latest.value?.takeIf { it.file == sourceFile && it.file.isFile } ?:
                    publishSnapshot(appContext,ext,displayName,label,mime,sourceFile.length()) { sourceFile.inputStream() }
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
                val current = _latest.value
                if (current != null && current.file.isFile && current.contentUri(appContext) == uri) current
                else publishSnapshot(appContext,ext,displayName,label,mimeType,
                    runCatching { FileExportManager.contentLength(appContext,uri) }.getOrNull()?.takeIf { it > 0L }) {
                    appContext.contentResolver.openInputStream(uri) ?: error("Không mở được tệp nguồn")
                }
            }.getOrNull()
        }
    }

    /** Each generation has a unique URI. Never overwrite a file already handed
     * to another tool. Keep the previous result until the new copy is committed. */
    private fun publishSnapshot(context: Context, ext: String, name: String, label: String,
                                mime: String, expected: Long?, open: () -> InputStream): RecentMediaEntry {
        val dir = File(context.filesDir, DIR_NAME).apply { mkdirs() }
        val id = UUID.randomUUID().toString()
        val tmp = File(dir,"latest_tmp_$id.$ext")
        val target = File(dir,"latest_$id.$ext")
        val reserve = 64L*1024*1024
        fun checkFree(remaining:Long) {
            val free = StatFs(dir.absolutePath).availableBytes
            require(free >= reserve && remaining <= free-reserve) { "Không đủ dung lượng bộ nhớ tạm" }
        }
        var committed = false
        try {
            checkFree(expected ?: 0L)
            open().buffered().use { input ->
                FileOutputStream(tmp).use { output ->
                    val buffer=ByteArray(128*1024)
                    var copied=0L
                    var nextCheck=8L*1024*1024
                    while(true) {
                        val count=input.read(buffer)
                        if(count<0)break
                        if(count==0)continue
                        output.write(buffer,0,count)
                        copied+=count
                        if(copied>=nextCheck) {
                            checkFree((expected?.minus(copied) ?: 0L).coerceAtLeast(0L))
                            nextCheck=copied+8L*1024*1024
                        }
                    }
                    require(copied>0 && (expected==null || copied==expected)) { "Bản sao media không hoàn chỉnh" }
                    output.fd.sync()
                }
            }
            check(tmp.renameTo(target)) { "Không thể cập nhật bộ nhớ tạm" }
            val entry = persistLocked(context,target,name,label,mime)
            committed=true
            // Analysis A/B can retain an older generation until the screen exits.
            runCatching {
                dir.listFiles()?.forEach { existing ->
                    if(existing!=target && existing.name.startsWith("latest")) MediaCachePins.deleteIfUnpinned(existing)
                }
            }
            return entry
        } finally {
            tmp.delete()
            if(!committed) target.delete()
        }
    }

    internal fun retainForAnalysis(context:Context,uri:Uri):RecentMediaEntry? {
        val entry=_latest.value ?: return null
        if(uri!=Uri.fromFile(entry.file) && runCatching{entry.contentUri(context)}.getOrNull()!=uri) return null
        MediaCachePins.pin(entry.file)
        if(!entry.file.isFile) {
            MediaCachePins.unpin(entry.file)
            return null
        }
        return entry
    }

    internal fun releaseAnalysis(entry:RecentMediaEntry) {
        MediaCachePins.unpin(entry.file)
        if(_latest.value?.file!=entry.file) MediaCachePins.deleteIfUnpinned(entry.file)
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
        val saved = appContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString("file_path", target.absolutePath)
            .putString("display_name", displayName)
            .putString("source_label", sourceLabel)
            .putString("mime_type", mimeType)
            .putLong("updated_at_ms", now)
            .commit()
        check(saved) { "Không lưu được trạng thái bộ nhớ tạm" }
        _latest.value = entry
        return entry
    }
}
