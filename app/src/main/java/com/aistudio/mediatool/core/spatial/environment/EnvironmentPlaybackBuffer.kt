package com.aistudio.mediatool.core.spatial.environment

/** Transport latency only: never changes the DSP frame size or any acoustic parameter. */
enum class EnvironmentPlaybackBuffer(val label: String, val frames: Int) {
    AUTO("Tự động (Ultra 85 ms)", 0),
    LOW("21 ms", 1024),
    MEDIUM("43 ms", 2048),
    LARGE("85 ms", 4096),
    EXTRA_LARGE("171 ms", 8192),
    MAXIMUM("341 ms", 16384);

    fun targetFrames(ultra: Boolean): Int =
        if (this == AUTO) (if (ultra) 4096 else 1024) else frames
}
