package com.aistudio.mediatool.core.spatial.environment

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.net.Uri
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Real-time multi-device + spatial 3D SFX environment audio engine backed by [SteamAudioEnvironmentBridge].
 *
 * Source slot layout (8 total Steam Audio sources):
 * - Slots `0..5`: Up to 6 user-placed audio devices (speakers).
 * - Slot `6`: 3D spatial footsteps (placed beneath alternating left/right feet at floor height Z=0.05m).
 * - Slot `7`: 3D spatial world impacts (wall/ceiling/floor bumps at exact collision point, elevate, pickup/place).
 *
 * Every physical world SFX passes through the exact same Steam Audio HRTF + ray-traced room reverb
 * as the music, so bumping a left wall sounds on the left, bumping the ceiling sounds overhead,
 * and footsteps echo realistically according to the room's (X, Y, Z) size and wall materials.
 */
class EnvironmentAudioPlayer(
    context: Context,
    initialPreset: SavedEnvironmentPreset,
) {
    data class PlacedAudioDevice(
        val id: String,
        val slotIndex: Int,
        val displayName: String,
        val x: Float,
        val y: Float,
        val z: Float,
        val pcmFile: File,
        val totalFrames: Long,
        val gain: Float = 1.0f,
        val isPlaying: Boolean = true,
        val looping: Boolean = true,
        val muted: Boolean = false,
        val solo: Boolean = false,
        val radiusM: Float = 0.25f,
        val directivityWeight: Float = 0.0f,
        val yawDeg: Float = 180.0f,
    ) {
        val durationSeconds: Float
            get() = totalFrames.toFloat() / SAMPLE_RATE.toFloat()
    }

    private class OneShotPcmState {
        var samples: FloatArray? = null
        var cursor: Int = 0
        var gain: Float = 1.0f
        val isActive: Boolean
            get() = samples != null && cursor < (samples?.size ?: 0)
    }

    companion object {
        const val MAX_DEVICES = 6
        private const val SLOT_SFX_FOOTSTEP = 6
        private const val SLOT_SFX_WORLD = 7
        private const val TOTAL_BRIDGE_SOURCES = 8
        const val SAMPLE_RATE = 48000
        private const val FRAME_SIZE = 512
        private const val BLOCK_FRAMES = 512 // ~10.6 ms latency for crisp 3D footsteps & wall bumps
        private const val TAIL_HOLD_BLOCKS = 220 // ~2.3s room reverb tail after last SFX/pause
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val released = AtomicBoolean(false)
    private val globalPlaying = AtomicBoolean(false)
    private val deviceLock = Any()
    private val sfxLock = Any()

    private val cacheDir = File(appContext.cacheDir, "env_audio_${UUID.randomUUID().toString().take(8)}").apply {
        mkdirs()
    }

    private val bridge: SteamAudioEnvironmentBridge? = SteamAudioEnvironmentBridge.create(
        sampleRate = SAMPLE_RATE,
        frameSize = FRAME_SIZE,
        maxSources = TOTAL_BRIDGE_SOURCES,
        maxOrder = 1,
        maxDurationSec = 2.0f,
    )

    private var roomPreset: SavedEnvironmentPreset = initialPreset.normalized()
    private val devices = mutableListOf<PlacedAudioDevice>()
    private val deviceReaders = arrayOfNulls<RandomAccessFile>(MAX_DEVICES)
    private val deviceCursorFrames = LongArray(MAX_DEVICES)

    // Preloaded 48 kHz mono float32 PCM clips for spatial 3D SFX
    @Volatile private var pcmFootstepHard: FloatArray? = null
    @Volatile private var pcmFootstepCarpet: FloatArray? = null
    @Volatile private var pcmWallBump: FloatArray? = null
    @Volatile private var pcmDevicePickup: FloatArray? = null
    @Volatile private var pcmDevicePlace: FloatArray? = null
    @Volatile private var pcmElevateUp: FloatArray? = null
    @Volatile private var pcmElevateDown: FloatArray? = null

    private val sfxFootstepState = OneShotPcmState()
    private val sfxWorldState = OneShotPcmState()
    private var footstepLeftRightToggle = false
    @Volatile private var tailHoldBlocksRemaining = 0

    private val _placedDevices = MutableStateFlow<List<PlacedAudioDevice>>(emptyList())
    val placedDevices: StateFlow<List<PlacedAudioDevice>> = _placedDevices.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private var playbackJob: Job? = null

    init {
        bridge?.let { b ->
            val cfg = roomPreset.toEnvironmentConfig()
            b.applyConfig(cfg, runSync = true)
            for (i in 0 until TOTAL_BRIDGE_SOURCES) {
                b.updateSource(
                    EnvironmentSource(
                        index = i,
                        label = if (i < MAX_DEVICES) "Loa ${i + 1}" else "SFX $i",
                        x = 0f,
                        y = 0f,
                        z = 1.4f,
                        gain = if (i >= MAX_DEVICES) 1.0f else 0f,
                        active = i >= MAX_DEVICES,
                    ),
                )
            }
        }
        // Preload spatial 3D SFX clips in background and start the low-latency audio engine immediately.
        scope.launch { preloadSpatialSfxAssets() }
        startAudioEngine()
    }

    val isNativeReady: Boolean
        get() = bridge?.isOpen == true

    private fun roomDims(): RoomDimensions =
        RoomDimensions(roomPreset.widthX, roomPreset.lengthY, roomPreset.heightZ)

    private fun preloadSpatialSfxAssets() {
        pcmWallBump = loadWavAssetMonoFloat("env_sfx/wall_bump.wav")
        pcmDevicePickup = loadWavAssetMonoFloat("env_sfx/device_pickup.wav")
        pcmDevicePlace = loadWavAssetMonoFloat("env_sfx/device_place.wav")
        pcmElevateUp = loadWavAssetMonoFloat("env_sfx/elevate_up.wav")
        pcmElevateDown = loadWavAssetMonoFloat("env_sfx/elevate_down.wav")
        pcmFootstepHard = decodeAssetViaFfmpegToMonoFloat("env_sfx/footstep_hard.ogg")
        pcmFootstepCarpet = decodeAssetViaFfmpegToMonoFloat("env_sfx/footstep_carpet.ogg")
    }

    private fun loadWavAssetMonoFloat(assetPath: String): FloatArray? = runCatching {
        val bytes = appContext.assets.open(assetPath).use { it.readBytes() }
        if (bytes.size < 44) return null
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val channels = buf.getShort(22).toInt().coerceAtLeast(1)
        val bitsPerSample = buf.getShort(34).toInt()
        if (bitsPerSample != 16) return decodeAssetViaFfmpegToMonoFloat(assetPath)

        // Find "data" chunk
        var pos = 12
        var dataStart = -1
        var dataSize = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4, Charsets.US_ASCII)
            val chunkSize = buf.getInt(pos + 4)
            if (id == "data") {
                dataStart = pos + 8
                dataSize = chunkSize.coerceAtMost(bytes.size - dataStart)
                break
            }
            pos += 8 + chunkSize + (chunkSize and 1)
        }
        if (dataStart < 0 || dataSize <= 0) return null

        val totalFrames = dataSize / (2 * channels)
        val out = FloatArray(totalFrames)
        buf.position(dataStart)
        for (i in 0 until totalFrames) {
            var sum = 0f
            for (c in 0 until channels) {
                sum += buf.short / 32768f
            }
            out[i] = sum / channels
        }
        out
    }.getOrNull()

    private fun decodeAssetViaFfmpegToMonoFloat(assetPath: String): FloatArray? = runCatching {
        val tmpIn = File(cacheDir, "sfx_in_${assetPath.substringAfterLast('/')}")
        val tmpOut = File(cacheDir, "sfx_out_${assetPath.substringAfterLast('/')}.f32")
        appContext.assets.open(assetPath).use { input ->
            tmpIn.outputStream().use { output -> input.copyTo(output) }
        }
        try {
            val cmd = "-y -i \"${tmpIn.absolutePath}\" -vn -ac 1 -ar $SAMPLE_RATE -f f32le \"${tmpOut.absolutePath}\""
            val session = FFmpegKit.execute(cmd)
            if (!ReturnCode.isSuccess(session.returnCode) || !tmpOut.isFile || tmpOut.length() < 4L) {
                return null
            }
            val raw = tmpOut.readBytes()
            val count = raw.size / 4
            val out = FloatArray(count)
            val bb = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
            for (i in 0 until count) out[i] = bb.float
            out
        } finally {
            runCatching { tmpIn.delete() }
            runCatching { tmpOut.delete() }
        }
    }.getOrNull()

    /**
     * Plays a 3D spatialized footstep right beneath the listener's alternating left/right foot
     * at floor level (Z = 0.05m), inheriting the room's real Steam Audio reflections & reverb.
     */
    fun play3dFootstep(listenerPose: ListenerPose, isSoftFloor: Boolean) {
        val clip = (if (isSoftFloor) pcmFootstepCarpet else pcmFootstepHard)
            ?: pcmFootstepHard
            ?: pcmFootstepCarpet
            ?: return
        footstepLeftRightToggle = !footstepLeftRightToggle
        val sideOffset = if (footstepLeftRightToggle) -0.18f else 0.18f
        val yawRad = Math.toRadians(listenerPose.yawDeg.toDouble())
        // Right vector in architectural (X, Y) for yaw (0 = +Y, +90 = +X): (cos(yaw), -sin(yaw))
        val footX = listenerPose.x + (cos(yawRad) * sideOffset).toFloat()
        val footY = listenerPose.y - (sin(yawRad) * sideOffset).toFloat()
        val footZ = 0.15f

        bridge?.updateSource(
            EnvironmentSource(
                index = SLOT_SFX_FOOTSTEP,
                label = "Footstep",
                x = footX,
                y = footY,
                z = footZ,
                radiusM = 0.15f,
                gain = 1.25f,
                active = true,
            ).clampedTo(roomDims()),
        )
        synchronized(sfxLock) {
            sfxFootstepState.samples = clip
            sfxFootstepState.cursor = 0
            sfxFootstepState.gain = if (isSoftFloor) 1.15f else 1.0f
        }
        tailHoldBlocksRemaining = TAIL_HOLD_BLOCKS
    }

    /**
     * Plays a 3D spatialized wall/ceiling/floor collision impact at the exact 3D contact point
     * `(impactX, impactY, impactZ)`. Bumping a wall to your left sounds in your left ear,
     * behind you sounds behind your head, ceiling sounds overhead — with real room reverb.
     */
    fun play3dWallBump(impactX: Float, impactY: Float, impactZ: Float) {
        val clip = pcmWallBump ?: return
        bridge?.updateSource(
            EnvironmentSource(
                index = SLOT_SFX_WORLD,
                label = "WallBump",
                x = impactX,
                y = impactY,
                z = impactZ,
                radiusM = 0.2f,
                gain = 1.45f,
                active = true,
            ).clampedTo(roomDims()),
        )
        synchronized(sfxLock) {
            sfxWorldState.samples = clip
            sfxWorldState.cursor = 0
            sfxWorldState.gain = 1.25f
        }
        tailHoldBlocksRemaining = TAIL_HOLD_BLOCKS
    }

    /**
     * Plays a 3D elevation cue slightly above (going up) or below (going down) the listener's head.
     */
    fun play3dElevate(listenerPose: ListenerPose, isUp: Boolean) {
        val clip = (if (isUp) pcmElevateUp else pcmElevateDown) ?: return
        val targetZ = if (isUp) listenerPose.z + 0.55f else listenerPose.z - 0.55f
        bridge?.updateSource(
            EnvironmentSource(
                index = SLOT_SFX_WORLD,
                label = "Elevate",
                x = listenerPose.x,
                y = listenerPose.y,
                z = targetZ,
                radiusM = 0.15f,
                gain = 1.0f,
                active = true,
            ).clampedTo(roomDims()),
        )
        synchronized(sfxLock) {
            sfxWorldState.samples = clip
            sfxWorldState.cursor = 0
            sfxWorldState.gain = 0.9f
        }
        tailHoldBlocksRemaining = TAIL_HOLD_BLOCKS
    }

    /**
     * Plays a 3D speaker pickup or placement cue at the speaker's exact `(x, y, z)` coordinates.
     */
    fun play3dDeviceCue(x: Float, y: Float, z: Float, isPickup: Boolean) {
        val clip = (if (isPickup) pcmDevicePickup else pcmDevicePlace) ?: return
        bridge?.updateSource(
            EnvironmentSource(
                index = SLOT_SFX_WORLD,
                label = "DeviceCue",
                x = x,
                y = y,
                z = z,
                radiusM = 0.15f,
                gain = 1.25f,
                active = true,
            ).clampedTo(roomDims()),
        )
        synchronized(sfxLock) {
            sfxWorldState.samples = clip
            sfxWorldState.cursor = 0
            sfxWorldState.gain = 1.1f
        }
        tailHoldBlocksRemaining = TAIL_HOLD_BLOCKS
    }

    private fun pushSourceToBridgeLocked(dev: PlacedAudioDevice) {
        val anySolo = devices.any { it.solo }
        val audible = dev.isPlaying && !dev.muted && (!anySolo || dev.solo)
        val clamped = EnvironmentSource(
            index = dev.slotIndex,
            label = dev.displayName,
            x = dev.x,
            y = dev.y,
            z = dev.z,
            radiusM = dev.radiusM,
            gain = if (audible) dev.gain else 0f,
            directivityWeight = dev.directivityWeight,
            directivityPower = 1.5f,
            yawDeg = dev.yawDeg,
            active = true,
        ).clampedTo(roomDims())
        bridge?.updateSource(clamped)
    }

    private fun syncAllSourcesLocked() {
        devices.forEach { pushSourceToBridgeLocked(it) }
    }

    fun updateListenerPose(pose: ListenerPose) {
        bridge?.updateListenerPose(pose.clampedTo(roomDims()))
    }

    suspend fun addDeviceFromFile(
        file: File,
        displayName: String,
        x: Float,
        y: Float,
        z: Float,
        autoPlay: Boolean = false,
    ): Result<PlacedAudioDevice> = addDeviceInternal(
        sourcePath = file.absolutePath,
        deleteSourceAfterDecode = false,
        displayName = displayName,
        x = x,
        y = y,
        z = z,
        autoPlay = autoPlay,
    )

    suspend fun addDeviceAt(
        uri: Uri,
        displayName: String,
        x: Float,
        y: Float,
        z: Float,
        autoPlay: Boolean = false,
    ): Result<PlacedAudioDevice> = withContext(Dispatchers.IO) {
        val tempId = UUID.randomUUID().toString().take(8)
        val srcCopy = File(cacheDir, "env_src_$tempId.tmp")
        val copied = runCatching {
            appContext.contentResolver.openInputStream(uri)?.use { input ->
                srcCopy.outputStream().use { output -> input.copyTo(output) }
            } ?: error("Không mở được tệp âm thanh")
        }
        if (copied.isFailure) {
            runCatching { srcCopy.delete() }
            return@withContext Result.failure(copied.exceptionOrNull() ?: IllegalStateException("Không mở được tệp"))
        }
        addDeviceInternal(
            sourcePath = srcCopy.absolutePath,
            deleteSourceAfterDecode = true,
            displayName = displayName,
            x = x,
            y = y,
            z = z,
            autoPlay = autoPlay,
        )
    }

    private suspend fun addDeviceInternal(
        sourcePath: String,
        deleteSourceAfterDecode: Boolean,
        displayName: String,
        x: Float,
        y: Float,
        z: Float,
        autoPlay: Boolean,
    ): Result<PlacedAudioDevice> = withContext(Dispatchers.IO) {
        runCatching {
            val slotIndex = synchronized(deviceLock) {
                if (devices.size >= MAX_DEVICES) error("Đã đạt tối đa $MAX_DEVICES loa")
                (0 until MAX_DEVICES).first { idx -> devices.none { it.slotIndex == idx } }
            }

            val id = "dev_${UUID.randomUUID().toString().take(8)}"
            val pcmFile = File(cacheDir, "$id.f32")
            try {
                val cmd = "-y -i \"$sourcePath\" -vn -ac 1 -ar $SAMPLE_RATE -f f32le \"${pcmFile.absolutePath}\""
                val session = FFmpegKit.execute(cmd)
                if (!ReturnCode.isSuccess(session.returnCode) || !pcmFile.isFile || pcmFile.length() < 4L) {
                    error("Không giải mã được tệp âm thanh")
                }
            } finally {
                if (deleteSourceAfterDecode) {
                    runCatching { File(sourcePath).delete() }
                }
            }

            val frames = pcmFile.length() / 4L
            val clampedSrc = EnvironmentSource(
                index = slotIndex,
                label = displayName,
                x = x,
                y = y,
                z = z,
                active = true,
            ).clampedTo(roomDims())

            val device = PlacedAudioDevice(
                id = id,
                slotIndex = slotIndex,
                displayName = displayName,
                x = clampedSrc.x,
                y = clampedSrc.y,
                z = clampedSrc.z,
                pcmFile = pcmFile,
                totalFrames = frames,
                isPlaying = autoPlay,
            )

            synchronized(deviceLock) {
                devices.add(device)
                deviceReaders[slotIndex] = RandomAccessFile(pcmFile, "r")
                deviceCursorFrames[slotIndex] = 0L
                _placedDevices.value = devices.toList()
                syncAllSourcesLocked()
            }

            if (autoPlay) {
                globalPlaying.set(true)
                _isPlaying.value = true
                tailHoldBlocksRemaining = TAIL_HOLD_BLOCKS
            }
            device
        }
    }

    fun moveDevice(deviceId: String, newX: Float, newY: Float, newZ: Float): PlacedAudioDevice? {
        return updateDevice(deviceId) { old ->
            val clamped = EnvironmentSource(
                index = old.slotIndex,
                label = old.displayName,
                x = newX,
                y = newY,
                z = newZ,
                active = true,
            ).clampedTo(roomDims())
            old.copy(x = clamped.x, y = clamped.y, z = clamped.z)
        }
    }

    fun toggleDevicePlayback(deviceId: String): PlacedAudioDevice? {
        val updated = updateDevice(deviceId) { it.copy(isPlaying = !it.isPlaying) }
        if (updated != null && updated.isPlaying && !globalPlaying.get()) {
            globalPlaying.set(true)
            _isPlaying.value = true
        }
        tailHoldBlocksRemaining = TAIL_HOLD_BLOCKS
        return updated
    }

    fun seekDeviceBySeconds(deviceId: String, deltaSeconds: Float): Pair<Float, Float>? {
        return synchronized(deviceLock) {
            val dev = devices.firstOrNull { it.id == deviceId } ?: return null
            if (dev.totalFrames <= 0L) return 0f to 0f
            val deltaFrames = (deltaSeconds * SAMPLE_RATE.toFloat()).toLong()
            val nextFrame = (deviceCursorFrames[dev.slotIndex] + deltaFrames).coerceIn(0L, dev.totalFrames - 1L)
            deviceCursorFrames[dev.slotIndex] = nextFrame
            runCatching { deviceReaders[dev.slotIndex]?.seek(nextFrame * 4L) }
            (nextFrame.toFloat() / SAMPLE_RATE.toFloat()) to dev.durationSeconds
        }
    }

    fun getDeviceTimeSeconds(deviceId: String): Pair<Float, Float>? {
        return synchronized(deviceLock) {
            val dev = devices.firstOrNull { it.id == deviceId } ?: return null
            val posSec = deviceCursorFrames[dev.slotIndex].toFloat() / SAMPLE_RATE.toFloat()
            posSec to dev.durationSeconds
        }
    }

    fun toggleDeviceLoop(deviceId: String): PlacedAudioDevice? =
        updateDevice(deviceId) { it.copy(looping = !it.looping) }

    fun adjustDeviceGain(deviceId: String, delta: Float): PlacedAudioDevice? =
        updateDevice(deviceId) { it.copy(gain = (it.gain + delta).coerceIn(0.0f, 1.5f)) }

    fun toggleDeviceMute(deviceId: String): PlacedAudioDevice? =
        updateDevice(deviceId) { it.copy(muted = !it.muted) }

    fun toggleDeviceSolo(deviceId: String): PlacedAudioDevice? =
        updateDevice(deviceId) { it.copy(solo = !it.solo) }

    fun adjustDeviceRadius(deviceId: String, deltaMeters: Float): PlacedAudioDevice? =
        updateDevice(deviceId) { it.copy(radiusM = (it.radiusM + deltaMeters).coerceIn(0.05f, 1.5f)) }

    fun adjustDeviceDirectivity(deviceId: String, delta: Float): PlacedAudioDevice? =
        updateDevice(deviceId) { it.copy(directivityWeight = (it.directivityWeight + delta).coerceIn(0.0f, 1.0f)) }

    fun rotateDeviceYaw(deviceId: String, deltaDeg: Float): PlacedAudioDevice? =
        updateDevice(deviceId) {
            val nextYaw = ((it.yawDeg + deltaDeg) + 540f) % 360f - 180f
            it.copy(yawDeg = nextYaw)
        }

    fun removeDevice(deviceId: String): PlacedAudioDevice? {
        return synchronized(deviceLock) {
            val idx = devices.indexOfFirst { it.id == deviceId }
            if (idx < 0) return null
            val removed = devices.removeAt(idx)
            runCatching { deviceReaders[removed.slotIndex]?.close() }
            deviceReaders[removed.slotIndex] = null
            deviceCursorFrames[removed.slotIndex] = 0L
            runCatching { removed.pcmFile.delete() }
            bridge?.updateSource(
                EnvironmentSource(
                    index = removed.slotIndex,
                    label = "Loa ${removed.slotIndex + 1}",
                    x = 0f,
                    y = 0f,
                    z = 1.4f,
                    gain = 0f,
                    active = false,
                ),
            )
            _placedDevices.value = devices.toList()
            syncAllSourcesLocked()
            if (devices.isEmpty()) {
                globalPlaying.set(false)
                _isPlaying.value = false
            }
            removed
        }
    }

    private fun updateDevice(
        deviceId: String,
        transform: (PlacedAudioDevice) -> PlacedAudioDevice,
    ): PlacedAudioDevice? {
        return synchronized(deviceLock) {
            val idx = devices.indexOfFirst { it.id == deviceId }
            if (idx < 0) return null
            val next = transform(devices[idx])
            devices[idx] = next
            _placedDevices.value = devices.toList()
            syncAllSourcesLocked()
            next
        }
    }

    fun findNearestDevice(x: Float, y: Float, z: Float, maxRadiusM: Float = 0.85f): PlacedAudioDevice? {
        return synchronized(deviceLock) {
            devices
                .map { dev ->
                    val dx = dev.x - x
                    val dy = dev.y - y
                    val dz = dev.z - z
                    dev to kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
                }
                .filter { it.second <= maxRadiusM }
                .minByOrNull { it.second }
                ?.first
        }
    }

    fun toggleAllPlayback(): Boolean {
        val next = !globalPlaying.get()
        if (next) {
            synchronized(deviceLock) {
                if (devices.isNotEmpty() && devices.none { it.isPlaying }) {
                    for (i in devices.indices) {
                        devices[i] = devices[i].copy(isPlaying = true)
                    }
                    _placedDevices.value = devices.toList()
                    syncAllSourcesLocked()
                }
            }
            globalPlaying.set(true)
            _isPlaying.value = true
            tailHoldBlocksRemaining = TAIL_HOLD_BLOCKS
        } else {
            globalPlaying.set(false)
            _isPlaying.value = false
            tailHoldBlocksRemaining = TAIL_HOLD_BLOCKS
        }
        return globalPlaying.get()
    }

    fun pauseAll() {
        globalPlaying.set(false)
        _isPlaying.value = false
    }

    fun readDeviceTelemetry(deviceId: String): SourceAcousticTelemetry? {
        val slot = synchronized(deviceLock) { devices.firstOrNull { it.id == deviceId }?.slotIndex } ?: return null
        return bridge?.readSourceTelemetry(slot)
    }

    fun readAverageRt60Seconds(): Float? {
        val b = bridge ?: return null
        val activeSlot = synchronized(deviceLock) { devices.firstOrNull()?.slotIndex } ?: SLOT_SFX_FOOTSTEP
        return b.readSourceTelemetry(activeSlot)?.averageRt60Seconds?.takeIf { it > 0.01f }
    }

    private fun startAudioEngine() {
        if (released.get() || bridge == null || playbackJob?.isActive == true) return
        playbackJob = scope.launch {
            runPlaybackLoop()
        }
    }

    private fun fillOneShotIntoPlanar(state: OneShotPcmState, planar: FloatArray, slotIndex: Int): Boolean {
        val buf = state.samples ?: return false
        if (state.cursor >= buf.size) {
            state.samples = null
            return false
        }
        val baseOffset = slotIndex * BLOCK_FRAMES
        val count = minOf(BLOCK_FRAMES, buf.size - state.cursor)
        val g = state.gain
        for (i in 0 until count) {
            planar[baseOffset + i] = buf[state.cursor + i] * g
        }
        state.cursor += count
        if (state.cursor >= buf.size) {
            state.samples = null
        }
        return true
    }

    private fun runPlaybackLoop() {
        val b = bridge ?: return
        val minBufBytes = AudioTrack.getMinBufferSize(
            SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_STEREO,
            AudioFormat.ENCODING_PCM_FLOAT,
        ).coerceAtLeast(BLOCK_FRAMES * 2 * 4 * 2)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                    .build(),
            )
            .setBufferSizeInBytes(minBufBytes)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        val planarIn = FloatArray(TOTAL_BRIDGE_SOURCES * BLOCK_FRAMES)
        val stereoOut = FloatArray(BLOCK_FRAMES * 2)
        val rawBytes = ByteArray(BLOCK_FRAMES * 4)
        val byteBuf = ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN)

        try {
            track.play()
            while (scope.isActive && !released.get()) {
                val musicActive = globalPlaying.get()
                val sfxActive = synchronized(sfxLock) { sfxFootstepState.isActive || sfxWorldState.isActive }
                if (!musicActive && !sfxActive && tailHoldBlocksRemaining <= 0) {
                    Thread.sleep(15)
                    continue
                }

                java.util.Arrays.fill(planarIn, 0f)

                if (musicActive) {
                    synchronized(deviceLock) {
                        val anySolo = devices.any { it.solo }
                        for (dev in devices) {
                            if (!dev.isPlaying || dev.muted || (anySolo && !dev.solo)) continue
                            val slot = dev.slotIndex
                            val reader = deviceReaders[slot] ?: continue
                            if (dev.totalFrames <= 0L) continue

                            var written = 0
                            val baseOffset = slot * BLOCK_FRAMES
                            while (written < BLOCK_FRAMES) {
                                val remainInFile = (dev.totalFrames - deviceCursorFrames[slot]).toInt()
                                if (remainInFile <= 0) {
                                    if (dev.looping) {
                                        deviceCursorFrames[slot] = 0L
                                        reader.seek(0L)
                                        continue
                                    } else {
                                        break
                                    }
                                }
                                val toRead = minOf(BLOCK_FRAMES - written, remainInFile)
                                val readBytes = reader.read(rawBytes, 0, toRead * 4)
                                if (readBytes <= 0) {
                                    if (dev.looping) {
                                        deviceCursorFrames[slot] = 0L
                                        reader.seek(0L)
                                    }
                                    break
                                }
                                val readFrames = readBytes / 4
                                byteBuf.position(0)
                                for (i in 0 until readFrames) {
                                    planarIn[baseOffset + written + i] = byteBuf.float
                                }
                                deviceCursorFrames[slot] += readFrames.toLong()
                                written += readFrames
                            }
                        }
                    }
                    tailHoldBlocksRemaining = TAIL_HOLD_BLOCKS
                }

                // Mix 3D spatial footsteps (slot 6) & 3D wall/world impacts (slot 7) into the exact same Steam Audio room!
                synchronized(sfxLock) {
                    val fActive = fillOneShotIntoPlanar(sfxFootstepState, planarIn, SLOT_SFX_FOOTSTEP)
                    val wActive = fillOneShotIntoPlanar(sfxWorldState, planarIn, SLOT_SFX_WORLD)
                    if (fActive || wActive) {
                        tailHoldBlocksRemaining = TAIL_HOLD_BLOCKS
                    }
                }

                if (!musicActive && tailHoldBlocksRemaining > 0) {
                    tailHoldBlocksRemaining -= 1
                }

                if (b.processMultiSourcePlanar(planarIn, TOTAL_BRIDGE_SOURCES, stereoOut, BLOCK_FRAMES)) {
                    track.write(stereoOut, 0, stereoOut.size, AudioTrack.WRITE_BLOCKING)
                }
            }
        } catch (_: Throwable) {
            // AudioTrack / thread interrupted during release.
        } finally {
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.release() }
        }
    }

    suspend fun release() {
        if (!released.compareAndSet(false, true)) return
        globalPlaying.set(false)
        _isPlaying.value = false
        tailHoldBlocksRemaining = 0
        playbackJob?.cancelAndJoin()
        synchronized(deviceLock) {
            for (i in 0 until MAX_DEVICES) {
                runCatching { deviceReaders[i]?.close() }
                deviceReaders[i] = null
            }
            devices.clear()
            _placedDevices.value = emptyList()
        }
        bridge?.close()
        scope.cancel()
        runCatching { cacheDir.deleteRecursively() }
    }
}
