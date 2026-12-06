package com.aistudio.mediatool.core

import java.io.File

/** Protect active task directories from both general and spatial orphan cleanup. */
internal object MediaCachePins {
    private val counts = mutableMapOf<String, Int>()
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
        return counts.keys.any { key == it || key.startsWith(it + File.separator) || it.startsWith(key + File.separator) }
    }

    @Synchronized fun deleteIfUnpinned(file: File, recursively: Boolean = false): Boolean {
        if (isPinned(file)) return false
        return if (recursively) file.deleteRecursively() else file.delete()
    }
}
