package com.aistudio.mediatool.core.ml

import java.io.File

/** Explicit identities, including the combined music file in a four-stem result. */
internal object StemResultFiles {
    private val two = listOf("vocals", "music")
    private val four = two + listOf("drums", "bass", "other")

    fun paths(state: SeparationState.Success): Map<String, String> = linkedMapOf(
        "vocals" to state.vocalsFile, "music" to state.musicFile,
        "drums" to state.drumsFile, "bass" to state.bassFile, "other" to state.otherFile,
    ).mapNotNull { (role, file) -> file?.let { role to it.absolutePath } }.toMap()

    fun restore(named: Map<String, String>, legacy: List<String>, orderKnown: Boolean): SeparationState.Success? {
        val entries = if (named.isNotEmpty()) named else {
            if (!orderKnown) return null
            val roles = when (legacy.size) {
                two.size -> two
                four.size -> four
                else -> return null
            }
            roles.zip(legacy).toMap()
        }
        if (entries.keys != two.toSet() && entries.keys != four.toSet()) return null
        val files = entries.mapValues { File(it.value) }
        if (files.values.any { !it.isFile || it.length() <= 0L }) return null
        if (files.values.map { it.absolutePath }.distinct().size != files.size) return null
        return SeparationState.Success(
            vocalsFile = files.getValue("vocals"), musicFile = files.getValue("music"),
            drumsFile = files["drums"], bassFile = files["bass"], otherFile = files["other"],
        )
    }
}
