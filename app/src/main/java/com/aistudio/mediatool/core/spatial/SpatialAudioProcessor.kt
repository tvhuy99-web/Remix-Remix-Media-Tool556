package com.aistudio.mediatool.core.spatial

import android.content.Context
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.util.UnstableApi
import com.aistudio.mediatool.core.diagnostics.DiagnosticLogger
import java.io.File
import java.nio.ByteBuffer
import java.util.Arrays
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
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
    private val onRequiredHrtfError: ((String) -> Unit)? = null,
    private val onInitError: ((String) -> Unit)? = null,
) : BaseAudioProcessor() {

    private val appContext = context.applicationContext
    private val desiredConfig = AtomicReference(initialConfig.normalized())
    @Volatile private var desiredYawDeg = 0f
    @Volatile private var desiredPitchDeg = 0f
    private var appliedYawDeg = 0f
    private var appliedPitchDeg = 0f
    private data class PreparedSession(
        val handle: RealtimeSpatialSessionHandle,
        val config: SoundstageConfig,
        val eqKey: String,
        val warning: String? = null,
    )
    private val preparation = SpatialPreparation<PreparedSession>("spatial-session-loader") { it.handle.close() }
    private val eqPreparation = SpatialPreparation<HeadphoneEqProfile>("spatial-eq-loader")
    private var session: RealtimeSpatialSessionHandle? = null
    private var previousSession: RealtimeSpatialSessionHandle? = null
    private var transition: SpatialTransition? = null
    private var activeKey: String? = null
    private var failedKey: String? = null
    private var appliedConfig = initialConfig.normalized()
    private var appliedEqKey: String? = null
    private var failedEqKey: String? = null
    private var activeSampleRate = 0
    private val _hrtfStatus = MutableStateFlow(PreviewHrtfStatus())
    internal val hrtfStatus = _hrtfStatus.asStateFlow()

    private val blockFrames = RealtimeSpatialBridge.DEFAULT_FRAME_SIZE
    private var pendingInput = FloatArray(blockFrames * 2)
    private var bufferedChannels = 2
    private val _sourceChannelMask = MutableStateFlow(0)
    internal val sourceChannelMask = _sourceChannelMask.asStateFlow()
    private var activeInputMask = 0

    internal fun setSourceChannelMask(mask: Int) { _sourceChannelMask.value = mask }
    private val blockOutput = FloatArray(blockFrames * 2)
    private val previousOutput = FloatArray(blockFrames * 2)
    private var pendingFrames = 0
    private var eosFramesRemaining = 0
    private var hasInput = false
    private var isPcmFloat = false

    fun updateConfig(config: SoundstageConfig) {
        desiredConfig.set(config.normalized())
    }

    private fun requiresExactSession(cfg: SoundstageConfig) = cfg.mode == SoundstageMode.BRIR_ROOM || cfg.customSofaPath != null

    private fun sessionKey(cfg: SoundstageConfig, rate: Int): String =
        if (cfg.mode == SoundstageMode.BRIR_ROOM) {
            "$rate|BRIR|${cfg.selectedBrirRoomId}|${cfg.brirPreset}|${cfg.customBrirPath}|$activeInputMask"
        } else {
            "$rate|SOFA|${cfg.customSofaPath}|$activeInputMask"
        }

    private fun eqKey(cfg: SoundstageConfig): String =
        "${cfg.headphoneEqPreset}|${cfg.customEqPath}|${cfg.bassBoostDb}|${cfg.trebleBoostDb}"

    private fun resolveEq(cfg: SoundstageConfig): HeadphoneEqProfile =
        HeadphoneEqParser.resolveWithTone(cfg.headphoneEqPreset, cfg.customEqPath, cfg.bassBoostDb, cfg.trebleBoostDb)

    private fun prepareSession(cfg: SoundstageConfig, rate: Int, allowFallback: Boolean, channelMask: Int): PreparedSession {
        return try {
            prepareRequestedSession(cfg, rate, channelMask)
        } catch (error: Throwable) {
            if (!allowFallback || error is OutOfMemoryError ||
                cfg.customSofaPath != null || cfg.mode == SoundstageMode.BRIR_ROOM) throw error
            val fallback = cfg.copy(mode = SoundstageMode.FULL_MIX, customSofaPath = null)
            prepareRequestedSession(fallback, rate, channelMask).copy(warning = (error.message ?: "Không nạp được dữ liệu 3D") + "; dùng HRTF mặc định.")
        }
    }

    private fun prepareRequestedSession(cfg: SoundstageConfig, rate: Int, channelMask: Int): PreparedSession {
        val brir = BrirAssetStore.resolveBrirPath(appContext, cfg)
        val sofa = if (brir == null) cfg.customSofaPath else null
        if (cfg.mode == SoundstageMode.BRIR_ROOM) check(brir != null) { "Không tìm thấy dữ liệu phòng BRIR" }
        val eq = resolveEq(cfg)
        if (brir != null) BrirRoomStore.readWavInfo(File(brir)).requireAdmission(appContext, rate, blockFrames)
        val created = RealtimeSpatialBridge.createSession(rate, blockFrames, brir, sofa, channelMask)
        try {
            check(brir == null || created.isBrirLoaded()) { "Không thể nạp tệp phòng BRIR" }
            check(sofa == null || created.isSofaLoaded()) { "Không thể nạp tệp HRTF (.sofa)" }
            created.updateParams(cfg)
            created.setHeadphoneEq(eq)
            created.reset()
            return PreparedSession(created, cfg, eqKey(cfg))
        } catch (error: Throwable) {
            created.close()
            throw error
        }
    }

    private fun retire(handle: RealtimeSpatialSessionHandle?) {
        if (handle != null) preparation.retire(PreparedSession(handle, appliedConfig, appliedEqKey.orEmpty()))
    }

    private fun finishTransition() {
        val wasTransitioning = transition != null
        retire(previousSession)
        previousSession = null
        transition = null
        if (wasTransitioning && session != null) {
            _hrtfStatus.value = PreviewHrtfStatus(loaded = true, activePath = appliedConfig.customSofaPath)
        }
    }

    private val performance = SpatialPerformanceMonitor("single_mix_brir")

    fun recordAudioUnderrun() { performance.recordUnderrun() }

    private fun renderBlock() {
        val started = System.nanoTime()
        try {
        val active = session
        if (active != null) {
            active.processInterleaved(pendingInput, blockOutput, blockFrames, bufferedChannels)
        } else {
            spatialFallbackStereo(pendingInput, blockOutput, blockFrames, bufferedChannels)
        }
        val fade = transition ?: return
        val old = previousSession
        if (old != null) {
            old.processInterleaved(pendingInput, previousOutput, blockFrames, bufferedChannels)
        } else {
            spatialFallbackStereo(pendingInput, previousOutput, blockFrames, bufferedChannels)
        }
        fade.mix(previousOutput, blockOutput, blockFrames)
        if (fade.finished) finishTransition()
        } finally {
            performance.recordRender(System.nanoTime() - started, blockFrames, inputAudioFormat.sampleRate, appliedConfig.playbackSpeed)
        }
    }

    fun updateListenerOrientation(yawDeg: Float, pitchDeg: Float) {
        desiredYawDeg = yawDeg
        desiredPitchDeg = pitchDeg
    }

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        val supportedEncoding = inputAudioFormat.encoding == C.ENCODING_PCM_16BIT ||
            inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        val ch = inputAudioFormat.channelCount
        if (!supportedEncoding || !SpatialInputFormat.supports(ch, inputAudioFormat.sampleRate)) {
            // Refuse unsupported layouts instead of silently bypassing HRTF/BRIR.
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        return AudioProcessor.AudioFormat(
            inputAudioFormat.sampleRate,
            2,
            inputAudioFormat.encoding,
        )
    }

    override fun onFlush() {
        drainFullRoomTail = true
        // Media3 may configure the next stream before the previous one has drained.
        // Apply format-specific buffer changes only when BaseAudioProcessor activates it.
        isPcmFloat = inputAudioFormat.encoding == C.ENCODING_PCM_FLOAT
        bufferedChannels = if (inputAudioFormat.channelCount == 1) 2 else inputAudioFormat.channelCount.coerceAtLeast(2)
        val declared = _sourceChannelMask.value
        require(SpatialInputFormat.channelsForMask(declared)?.let { it == bufferedChannels } ?: (bufferedChannels <= 2)) {
            "Bộ giải mã không giữ nguyên số kênh surround đã xác minh."
        }
        activeInputMask = if (bufferedChannels > 2) declared else 0
        SpatialInputFormat.requireKnownLayout(bufferedChannels, activeInputMask)
        if (pendingInput.size != blockFrames * bufferedChannels) {
            pendingInput = FloatArray(blockFrames * bufferedChannels)
        }
        pendingFrames = 0
        eosFramesRemaining = 0
        hasInput = false
        finishTransition()
        preparation.invalidate()
        eqPreparation.invalidate()
        failedKey = null
        failedEqKey = null
        // A seek after an explicit profile change discards only the paused old
        // session. Do not consume new PCM through the wrong HRTF while loading.
        if (activeSampleRate != inputAudioFormat.sampleRate ||
            activeKey != sessionKey(desiredConfig.get(), inputAudioFormat.sampleRate)) releaseSession()
        session?.reset()
        ensureSession()
        syncParamsIfNeeded()
    }

    override fun onReset() {
        eosFramesRemaining = 0
        pendingFrames = 0
        hasInput = false
        releaseSession()
    }

    /** Called after the owning ExoPlayer is released, not on ordinary seek/flush. */
    fun release() {
        releaseSession()
        preparation.close()
        eqPreparation.close()
    }

    // The Float32 sink drains the buffered direct path at format/discontinuity
    // boundaries, reserving full room-tail drain for the real end of a stream.
    internal var drainFullRoomTail = true

    override fun onQueueEndOfStream() {
        if (!hasInput) return
        val remaining = pendingFrames
        fun drainFor(handle: RealtimeSpatialSessionHandle?): Int =
            if (drainFullRoomTail) handle?.drainFrames() ?: 0
            else handle?.let { it.latencyFrames() + blockFrames } ?: 0
        val drain = maxOf(drainFor(session), drainFor(previousSession))
        eosFramesRemaining = Math.addExact(remaining, drain)
        pendingFrames = 0
        hasInput = false
        Arrays.fill(pendingInput, remaining * bufferedChannels, pendingInput.size, 0f)
    }

    // Produce bounded chunks on demand. A long room response must not allocate
    // its complete PCM tail or render many seconds in one EOS callback.
    override fun getOutput(): ByteBuffer {
        val existing = super.getOutput()
        if (existing.hasRemaining() || eosFramesRemaining <= 0) return existing
        val count = min(blockFrames, eosFramesRemaining)
        val bytesPerSample = if (isPcmFloat) Float.SIZE_BYTES else Short.SIZE_BYTES
        val out = replaceOutputBuffer(count * 2 * bytesPerSample)
        renderBlock()
        writeFramesToBuffer(blockOutput, count, out)
        Arrays.fill(pendingInput, 0f)
        eosFramesRemaining -= count
        out.flip()
        return super.getOutput()
    }

    override fun isEnded(): Boolean = eosFramesRemaining == 0 && super.isEnded()

    override fun queueInput(inputBuffer: ByteBuffer) {
        val remaining = inputBuffer.remaining()
        if (remaining <= 0) return

        val inChannels = inputAudioFormat.channelCount
        val bytesPerSample = if (isPcmFloat) Float.SIZE_BYTES else Short.SIZE_BYTES
        val incomingFrames = remaining / (inChannels * bytesPerSample)
        if (incomingFrames <= 0) return
        ensureSession()
        // Media3 may call queueInput again with the same unconsumed buffer.
        // Backpressure keeps the beginning of the track intact while preparing
        // a required HRTF/BRIR, rather than outputting non-spatial stereo.
        if (session == null) return
        hasInput = true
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
                renderBlock()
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
                outBuffer.putFloat(samples[i].takeIf { it.isFinite() } ?: 0f)
            }
        } else {
            for (i in 0 until sampleCount) {
                val sample = ((samples[i].takeIf { it.isFinite() } ?: 0f).coerceIn(-1f, 1f) * 32767f).roundToInt().toShort()
                outBuffer.putShort(sample)
            }
        }
    }

    private fun ensureSession() {
        val rate = inputAudioFormat.sampleRate
        if (rate <= 0) return
        val target = desiredConfig.get()
        val key = sessionKey(target, rate)
        if (transition != null) return
        preparation.take()?.let { ready ->
            val prepared = ready.result.getOrNull()
            if (ready.key != key || key == activeKey) {
                prepared?.let(preparation::retire)
            } else if (prepared == null) {
                failedKey = key
                _hrtfStatus.value = _hrtfStatus.value.copy(pending = false, failed = true, requestedPath = target.customSofaPath)
                val error = ready.result.exceptionOrNull()
                val msg = error?.message ?: "Không thể khởi tạo Không gian 3D"
                DiagnosticLogger.error(component = "SpatialAudioProcessor", event = "prepare_session_failed", message = msg, fields = mapOf("sampleRate" to rate), error = error)
                if (requiresExactSession(target) || session == null) onRequiredHrtfError?.invoke(msg)
                    ?: onInitError?.invoke(msg)
                else onInitError?.invoke(msg)
            } else {
                val old = session
                val next = prepared.handle
                next.updateParams(target)
                next.updateListenerOrientation(desiredYawDeg, desiredPitchDeg)
                next.reset()
                previousSession = old
                session = next
                transition = if (old != null) SpatialTransition(old.latencyFrames(), next.latencyFrames(), rate, blockFrames)
                    else null
                activeKey = key
                activeSampleRate = rate
                failedKey = null
                appliedConfig = target
                _hrtfStatus.value = if (transition != null) {
                    _hrtfStatus.value.copy(pending = true, failed = false, requestedPath = prepared.config.customSofaPath)
                } else PreviewHrtfStatus(loaded = true, activePath = prepared.config.customSofaPath)
                appliedEqKey = prepared.eqKey
                appliedYawDeg = desiredYawDeg
                appliedPitchDeg = desiredPitchDeg
                prepared.warning?.let { onInitError?.invoke(it) }
            }
        }
        if (transition == null && activeKey == key) {
            // A slider/asset selection can return to the active engine while a replacement loads.
            preparation.invalidateIfPending()
            if (_hrtfStatus.value.pending || _hrtfStatus.value.failed) {
                _hrtfStatus.value = PreviewHrtfStatus(loaded = session != null, activePath = appliedConfig.customSofaPath)
            }
        }
        if (transition == null && activeKey != key && failedKey != key) {
            val coldStart = session == null
            if (!_hrtfStatus.value.pending || _hrtfStatus.value.requestedPath != target.customSofaPath) {
                _hrtfStatus.value = _hrtfStatus.value.copy(pending = true, failed = false, requestedPath = target.customSofaPath)
            }
            val mask = activeInputMask
            preparation.request(key) {
                check(coldStart || spatialCanOverlapSessions(appContext)) { "Bộ nhớ đang thấp; giữ Không gian 3D hiện tại. Hãy thử lại sau khi giải phóng bộ nhớ." }
                prepareSession(target, rate, coldStart, mask)
            }
        }
    }

    private fun syncParamsIfNeeded() {
        val yaw = desiredYawDeg
        val pitch = desiredPitchDeg
        if (kotlin.math.abs(yaw - appliedYawDeg) > 0.25f || kotlin.math.abs(pitch - appliedPitchDeg) > 0.25f) {
            session?.updateListenerOrientation(yaw, pitch)
            previousSession?.updateListenerOrientation(yaw, pitch)
            appliedYawDeg = yaw
            appliedPitchDeg = pitch
        }
        val target = desiredConfig.get()
        if (activeKey == sessionKey(target, inputAudioFormat.sampleRate) && target != appliedConfig) {
            session?.updateParams(target)
            appliedConfig = target
        }
        val key = eqKey(target)
        eqPreparation.take()?.let { ready ->
            if (ready.key == key) {
                val eq = ready.result.getOrNull()
                if (eq != null && session != null) {
                    session?.setHeadphoneEq(eq)
                    appliedEqKey = key
                } else if (eq == null) {
                    failedEqKey = key
                }
            }
        }
        if (session != null && key != appliedEqKey && key != failedEqKey) {
            eqPreparation.request(key) { resolveEq(target) }
        }
    }

    private fun releaseSession() {
        preparation.invalidate()
        eqPreparation.invalidate()
        finishTransition()
        retire(session)
        session = null
        activeKey = null
        activeSampleRate = 0
        _hrtfStatus.value = PreviewHrtfStatus()
        appliedEqKey = null
        failedKey = null
        failedEqKey = null
    }
}
