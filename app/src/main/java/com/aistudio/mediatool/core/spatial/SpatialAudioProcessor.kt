package com.aistudio.mediatool.core.spatial

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.aistudio.mediatool.core.diagnostics.DiagnosticLogger
import java.nio.ByteBuffer
import java.util.Arrays
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Media3 ExoPlayer real-time AudioProcessor backed by OpenAL Soft (HRTF + EFX EAX Reverb +
 * phase-aligned LR4 bass management + optional True-Stereo BRIR convolution + AutoEQ Parametric EQ).
 */
@OptIn(UnstableApi::class)
class SpatialAudioProcessor(
    context: Context,
    initialConfig: SoundstageConfig = SoundstageConfig(),
    private val onInitError: ((String) -> Unit)? = null,
) : BaseAudioProcessor() {

    private val appContext = context.applicationContext
    private val desiredConfig = AtomicReference(initialConfig.normalized())
    @Volatile private var desiredYawDeg = 0f
    @Volatile private var desiredPitchDeg = 0f
    private var appliedYawDeg = 0f
    private var appliedPitchDeg = 0f
    private data class ResolvedAssets(
        val configKey: String,
        val brirPath: String?,
        val eqProfile: HeadphoneEqProfile,
    )

    private val resolveExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "spatial-asset-resolver").apply { isDaemon = true }
    }
    private val resolvedAssets = AtomicReference<ResolvedAssets?>(null)

    private var appliedConfig: SoundstageConfig = initialConfig.normalized()
    private var activeSampleRate: Int = 0
    private var activeSofaPath: String? = null
    private var activeBrirPath: String? = null
    private var activeEqPreset: HeadphoneEqPreset = HeadphoneEqPreset.OFF
    private var activeEqPath: String? = null
    private var activeBassBoostDb: Float = 0f
    private var activeTrebleBoostDb: Float = 0f
    private var failedSessionKey: String? = null
    private var session: RealtimeSpatialSessionHandle? = null

    private val blockFrames = RealtimeSpatialBridge.DEFAULT_FRAME_SIZE
    private var pendingInput = FloatArray(blockFrames * 2)
    private var bufferedChannels = 2
    private val blockOutput = FloatArray(blockFrames * 2)
    private var pendingFrames = 0
    private var isPcmFloat = false

    init {
        scheduleResolveAssets(initialConfig.normalized())
    }

    fun updateConfig(config: SoundstageConfig) {
        val norm = config.normalized()
        desiredConfig.set(norm)
        scheduleResolveAssets(norm)
    }

    private fun assetKeyFor(cfg: SoundstageConfig): String =
        "${cfg.mode.name}|${cfg.selectedBrirRoomId}|${cfg.brirPreset.name}|${cfg.customBrirPath}|" +
            "${cfg.headphoneEqPreset.name}|${cfg.customEqPath}|${cfg.bassBoostDb}|${cfg.trebleBoostDb}"

    private fun scheduleResolveAssets(cfg: SoundstageConfig) {
        val key = assetKeyFor(cfg)
        if (resolvedAssets.get()?.configKey == key) return
        resolveExecutor.execute {
            runCatching {
                val brir = BrirAssetStore.resolveBrirPath(appContext, cfg)
                val eq = HeadphoneEqParser.resolveWithTone(
                    cfg.headphoneEqPreset,
                    cfg.customEqPath,
                    cfg.bassBoostDb,
                    cfg.trebleBoostDb,
                )
                resolvedAssets.set(ResolvedAssets(key, brir, eq))
            }
        }
    }

    private fun getOrResolveAssets(cfg: SoundstageConfig): ResolvedAssets {
        val key = assetKeyFor(cfg)
        val cached = resolvedAssets.get()
        if (cached != null && cached.configKey == key) return cached
        // If background resolver is still working on a brand-new key, keep previous resolved assets
        // when available to avoid blocking the ExoPlayer audio thread; resolve synchronously only on cold start.
        if (cached != null) {
            scheduleResolveAssets(cfg)
            return cached
        }
        val brir = BrirAssetStore.resolveBrirPath(appContext, cfg)
        val eq = HeadphoneEqParser.resolveWithTone(
            cfg.headphoneEqPreset,
            cfg.customEqPath,
            cfg.bassBoostDb,
            cfg.trebleBoostDb,
        )
        return ResolvedAssets(key, brir, eq).also { resolvedAssets.set(it) }
    }

    fun updateListenerOrientation(yawDeg: Float, pitchDeg: Float) {
        desiredYawDeg = yawDeg
        desiredPitchDeg = pitchDeg
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val supportedEncoding = inputAudioFormat.encoding == C.ENCODING_PCM_16BIT ||
            inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        val ch = inputAudioFormat.channelCount
        if (!supportedEncoding || (ch != 1 && ch != 2 && ch != 6 && ch != 8) || inputAudioFormat.sampleRate <= 0) {
            return AudioProcessor.AudioFormat.NOT_SET
        }
        isPcmFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        bufferedChannels = if (ch == 1) 2 else ch
        if (pendingInput.size != blockFrames * bufferedChannels) {
            pendingInput = FloatArray(blockFrames * bufferedChannels)
        }
        return AudioProcessor.AudioFormat(
            inputAudioFormat.sampleRate,
            2,
            inputAudioFormat.encoding,
        )
    }

    override fun onFlush() {
        pendingFrames = 0
        ensureSession()
        session?.reset()
    }

    override fun onReset() {
        pendingFrames = 0
        releaseSession()
    }

    override fun onQueueEndOfStream() {
        if (pendingFrames <= 0) return
        ensureSession()
        syncParamsIfNeeded()
        val remainingFrames = pendingFrames
        Arrays.fill(pendingInput, remainingFrames * bufferedChannels, blockFrames * bufferedChannels, 0f)
        val active = session
        if (active != null) {
            active.processInterleaved(pendingInput, blockOutput, blockFrames, bufferedChannels)
        } else if (bufferedChannels == 2) {
            pendingInput.copyInto(blockOutput, 0, 0, remainingFrames * 2)
        } else {
            for (i in 0 until remainingFrames) {
                blockOutput[i * 2] = pendingInput[i * bufferedChannels]
                blockOutput[i * 2 + 1] = pendingInput[i * bufferedChannels + 1]
            }
        }
        pendingFrames = 0
        val bytesPerSample = if (isPcmFloat) Float.SIZE_BYTES else Short.SIZE_BYTES
        val outBuffer = replaceOutputBuffer(remainingFrames * 2 * bytesPerSample)
        writeFramesToBuffer(blockOutput, remainingFrames, outBuffer)
        outBuffer.flip()
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        val inChannels = inputAudioFormat.channelCount
        val bytesPerSample = if (isPcmFloat) Float.SIZE_BYTES else Short.SIZE_BYTES
        val incomingFrames = remaining / (inChannels * bytesPerSample)
        if (incomingFrames <= 0) return

        ensureSession()
        syncParamsIfNeeded()

        val totalFramesAvailable = pendingFrames + incomingFrames
        val completeBlocks = totalFramesAvailable / blockFrames
        val outBuffer = if (completeBlocks > 0) {
            replaceOutputBuffer(completeBlocks * blockFrames * 2 * bytesPerSample)
        } else {
            null
        }

        var framesLeft = incomingFrames
        while (framesLeft > 0) {
            val spaceInBlock = blockFrames - pendingFrames
            val take = min(spaceInBlock, framesLeft)
            var dst = pendingFrames * bufferedChannels
            if (isPcmFloat) {
                if (inChannels == 1) {
                    for (i in 0 until take) {
                        val s = inputBuffer.float
                        pendingInput[dst++] = s
                        pendingInput[dst++] = s
                    }
                } else {
                    val countFloats = take * inChannels
                    for (i in 0 until countFloats) {
                        pendingInput[dst++] = inputBuffer.float
                    }
                }
            } else {
                if (inChannels == 1) {
                    for (i in 0 until take) {
                        val s = inputBuffer.short / 32768f
                        pendingInput[dst++] = s
                        pendingInput[dst++] = s
                    }
                } else {
                    val countShorts = take * inChannels
                    for (i in 0 until countShorts) {
                        pendingInput[dst++] = inputBuffer.short / 32768f
                    }
                }
            }
            pendingFrames += take
            framesLeft -= take

            if (pendingFrames == blockFrames) {
                val active = session
                if (active != null) {
                    active.processInterleaved(pendingInput, blockOutput, blockFrames, bufferedChannels)
                } else if (bufferedChannels == 2) {
                    pendingInput.copyInto(blockOutput, 0, 0, blockFrames * 2)
                } else {
                    for (i in 0 until blockFrames) {
                        blockOutput[i * 2] = pendingInput[i * bufferedChannels]
                        blockOutput[i * 2 + 1] = pendingInput[i * bufferedChannels + 1]
                    }
                }
                if (outBuffer != null) {
                    writeFramesToBuffer(blockOutput, blockFrames, outBuffer)
                }
                pendingFrames = 0
            }
        }

        outBuffer?.flip()
    }

    private fun writeFramesToBuffer(samples: FloatArray, frameCount: Int, outBuffer: ByteBuffer) {
        val sampleCount = frameCount * 2
        if (isPcmFloat) {
            for (i in 0 until sampleCount) {
                outBuffer.putFloat(samples[i])
            }
        } else {
            for (i in 0 until sampleCount) {
                val sample = (samples[i].coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
                outBuffer.putShort(sample)
            }
        }
    }

    private fun ensureSession() {
        val sampleRate = inputAudioFormat.sampleRate
        if (sampleRate <= 0) return
        val target = desiredConfig.get()
        val assets = getOrResolveAssets(target)
        val resolvedBrir = assets.brirPath
        if (session != null &&
            activeSampleRate == sampleRate &&
            activeSofaPath == target.customSofaPath &&
            activeBrirPath == resolvedBrir
        ) {
            return
        }
        val attemptKey = "$sampleRate|${target.customSofaPath}|$resolvedBrir"
        if (session == null && failedSessionKey == attemptKey) {
            return
        }
        releaseSession()
        runCatching {
            val created = RealtimeSpatialBridge.createSession(
                sampleRate = sampleRate,
                frameSize = blockFrames,
                sofaPath = target.customSofaPath,
                brirPath = resolvedBrir,
            )
            created.updateParams(target)
            created.setHeadphoneEq(assets.eqProfile)
            session = created
            appliedConfig = target
            appliedYawDeg = 0f
            appliedPitchDeg = 0f
            activeSampleRate = sampleRate
            activeSofaPath = target.customSofaPath
            activeBrirPath = resolvedBrir
            activeEqPreset = target.headphoneEqPreset
            activeEqPath = target.customEqPath
            activeBassBoostDb = target.bassBoostDb
            activeTrebleBoostDb = target.trebleBoostDb
            failedSessionKey = null
        }.onFailure { err ->
            failedSessionKey = attemptKey
            val msg = err.message ?: "Lỗi khởi tạo OpenAL Soft 3D"
            DiagnosticLogger.error(component = "SpatialAudioProcessor", event = "ensure_session_failed", message = msg, fields = mapOf("sampleRate" to sampleRate), error = err)
            onInitError?.invoke(msg)
        }
    }

    private fun syncParamsIfNeeded() {
        val yaw = desiredYawDeg
        val pitch = desiredPitchDeg
        if (kotlin.math.abs(yaw - appliedYawDeg) > 0.25f || kotlin.math.abs(pitch - appliedPitchDeg) > 0.25f) {
            session?.updateListenerOrientation(yaw, pitch)
            appliedYawDeg = yaw
            appliedPitchDeg = pitch
        }
        val target = desiredConfig.get()
        val assets = getOrResolveAssets(target)
        val resolvedBrir = assets.brirPath
        val sampleRate = inputAudioFormat.sampleRate
        if (sampleRate > 0 && (sampleRate != activeSampleRate || target.customSofaPath != activeSofaPath || resolvedBrir != activeBrirPath)) {
            ensureSession()
            return
        }
        if (target == appliedConfig &&
            target.headphoneEqPreset == activeEqPreset &&
            target.customEqPath == activeEqPath &&
            kotlin.math.abs(target.bassBoostDb - activeBassBoostDb) <= 0.05f &&
            kotlin.math.abs(target.trebleBoostDb - activeTrebleBoostDb) <= 0.05f
        ) {
            return
        }
        session?.updateParams(target)
        if (target.headphoneEqPreset != activeEqPreset ||
            target.customEqPath != activeEqPath ||
            kotlin.math.abs(target.bassBoostDb - activeBassBoostDb) > 0.05f ||
            kotlin.math.abs(target.trebleBoostDb - activeTrebleBoostDb) > 0.05f
        ) {
            session?.setHeadphoneEq(assets.eqProfile)
            activeEqPreset = target.headphoneEqPreset
            activeEqPath = target.customEqPath
            activeBassBoostDb = target.bassBoostDb
            activeTrebleBoostDb = target.trebleBoostDb
        }
        appliedConfig = target
    }

    private fun releaseSession() {
        session?.close()
        session = null
        activeSampleRate = 0
        activeSofaPath = null
        activeBrirPath = null
        failedSessionKey = null
    }
}
