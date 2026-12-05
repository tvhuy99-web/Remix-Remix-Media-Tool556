package com.aistudio.mediatool.core.spatial.environment

import android.content.Context
import android.media.AudioAttributes
import android.media.SoundPool
import java.io.Closeable
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Low-latency CC0 sound effect player for the eyes-free 3D Acoustic Environment.
 * Uses Android [SoundPool] with `USAGE_ASSISTANCE_SONIFICATION` so cues mix cleanly
 * alongside Steam Audio playback and Vietnamese TTS without ducking or focus conflicts.
 *
 * Audio assets in `assets/env_sfx/` are CC0 1.0 Public Domain recordings by Kenney (kenney.nl).
 */
class EnvironmentSoundEffects(context: Context) : Closeable {

    private val appContext = context.applicationContext
    private val released = AtomicBoolean(false)
    private var stepAlternate = false

    private val soundPool: SoundPool = SoundPool.Builder()
        .setMaxStreams(6)
        .setAudioAttributes(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_SONIFICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                .build(),
        )
        .build()

    private val idFootstepHard = loadAsset("env_sfx/footstep_hard.ogg")
    private val idFootstepCarpet = loadAsset("env_sfx/footstep_carpet.ogg")
    private val idWallBump = loadAsset("env_sfx/wall_bump.wav")
    private val idElevateUp = loadAsset("env_sfx/elevate_up.wav")
    private val idElevateDown = loadAsset("env_sfx/elevate_down.wav")
    private val idDevicePickup = loadAsset("env_sfx/device_pickup.wav")
    private val idDevicePlace = loadAsset("env_sfx/device_place.wav")
    private val idTurnTick = loadAsset("env_sfx/turn_tick.wav")
    private val idMenuOpen = loadAsset("env_sfx/menu_open.wav")
    private val idMenuClose = loadAsset("env_sfx/menu_close.wav")
    private val idMenuTick = loadAsset("env_sfx/menu_tick.wav")
    private val idAdjustTick = loadAsset("env_sfx/adjust_tick.wav")
    private val idLimitError = loadAsset("env_sfx/limit_error.wav")
    private val idEnter = loadAsset("env_sfx/env_enter.wav")
    private val idExit = loadAsset("env_sfx/env_exit.wav")

    private fun loadAsset(path: String): Int = runCatching {
        appContext.assets.openFd(path).use { fd ->
            soundPool.load(fd, 1)
        }
    }.getOrDefault(0)

    private fun play(soundId: Int, volume: Float = 0.7f, rate: Float = 1.0f) {
        if (released.get() || soundId == 0) return
        runCatching {
            val v = volume.coerceIn(0.05f, 1.0f)
            soundPool.play(soundId, v, v, 1, 0, rate.coerceIn(0.5f, 2.0f))
        }
    }

    fun playFootstep(isSoftFloor: Boolean) {
        stepAlternate = !stepAlternate
        val rate = if (stepAlternate) 1.05f else 0.94f
        val id = if (isSoftFloor) idFootstepCarpet else idFootstepHard
        play(id, volume = if (isSoftFloor) 0.72f else 0.65f, rate = rate)
    }

    fun playWallBump() = play(idWallBump, volume = 0.85f, rate = 0.95f)
    fun playElevate(isUp: Boolean) = play(if (isUp) idElevateUp else idElevateDown, volume = 0.55f, rate = 1.0f)
    fun playDevicePickup() = play(idDevicePickup, volume = 0.72f, rate = 1.05f)
    fun playDevicePlace() = play(idDevicePlace, volume = 0.82f, rate = 1.0f)
    fun playTurnTick() = play(idTurnTick, volume = 0.48f, rate = 1.0f)
    fun playMenuOpen() = play(idMenuOpen, volume = 0.65f, rate = 1.0f)
    fun playMenuClose() = play(idMenuClose, volume = 0.65f, rate = 1.0f)
    fun playMenuTick() = play(idMenuTick, volume = 0.55f, rate = 1.0f)
    fun playAdjustTick(isUp: Boolean) = play(idAdjustTick, volume = 0.58f, rate = if (isUp) 1.12f else 0.88f)
    fun playLimitError() = play(idLimitError, volume = 0.65f, rate = 1.0f)
    fun playEnter() = play(idEnter, volume = 0.62f, rate = 1.0f)
    fun playExit() = play(idExit, volume = 0.62f, rate = 1.0f)

    override fun close() {
        if (released.compareAndSet(false, true)) {
            runCatching { soundPool.release() }
        }
    }
}
