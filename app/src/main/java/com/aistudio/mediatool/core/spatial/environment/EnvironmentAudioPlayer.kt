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
 * Real-time multi-device 3D environment audio player backed by [SteamAudioEnvironmentBridge].
 * Supports placing, moving, deleting, seeking, and individually controlling up to 6 audio devices
 * inside a physical (X, Y, Z) room while the listener walks freely in 6DoF.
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

    companion object {
        const val MAX_DEVICES = 6
        const val SAMPLE_RATE = 48000
        private const val FRAME_SIZE = 512
        private const val BLOCK_FRAMES = 1024
    }

    private val appContext = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val released = AtomicBoolean(false)
    private val globalPlaying = AtomicBoolean(false)
    private val deviceLock = Any()

    private val cacheDir = File(appContext.cacheDir, "env_audio_${UUID.randomUUID().toString().take(8)}").apply {
        mkdirs()
    }

    private val bridge: SteamAudioEnvironmentBridge? = SteamAudioEnvironmentBridge.create(
        sampleRate = SAMPLE_RATE,
        frameSize = FRAME_SIZE,
        maxSources = MAX_DEVICES,
        maxOrder = 1,
        maxDurationSec = 2.0f,
    )

    private var roomPreset: SavedEnvironmentPreset = initialPreset.normalized()
    private val devices = mutableListOf<PlacedAudioDevice>()
    private val deviceReaders = arrayOfNulls<RandomAccessFile>(MAX_DEVICES)
    private val deviceCursorFrames = LongArray(MAX_DEVICES)

    private val _placedDevices = MutableStateFlow<List<PlacedAudioDevice>>(emptyList())
    val placedDevices: StateFlow<List<PlacedAudioDevice>> = _placedDevices.asStateFlow()

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private var playbackJob: Job? = null

    init {
        bridge?.let { b ->
            val cfg = roomPreset.toEnvironmentConfig()
            b.applyConfig(cfg, runSync = true)
            for (i in 0 until MAX_DEVICES) {
                b.updateSource(
                    EnvironmentSource(
                        index = i,
                        label = "Loa ${i + 1}",
                        x = 0f,
                        y = 0f,
                        z = 1.4f,
                        active = false,
                    ),
                )
            }
        }
    }

    val isNativeReady: Boolean
        get() = bridge?.isOpen == true

    private fun roomDims(): RoomDimensions =
        RoomDimensions(roomPreset.widthX, roomPreset.lengthY, roomPreset.heightZ)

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

    suspend fun addDeviceAt(
        uri: Uri,
        displayName: String,
        x: Float,
        y: Float,
        z: Float,
    ): Result<PlacedAudioDevice> = withContext(Dispatchers.IO) {
        runCatching {
            val slotIndex = synchronized(deviceLock) {
                if (devices.size >= MAX_DEVICES) error("Đã đạt tối đa $MAX_DEVICES loa")
                (0 until MAX_DEVICES).first { idx -> devices.none { it.slotIndex == idx } }
            }

            val id = "dev_${UUID.randomUUID().toString().take(8)}"
            val srcCopy = File(cacheDir, "env_src_$id.tmp")
            appContext.contentResolver.openInputStream(uri)?.use { input ->
                srcCopy.outputStream().use { output -> input.copyTo(output) }
            } ?: error("Không mở được tệp âm thanh")
            val pcmFile = File(cacheDir, "$id.f32")
            try {
                val cmd = "-y -i \"${srcCopy.absolutePath}\" -vn -ac 1 -ar $SAMPLE_RATE -f f32le \"${pcmFile.absolutePath}\""
                val session = FFmpegKit.execute(cmd)
                if (!ReturnCode.isSuccess(session.returnCode) || !pcmFile.isFile || pcmFile.length() < 4L) {
                    error("Không giải mã được tệp âm thanh")
                }
            } finally {
                runCatching { srcCopy.delete() }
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
            )

            synchronized(deviceLock) {
                devices.add(device)
                deviceReaders[slotIndex] = RandomAccessFile(pcmFile, "r")
                deviceCursorFrames[slotIndex] = 0L
                _placedDevices.value = devices.toList()
                syncAllSourcesLocked()
            }

            ensurePlaybackRunning()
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
            ensurePlaybackRunning()
        }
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
            ensurePlaybackRunning()
        } else {
            globalPlaying.set(false)
            _isPlaying.value = false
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
        val activeSlot = synchronized(deviceLock) { devices.firstOrNull()?.slotIndex } ?: 0
        return b.readSourceTelemetry(activeSlot)?.averageRt60Seconds?.takeIf { it > 0.01f }
    }

    private fun ensurePlaybackRunning() {
        if (released.get() || bridge == null) return
        val hasDevices = synchronized(deviceLock) { devices.isNotEmpty() }
        if (!hasDevices) return
        globalPlaying.set(true)
        _isPlaying.value = true
        if (playbackJob?.isActive == true) return

        playbackJob = scope.launch {
            runPlaybackLoop()
        }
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

        val planarIn = FloatArray(MAX_DEVICES * BLOCK_FRAMES)
        val stereoOut = FloatArray(BLOCK_FRAMES * 2)
        val rawBytes = ByteArray(BLOCK_FRAMES * 4)
        val byteBuf = ByteBuffer.wrap(rawBytes).order(ByteOrder.LITTLE_ENDIAN)

        try {
            track.play()
            while (scope.isActive && !released.get()) {
                if (!globalPlaying.get()) {
                    Thread.sleep(25)
                    continue
                }

                java.util.Arrays.fill(planarIn, 0f)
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

                if (b.processMultiSourcePlanar(planarIn, MAX_DEVICES, stereoOut, BLOCK_FRAMES)) {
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
