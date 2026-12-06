package com.aistudio.mediatool.core

import java.io.File
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/** Protect active task directories from both general and spatial orphan cleanup. */
internal object MediaCachePins {
    private val counts = mutableMapOf<String, Int>()
    private val readers = mutableMapOf<String, Int>()
    private val retired = mutableMapOf<String, Boolean>()
    private fun path(file: File) = runCatching { file.canonicalPath }.getOrDefault(file.absolutePath)

    @Synchronized fun pin(file: File) {
        val key = path(file)
        counts[key] = (counts[key] ?: 0) + 1
    }

    @Synchronized fun unpin(file: File) {
        val key = path(file)
        val n = counts[key] ?: return
        if (n <= 1) counts.remove(key) else counts[key] = n - 1
    }

    @Synchronized fun isPinned(file: File): Boolean {
        val key = path(file)
        return counts.keys.any { overlaps(key, it) } || readers.keys.any { overlaps(key, it) }
    }

    private fun overlaps(a: String, b: String): Boolean =
        a == b || a.startsWith(b + File.separator) || b.startsWith(a + File.separator)

    /**
     * Export readers own immutable PCM until native rendering is complete.
     * Unlike a player's directory pin, this also protects against explicit
     * deletion/replacement by that player, not only orphan cleanup.
     */
    @Synchronized fun retainFiles(files: List<File>): Closeable {
        val keys = files.map(::path).distinct()
        require(files.isNotEmpty() && files.all { it.isFile && it.length() > 0L }) {
            "Dữ liệu PCM không còn khả dụng; hãy nạp lại nguồn âm thanh."
        }
        require(keys.none { key -> retired.keys.any { overlaps(key, it) } }) {
            "Dữ liệu PCM đang được thu hồi; hãy nạp lại nguồn âm thanh."
        }
        for (key in keys) readers[key] = (readers[key] ?: 0) + 1
        val closed = AtomicBoolean(false)
        return Closeable {
            if (closed.compareAndSet(false, true)) releaseReaders(keys)
        }
    }

    @Synchronized private fun releaseReaders(keys: List<String>) {
        for (key in keys) {
            val n = readers[key] ?: continue
            if (n <= 1) readers.remove(key) else readers[key] = n - 1
        }
        val iterator = retired.iterator()
        while (iterator.hasNext()) {
            val (key, recursive) = iterator.next()
            if (readers.keys.none { overlaps(key, it) }) {
                runCatching { if (recursive) File(key).deleteRecursively() else File(key).delete() }
                iterator.remove()
            }
        }
    }

    /** Called by the owner only after it stops using a file/directory. */
    @Synchronized fun deleteWhenUnused(file: File, recursively: Boolean = false) {
        val key = path(file)
        if (readers.keys.any { overlaps(key, it) }) {
            retired[key] = recursively || retired[key] == true
        } else if (recursively) {
            file.deleteRecursively()
        } else {
            file.delete()
        }
    }

    @Synchronized fun deleteIfUnpinned(file: File, recursively: Boolean = false): Boolean {
        if (isPinned(file)) return false
        return if (recursively) file.deleteRecursively() else file.delete()
    }
}
