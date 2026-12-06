package com.aistudio.mediatool.core

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.StatFs
import android.provider.OpenableColumns
import java.io.File
import java.io.InputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Disk estimates use decoded Float32 size, never compressed input size as a PCM estimate. */
internal object SpatialStorageBudget {
    private const val FLOOR_BYTES = 128L * 1024 * 1024
    fun pcmBytes(durationMs: Long, channels: Int): Long {
        require(durationMs >= 0 && channels in 1..8)
        return Math.multiplyExact(Math.multiplyExact(durationMs, 48L), channels * 4L)
    }

    fun framesBytes(frames: Long, channels: Int = 2): Long {
        require(frames >= 0 && channels in 1..8)
        return Math.multiplyExact(frames, channels * 4L)
    }

    fun requireFree(directory: File, additionalBytes: Long = 0, operation: String = "xử lý âm thanh") {
        require(additionalBytes >= 0)
        var existing = directory
        while (!existing.exists()) existing = existing.parentFile ?: error("Không tìm thấy bộ nhớ lưu trữ")
        val free = StatFs(existing.absolutePath).availableBytes
        val margin = maxOf(FLOOR_BYTES, additionalBytes / 10)
        val required = Math.addExact(additionalBytes, margin)
        require(free >= required) {
            "Không đủ dung lượng trống để $operation. Cần khoảng ${required / (1024 * 1024)} MiB, còn ${free / (1024 * 1024)} MiB."
        }
    }

    fun durationMs(file: File): Long? = runCatching {
        val r = MediaMetadataRetriever()
        try {
            r.setDataSource(file.absolutePath)
            r.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()?.takeIf { it > 0 }
        } finally { r.release() }
    }.getOrNull()

    fun requireDecode(file: File, directory: File, channels: Int) {
        val bytes = durationMs(file)?.let { pcmBytes(it, channels) } ?: 0L
        requireFree(directory, bytes, "giải mã PCM")
    }

    fun uriBytes(context: Context, uri: Uri): Long? = runCatching {
        if (uri.scheme == "file") uri.path?.let { File(it).length() }
        else context.contentResolver.query(uri, arrayOf(OpenableColumns.SIZE), null, null, null)?.use {
            if (it.moveToFirst() && !it.isNull(0)) it.getLong(0).takeIf { n -> n >= 0 } else null
        }
    }.getOrNull()

    /** Stream without keeping the input in RAM; recheck even for unknown SAF length. */
    suspend fun copyChecked(input: InputStream, output: File) {
        val parent = checkNotNull(output.parentFile)
        requireFree(parent)
        val buffer = ByteArray(256 * 1024)
        var sinceCheck = 0L
        try {
            output.outputStream().buffered().use { out ->
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0) continue
                    out.write(buffer, 0, count)
                    sinceCheck += count
                    if (sinceCheck >= 8L * 1024 * 1024) {
                        out.flush()
                        requireFree(parent)
                        sinceCheck = 0
                    }
                }
            }
        } catch (error: Throwable) {
            output.delete()
            throw error
        }
    }

    // Conservative local workspace estimate: stereo render and final encoding, including
    // speed changes, tail and container overhead. Video source duplication is additional.
    fun exportBytes(frames: Long, speed: Float, tailSeconds: Int = 31, sampleRate: Int = 48_000): Long {
        require(tailSeconds in 0..60 && sampleRate in 8_000..192_000)
        val withTail = Math.addExact(frames, tailSeconds.toLong() * sampleRate)
        val render = framesBytes(withTail)
        val finalFrames = kotlin.math.ceil(withTail.toDouble() * maxOf(48_000, sampleRate) / sampleRate / speed.coerceIn(0.5f, 2f)).toLong()
        val encoded = framesBytes(finalFrames)
        return Math.addExact(render, encoded)
    }
}
