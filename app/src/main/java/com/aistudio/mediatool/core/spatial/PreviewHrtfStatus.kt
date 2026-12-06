package com.aistudio.mediatool.core.spatial

/** Native session state, not the persisted selection. A null path is a valid default HRTF. */
internal data class PreviewHrtfStatus(
    val loaded: Boolean = false,
    val activePath: String? = null,
    val pending: Boolean = false,
    val requestedPath: String? = null,
    val failed: Boolean = false,
)
