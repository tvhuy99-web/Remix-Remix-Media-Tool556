package com.aistudio.mediatool.core.spatial

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import com.aistudio.mediatool.core.media.MediaProcessingForegroundController
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Sample-accurate multi-stem real-time 3D player.
 * Decodes 2 or 4 stems to cached 48 kHz stereo float32 PCM and feeds lockstep 512-frame blocks
 * into MultiSpatialSessionHandle -> AudioTrack (0 ms inter-stem drift).
 */
class MultiLayerAudioPlayer(
    private val context: Context,
    initialConfig: SoundstageConfig = SoundstageConfig(),
) {
    data class LoadedStemTrack(
        val layer: SoundstageLayer,
        val sourceFile: File,
        val pcmFile: File,
    )

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val desiredConfig = AtomicReference(initialConfig.normalized())
    @Volatile private var desiredYawDeg = 0f
    @Volatile private var desiredPitchDeg = 0f
    private val playing = AtomicBoolean(false)
    private val seekTargetFrame = AtomicLong(-1L)

    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _positionMs = MutableStateFlow(0L)
    val positionMs: StateFlow<Long> = _positionMs.asStateFlow()

    private val _durationMs = MutableStateFlow(0L)
    val durationMs: StateFlow<Long> = _durationMs.asStateFlow()

    private var loadedTracks: List<LoadedStemTrack> = emptyList()
    private var totalFrames: Long = 0L
    private var playbackJob: Job? = null
    private var cacheDir: File? = null

    fun currentTracks(): List<LoadedStemTrack> = loadedTracks

    fun updateConfig(config: SoundstageConfig) {
        desiredConfig.set(config.normalized())
    }

    fun updateListenerOrientation(yawDeg: Float, pitchDeg: Float) {
        desiredYawDeg = yawDeg
        desiredPitchDeg = pitchDeg
    }

    suspend fun loadStems(stems: List<Pair<SoundstageLayer, File>>): Boolean = withContext(Dispatchers.IO) {
        stopPlayback()
        cleanupCache()
        if (stems.isEmpty()) return@withContext false

        val decodeTaskId = "soundstage_decode_${System.currentTimeMillis()}"
        MediaProcessingForegroundController.acquire(context, decodeTaskId, "Đang nạp lớp âm thanh 3D")
        try {
            val workDir = File(context.cacheDir, "soundstage_multilayer_${System.currentTimeMillis()}")
                .apply { mkdirs() }
            cacheDir = workDir

            val decoded = mutableListOf<LoadedStemTrack>()
            var minFrames = Long.MAX_VALUE
            for ((index, pair) in stems.withIndex()) {
                val (layer, source) = pair
                if (!source.isFile || source.length() <= 0L) return@withContext false
                val pcm = File(workDir, "stem_${index}_${layer.name.lowercase()}.f32")
                val cmd = "-y -i \"${source.absolutePath}\" -vn -ac 2 -ar $SAMPLE_RATE -c:a pcm_f32le -f f32le \"${pcm.absolutePath}\""
                val session = FFmpegKit.execute(cmd)
                if (!ReturnCode.isSuccess(session.returnCode) || !pcm.isFile || pcm.length() < BYTES_PER_FRAME) {
                    cleanupCache()
                    return@withContext false
                }
                val frames = pcm.length() / BYTES_PER_FRAME
                if (frames < minFrames) minFrames = frames
                decoded += LoadedStemTrack(layer = layer, sourceFile = source, pcmFile = pcm)
            }

            if (minFrames <= 0L || minFrames == Long.MAX_VALUE) {
                cleanupCache()
                return@withContext false
            }

            loadedTracks = decoded
            totalFrames = minFrames
            _positionMs.value = 0L
            _durationMs.value = minFrames * 1_000L / SAMPLE_RATE
            true
        } finally {
            MediaProcessingForegroundController.release(context, decodeTaskId, "decode_finished")
        }
    }

    fun play() {
        if (loadedTracks.isEmpty() || playing.get()) return
        playing.set(true)
        _isPlaying.value = true
        if (playbackJob?.isActive != true) {
            startPlaybackLoop()
        }
    }

    fun pause() {
        playing.set(false)
        _isPlaying.value = false
    }

    fun seekTo(ms: Long) {
        if (totalFrames <= 0L) return
        val clampedMs = ms.coerceIn(0L, _durationMs.value)
        val frame = (clampedMs * SAMPLE_RATE / 1_000L).coerceIn(0L, totalFrames - 1L)
        seekTargetFrame.set(frame)
        _positionMs.value = clampedMs
    }

    fun release() {
        stopPlayback()
        cleanupCache()
        scope.cancel()
    }

    private fun stopPlayback() {
        playing.set(false)
        _isPlaying.value = false
        playbackJob?.cancel()
        playbackJob = null
    }

    private fun cleanupCache() {
        loadedTracks = emptyList()
        totalFrames = 0L
        _positionMs.value = 0L
        _durationMs.value = 0L
        cacheDir?.deleteRecursively()
        cacheDir = null
    }

    private fun startPlaybackLoop() {
        val tracks = loadedTracks
        if (tracks.isEmpty()) return

        playbackJob = scope.launch {
            val numObjects = tracks.size
            val minBuf = AudioTrack.getMinBufferSize(
                SAMPLE_RATE,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_FLOAT,
            ).coerceAtLeast(BLOCK_FRAMES * BYTES_PER_FRAME * 4)

            val audioTrack = AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(SAMPLE_RATE)
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build(),
                )
                .setBufferSizeInBytes(minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()

            var appliedConfig = desiredConfig.get()
            var appliedYaw = 0f
            var appliedPitch = 0f
            var activeSofa = appliedConfig.customSofaPath
            var activeEqPreset = appliedConfig.headphoneEqPreset
            var activeEqPath = appliedConfig.customEqPath
            var activeBassBoostDb = appliedConfig.bassBoostDb
            var activeTrebleBoostDb = appliedConfig.trebleBoostDb
            var activeSpeed = appliedConfig.playbackSpeed
            var activePitch = appliedConfig.pitchSemitones

            fun applyAudioTrackPlaybackParams(cfg: SoundstageConfig) {
                runCatching {
                    val params = audioTrack.playbackParams
                    params.speed = cfg.playbackSpeed
                    params.pitch = cfg.pitchFactor()
                    audioTrack.playbackParams = params
                }
            }

            var nativeSession = RealtimeSpatialBridge.createMultiSession(
                sampleRate = SAMPLE_RATE,
                numObjects = numObjects,
                frameSize = BLOCK_FRAMES,
                sofaPath = activeSofa,
            )

            fun pushAllParams(cfg: SoundstageConfig) {
                nativeSession.updateGlobal(cfg)
                tracks.forEachIndexed { idx, track ->
                    nativeSession.updateObject(idx, cfg.poseFor(track.layer))
                }
                nativeSession.setHeadphoneEq(HeadphoneEqParser.resolveWithTone(cfg.headphoneEqPreset, cfg.customEqPath, cfg.bassBoostDb, cfg.trebleBoostDb))
                applyAudioTrackPlaybackParams(cfg)
            }
            pushAllParams(appliedConfig)

            val files = tracks.map { RandomAccessFile(it.pcmFile, "r") }
            val rawBytes = ByteArray(BLOCK_FRAMES * BYTES_PER_FRAME)
            val flatInputs = FloatArray(numObjects * BLOCK_FRAMES * 2)
            val mixedOutput = FloatArray(BLOCK_FRAMES * 2)
            var currentFrame = (_positionMs.value * SAMPLE_RATE / 1_000L).coerceIn(0L, totalFrames)

            try {
                audioTrack.play()
                while (isActive) {
                    if (!playing.get()) {
                        if (audioTrack.playState == AudioTrack.PLAYSTATE_PLAYING) {
                            audioTrack.pause()
                        }
                        Thread.sleep(30L)
                        continue
                    } else if (audioTrack.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        audioTrack.play()
                    }

                    val pendingSeek = seekTargetFrame.getAndSet(-1L)
                    if (pendingSeek >= 0L) {
                        currentFrame = pendingSeek.coerceIn(0L, totalFrames)
                        audioTrack.pause()
                        audioTrack.flush()
                        nativeSession.reset()
                        if (playing.get()) audioTrack.play()
                    }

                    if (currentFrame >= totalFrames) {
                        currentFrame = 0L
                        _positionMs.value = 0L
                        playing.set(false)
                        _isPlaying.value = false
                        nativeSession.reset()
                        continue
                    }

                    val curYaw = desiredYawDeg
                    val curPitch = desiredPitchDeg
                    if (kotlin.math.abs(curYaw - appliedYaw) > 0.25f || kotlin.math.abs(curPitch - appliedPitch) > 0.25f) {
                        nativeSession.updateListenerOrientation(curYaw, curPitch)
                        appliedYaw = curYaw
                        appliedPitch = curPitch
                    }
                    val target = desiredConfig.get()
                    if (target != appliedConfig) {
                        if (target.customSofaPath != activeSofa) {
                            nativeSession.close()
                            activeSofa = target.customSofaPath
                            nativeSession = RealtimeSpatialBridge.createMultiSession(
                                sampleRate = SAMPLE_RATE,
                                numObjects = numObjects,
                                frameSize = BLOCK_FRAMES,
                                sofaPath = activeSofa,
                            )
                            pushAllParams(target)
                            activeEqPreset = target.headphoneEqPreset
                            activeEqPath = target.customEqPath
                        } else {
                            nativeSession.updateGlobal(target)
                            tracks.forEachIndexed { idx, track ->
                                nativeSession.updateObject(idx, target.poseFor(track.layer))
                            }
                            if (target.headphoneEqPreset != activeEqPreset ||
                                target.customEqPath != activeEqPath ||
                                kotlin.math.abs(target.bassBoostDb - activeBassBoostDb) > 0.05f ||
                                kotlin.math.abs(target.trebleBoostDb - activeTrebleBoostDb) > 0.05f
                            ) {
                                nativeSession.setHeadphoneEq(HeadphoneEqParser.resolveWithTone(target.headphoneEqPreset, target.customEqPath, target.bassBoostDb, target.trebleBoostDb))
                                activeEqPreset = target.headphoneEqPreset
                                activeEqPath = target.customEqPath
                                activeBassBoostDb = target.bassBoostDb
                                activeTrebleBoostDb = target.trebleBoostDb
                            }
                            if (kotlin.math.abs(target.playbackSpeed - activeSpeed) > 0.005f ||
                                kotlin.math.abs(target.pitchSemitones - activePitch) > 0.05f
                            ) {
                                applyAudioTrackPlaybackParams(target)
                                activeSpeed = target.playbackSpeed
                                activePitch = target.pitchSemitones
                            }
                        }
                        appliedConfig = target
                    }

                    val framesToRead = minOf(BLOCK_FRAMES.toLong(), totalFrames - currentFrame).toInt()
                    val bytesToRead = framesToRead * BYTES_PER_FRAME
                    Arrays.fill(flatInputs, 0f)

                    for (obj in 0 until numObjects) {
                        val raf = files[obj]
                        raf.seek(currentFrame * BYTES_PER_FRAME)
                        raf.readFully(rawBytes, 0, bytesToRead)
                        val fb = ByteBuffer.wrap(rawBytes, 0, bytesToRead)
                            .order(ByteOrder.LITTLE_ENDIAN)
                            .asFloatBuffer()
                        fb.get(flatInputs, obj * BLOCK_FRAMES * 2, framesToRead * 2)
                    }

                    nativeSession.processMultiInterleaved(flatInputs, mixedOutput, BLOCK_FRAMES)
                    audioTrack.write(mixedOutput, 0, framesToRead * 2, AudioTrack.WRITE_BLOCKING)

                    currentFrame += framesToRead
                    _positionMs.value = currentFrame * 1_000L / SAMPLE_RATE
                }
            } finally {
                files.forEach { runCatching { it.close() } }
                runCatching { nativeSession.close() }
                runCatching {
                    audioTrack.stop()
                    audioTrack.release()
                }
            }
        }
    }

    private companion object {
        const val SAMPLE_RATE = 48_000
        const val BLOCK_FRAMES = RealtimeSpatialBridge.DEFAULT_FRAME_SIZE
        const val BYTES_PER_FRAME = 2 * Float.SIZE_BYTES
    }
}
