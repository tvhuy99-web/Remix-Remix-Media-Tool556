package com.aistudio.mediatool.core.spatial.environment

import com.aistudio.mediatool.core.spatial.environment.EnvironmentAudioPlayer.PlacedAudioDevice

/** Share speaker semantics, not DSP state, between live and static offline room renders. */
internal object EnvironmentMixPolicy {
    fun hasSolo(devices: List<PlacedAudioDevice>, includePaused: Boolean = false): Boolean =
        devices.any { (includePaused || it.isPlaying) && !it.muted && it.totalFrames > 0L && it.solo }

    fun isAudible(device: PlacedAudioDevice, anySolo: Boolean, includePaused: Boolean = false): Boolean =
        (includePaused || device.isPlaying) && !device.muted && device.totalFrames > 0L && (!anySolo || device.solo)

    /** Export full tracks at the chosen pose. Only when all tracks are paused
     * may an offline render include paused, unmuted tracks. A muted playing
     * track must not cause an unrelated paused track to be substituted. */
    fun forExport(devices: List<PlacedAudioDevice>): List<PlacedAudioDevice> {
        val includePaused = devices.none { it.isPlaying }
        val anySolo = hasSolo(devices, includePaused)
        return devices.filter { isAudible(it, anySolo, includePaused) }.sortedBy { it.slotIndex }
    }

    fun source(device: PlacedAudioDevice, index: Int, active: Boolean, room: RoomDimensions): EnvironmentSource =
        EnvironmentSource(
            index = index, label = device.displayName,
            x = device.x, y = device.y, z = device.z,
            radiusM = device.radiusM,
            gain = if (active) device.gain else 0f,
            directivityWeight = device.directivityWeight, directivityPower = 1.5f,
            yawDeg = device.yawDeg, active = active,
        ).clampedTo(room)

    fun options(options: EnvironmentSimulationOptions): EnvironmentSimulationOptions = options.copy(
        directMix = options.directMix.coerceIn(0.5f, 1.5f),
        reflectionsMix = options.reflectionsMix.coerceIn(0.0f, 1.5f),
        enableReflections = options.enableReflections && options.reflectionsMix > 0.001f,
    )
}
