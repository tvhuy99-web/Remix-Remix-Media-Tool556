package com.aistudio.mediatool.core.spatial.environment

import android.content.Context

data class EnvironmentRoomUserSettings(
    val simulationOptions: EnvironmentSimulationOptions = EnvironmentSimulationOptions(),
    val moveRelativeToFacing: Boolean = false,
    val headTrackingEnabled: Boolean = false,
    val stepMeters: Float = 0.5f,
    val playbackBuffer: EnvironmentPlaybackBuffer = EnvironmentPlaybackBuffer.AUTO,
    val simulationThreads: Int = 2,
    val dspThreads: Int = 2,
)

object EnvironmentRoomPreferences {
    private const val PREFS_NAME = "environment_3d_room_prefs"

    fun load(context: Context): EnvironmentRoomUserSettings {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val tierName = prefs.getString("quality_tier", null)
        val tier = EnvironmentQualityTier.entries.firstOrNull { it.name == tierName }
            ?: EnvironmentQualityTier.MOBILE_BALANCED
        val reflMix = prefs.getFloat("reflections_mix", 1.0f).takeIf { it.isFinite() }?.coerceIn(0f, 1.5f) ?: 1.0f
        val directMix = prefs.getFloat("direct_mix", 1.0f).takeIf { it.isFinite() }?.coerceIn(0.5f, 1.5f) ?: 1.0f
        val step = prefs.getFloat("step_meters", 0.5f).takeIf { it.isFinite() && it >= 0.75f }?.let { 1.0f } ?: 0.5f
        return EnvironmentRoomUserSettings(
            simulationOptions = EnvironmentMixPolicy.options(
                EnvironmentSimulationOptions(
                    qualityTier = tier,
                    directMix = directMix,
                    reflectionsMix = reflMix,
                    enableReflections = reflMix > 0.001f,
                    enableDoppler = prefs.getBoolean("enable_doppler", false),
                    longRoomIr = prefs.getBoolean("long_room_ir", false),
                ),
            ),
            moveRelativeToFacing = prefs.getBoolean("move_relative_to_facing", false),
            headTrackingEnabled = prefs.getBoolean("head_tracking_enabled", false),
            stepMeters = step,
            playbackBuffer = EnvironmentPlaybackBuffer.entries.firstOrNull { it.name == prefs.getString("playback_buffer", null) }
                ?: EnvironmentPlaybackBuffer.AUTO,
            simulationThreads = prefs.getInt("simulation_threads", 2).coerceIn(2, 4),
            dspThreads = prefs.getInt("dsp_threads", 2).coerceIn(1, 4),
        )
    }

    fun save(context: Context, settings: EnvironmentRoomUserSettings) {
        val opts = EnvironmentMixPolicy.options(settings.simulationOptions)
        context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit()
            .putString("quality_tier", opts.qualityTier.name)
            .putFloat("direct_mix", opts.directMix)
            .putFloat("reflections_mix", opts.reflectionsMix)
            .putBoolean("enable_doppler", opts.enableDoppler)
            .putBoolean("long_room_ir", opts.longRoomIr)
            .putString("playback_buffer", settings.playbackBuffer.name)
            .putInt("simulation_threads", settings.simulationThreads.coerceIn(2, 4))
            .putInt("dsp_threads", settings.dspThreads.coerceIn(1, 4))
            .putBoolean("move_relative_to_facing", settings.moveRelativeToFacing)
            .putBoolean("head_tracking_enabled", settings.headTrackingEnabled)
            .putFloat("step_meters", if (settings.stepMeters >= 0.75f) 1.0f else 0.5f)
            .apply()
    }
}
