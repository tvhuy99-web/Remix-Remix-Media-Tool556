package com.aistudio.mediatool.core.spatial

import java.io.File

/**
 * Persisted selection: null = original engine default; token = explicit
 * Steam Audio Default; absolute path = original SOFA bytes. The token cannot
 * collide with an app-private absolute path. No schema migration is needed.
 */
internal object HrtfSelection {
    const val STEAM_DEFAULT = "@steam-audio-default"

    fun isFile(value: String?): Boolean = !value.isNullOrEmpty() && value != STEAM_DEFAULT

    /** Verify off the render thread, at native session admission or export. */
    fun requireUsable(value: String?) {
        if (!isFile(value)) return
        val file = File(checkNotNull(value))
        SofaFileChecks.requireContainer(file)
        if (file.parentFile?.name == "hrtf_library_v1") {
            val id = file.nameWithoutExtension
            require(SofaFileChecks.isId(id) && file.extension == "sofa" && SofaFileChecks.sha256(file) == id) {
                "Dữ liệu HRTF đã thay đổi. Hãy nhập lại SOFA trong thư viện."
            }
        }
    }

    fun environmentPath(value: String?): String? {
        requireUsable(value)
        return value.takeIf { isFile(it) }
    }
}
