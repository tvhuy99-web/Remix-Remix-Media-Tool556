package com.aistudio.mediatool.core.ml

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.app.ActivityManager
import android.content.Context
import android.net.Uri
import android.os.Debug
import android.os.SystemClock
import com.aistudio.mediatool.core.FileExportManager
import com.aistudio.mediatool.core.SettingsManager
import com.aistudio.mediatool.core.diagnostics.DiagnosticLogger
import com.aistudio.mediatool.core.diagnostics.DiagnosticRedactor
import com.aistudio.mediatool.core.diagnostics.ProcessExitDiagnostics
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFmpegSession
import com.arthenica.ffmpegkit.ReturnCode
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.Arrays
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.coroutineContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * Streaming ONNX Runtime separator for host-STFT spectrogram models:
 * - Mel-Band RoFormer INT8 (2-stem complex vocal mask + residual instrumental)
 * - SCNet Small (4-stem direct spectrogram outputs: drums, bass, other, vocals)
 */
class SpectrogramOnnxSeparator(
    private val context: Context,
    private val modelFile: File,
    private val model: StemModelDescriptor,
    private val taskId: String,
) {
    private val activeFfmpegSessionId = AtomicLong(-1L)
    private val cancelRequested = AtomicBoolean(false)
    @Volatile private var activeRunOptions: OrtSession.RunOptions? = null

    private val sampleRate = model.sampleRate
    private val channels = model.channels
    private val bytesPerFrame = channels * Float.SIZE_BYTES
    private val contract = requireNotNull(model.spectrogramOnnx)

    init {
        require(model.backend == StemInferenceBackend.SPECTROGRAM_ONNX)
    }

    fun cancel() {
        cancelRequested.set(true)
        DiagnosticLogger.warn(
            component = TAG,
            event = "cancel_requested",
            sessionId = taskId,
            fields = mapOf("model_id" to model.id, "backend" to model.backend),
        )
        val sessionId = activeFfmpegSessionId.getAndSet(-1L)
        if (sessionId >= 0L) FFmpegKit.cancel(sessionId)
        runCatching { activeRunOptions?.setTerminate(true) }
    }

    fun separate(inputUri: Uri): Flow<SeparationState> = flow {
        cancelRequested.set(false)
        val pipelineStartedAt = SystemClock.elapsedRealtime()
        val sourceId = DiagnosticRedactor.stableId(inputUri.toString())
        val prefix = "spec_onnx_${taskId.replace('-', '_')}"
        val tempRawMix = File(context.cacheDir, "${prefix}_mix.f32")
        val tempRawVocals = File(context.cacheDir, "${prefix}_vocals.f32")
        val tempRawMusic = File(context.cacheDir, "${prefix}_music.f32")
        val tempRawDrums = File(context.cacheDir, "${prefix}_drums.f32")
        val tempRawBass = File(context.cacheDir, "${prefix}_bass.f32")
        val tempRawOther = File(context.cacheDir, "${prefix}_other.f32")
        val temporaryFiles = listOf(
            tempRawMix,
            tempRawVocals,
            tempRawMusic,
            tempRawDrums,
            tempRawBass,
            tempRawOther,
        )
        val createdOutputs = mutableListOf<File>()
        var outputsCommitted = false

        logInfo(
            event = "spec_onnx_pipeline_start",
            fields = mapOf(
                "model_id" to model.id,
                "source_id" to sourceId,
                "mode" to model.mode.name,
                "output_type" to contract.outputType.name,
                "n_fft" to contract.nFft,
                "hop_length" to contract.hopLength,
                "frequency_bins" to contract.frequencyBins,
                "time_frames" to contract.timeFrames,
                "chunk_frames" to contract.chunkFrames,
            ),
        )

        try {
            checkpoint("spec_onnx_decode", 0.02f)
            emit(SeparationState.Progress(0.02f))
            val inputPath = FFmpegKitConfig.getSafParameterForRead(context, inputUri)
            val decode = executeFfmpeg(
                "-y -i \"$inputPath\" -f f32le -ac $channels -ar $sampleRate \"${tempRawMix.absolutePath}\"",
                "spec_onnx_decode_input",
            )
            require(ReturnCode.isSuccess(decode.returnCode)) { "Không thể giải mã tệp đầu vào" }
            require(tempRawMix.length() >= bytesPerFrame && tempRawMix.length() % bytesPerFrame == 0L) {
                "Tệp đầu vào không chứa PCM stereo hợp lệ"
            }
            val totalFrames = tempRawMix.length() / bytesPerFrame
            emit(SeparationState.Progress(0.08f))
            checkpoint("spec_onnx_open_session", 0.08f)

            val chunkFrames = contract.chunkFrames
            val stepFrames = model.chunking.stepFrames
            val overlapFrames = model.chunking.overlapFrames
            val chunksLong = if (totalFrames <= chunkFrames.toLong()) {
                1L
            } else {
                (totalFrames - chunkFrames + stepFrames - 1L) / stepFrames + 1L
            }
            require(chunksLong in 1..Int.MAX_VALUE.toLong()) { "Tệp quá dài cho pipeline ONNX" }
            val chunkCount = chunksLong.toInt()
            val seamFrames = (1 until chunkCount).map { index -> index.toLong() * stepFrames }

            val dsp = SpectrogramOnnxDsp(contract)
            val inputLeft = FloatArray(chunkFrames)
            val inputRight = FloatArray(chunkFrames)
            val pcmScratch = ByteArray(chunkFrames * bytesPerFrame)
            val inputSpec = FloatArray(contract.inputTensorElements)
            val maskedSpec = if (contract.outputType == SpectrogramOutputType.COMPLEX_VOCAL_MASK) {
                FloatArray(contract.inputTensorElements)
            } else {
                FloatArray(0)
            }

            val outputStemCount = contract.outputStemCount
            val stemLeft = Array(outputStemCount) { FloatArray(chunkFrames) }
            val stemRight = Array(outputStemCount) { FloatArray(chunkFrames) }
            val prevOverlapLeft = Array(outputStemCount) { FloatArray(overlapFrames) }
            val prevOverlapRight = Array(outputStemCount) { FloatArray(overlapFrames) }
            val stemFiles = when (contract.outputType) {
                SpectrogramOutputType.COMPLEX_VOCAL_MASK -> listOf(tempRawVocals)
                SpectrogramOutputType.DIRECT_STEMS -> listOf(
                    tempRawDrums,
                    tempRawBass,
                    tempRawOther,
                    tempRawVocals,
                )
            }
            val writeScratch = ByteBuffer.allocate(chunkFrames * bytesPerFrame).order(ByteOrder.LITTLE_ENDIAN)

            val env = OrtEnvironment.getEnvironment()
            val requestedThreads = com.aistudio.mediatool.core.MediaResourceManager.inferenceThreads(context, SettingsManager.getNumThreads(context))
            val accelIndex = SettingsManager.getHardwareAccelIndex(context)
            val useXnnpack = accelIndex == 2

            fun buildOptions(enableXnnpack: Boolean): Pair<OrtSession.SessionOptions, OnnxThreadingConfig> {
                val cfg = OnnxThreadingPolicy.resolve(
                    hardwareAccelerationIndex = if (enableXnnpack) 2 else 0,
                    requestedThreads = requestedThreads,
                )
                val opts = OrtSession.SessionOptions().apply {
                    setIntraOpNumThreads(cfg.ortIntraOpThreads)
                    setInterOpNumThreads(1)
                    setExecutionMode(OrtSession.SessionOptions.ExecutionMode.SEQUENTIAL)
                    setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    setMemoryPatternOptimization(false)
                    // Keep CPU Arena enabled for fast intra-chunk tensor allocation; RunOptions shrinks it after each chunk.
                    setCPUArenaAllocator(true)
                    OnnxPerfHelper.enableSharedEnvAllocators(this)
                    val xnnpackActive = enableXnnpack && cfg.xnnpackThreads != null
                    OnnxPerfHelper.applyBoundedSpinning(this, cfg.ortIntraOpThreads, xnnpackActive)
                    if (xnnpackActive) {
                        addXnnpack(hashMapOf("intra_op_num_threads" to cfg.xnnpackThreads.toString()))
                    }
                }
                return opts to cfg
            }

            val sessionOpenStart = SystemClock.elapsedRealtime()
            val (sessionOptions, threading, activeBackend) = if (useXnnpack) {
                try {
                    val (xOpts, xCfg) = buildOptions(true)
                    Triple(xOpts, xCfg, "XNNPACK")
                } catch (_: Throwable) {
                    val (cOpts, cCfg) = buildOptions(false)
                    Triple(cOpts, cCfg, "CPU")
                }
            } else {
                val (cOpts, cCfg) = buildOptions(false)
                Triple(cOpts, cCfg, "CPU")
            }

            fun openSessionSafe(): Pair<OrtSession, String> {
                return try {
                    env.createSession(modelFile.absolutePath, sessionOptions) to activeBackend
                } catch (err: Throwable) {
                    if (activeBackend == "XNNPACK") {
                        sessionOptions.close()
                        val (cOpts, _) = buildOptions(false)
                        try {
                            env.createSession(modelFile.absolutePath, cOpts) to "CPU"
                        } finally {
                            cOpts.close()
                        }
                    } else {
                        throw err
                    }
                }
            }

            sessionOptions.use {
                val (openedSession, resolvedEp) = openSessionSafe()
                openedSession.use { session ->
                    logInfo(
                        event = "spec_onnx_session_opened",
                        fields = mapOf(
                            "model_id" to model.id,
                            "ep" to resolvedEp,
                            "threads" to (threading.xnnpackThreads ?: threading.ortIntraOpThreads),
                            "elapsed_ms" to SystemClock.elapsedRealtime() - sessionOpenStart,
                            "chunk_count" to chunkCount,
                        ) + memoryFields(),
                    )
                    checkpoint("spec_onnx_inference_start", 0.10f)
                    emit(SeparationState.Progress(0.10f))

                    val inputName = session.inputNames.firstOrNull() ?: model.tensor.inputName
                    val inputShape = longArrayOf(
                        1L,
                        4L,
                        contract.frequencyBins.toLong(),
                        contract.timeFrames.toLong(),
                    )
                    val streams = stemFiles.map { file ->
                        DataOutputStream(BufferedOutputStream(FileOutputStream(file), 512 * 1024))
                    }
                    try {
                        val extraPrefetchBytes = inputSpec.size.toLong() * Float.SIZE_BYTES +
                            contract.paddedFrames.toLong() * 4L * Float.SIZE_BYTES
                        val allowPrefetch = com.aistudio.mediatool.core.MediaResourceManager
                            .allowSpectrogramPrefetch(context, extraPrefetchBytes)
                        val prefetchDsp = if (allowPrefetch) SpectrogramOnnxDsp(contract) else null
                        val specSlots = if (allowPrefetch) arrayOf(inputSpec, FloatArray(inputSpec.size)) else arrayOf(inputSpec)
                        DiagnosticLogger.info(
                            component = TAG, event = "prefetch_policy",
                            fields = mapOf("enabled" to allowPrefetch, "estimated_extra_bytes" to extraPrefetchBytes),
                        )
                        val inputDirectBuffer = ByteBuffer
                            .allocateDirect(inputSpec.size * Float.SIZE_BYTES)
                            .order(ByteOrder.nativeOrder())
                            .asFloatBuffer()
                        var reusableOutput: FloatArray? = null

                        RandomAccessFile(tempRawMix, "r").use { mixInput ->
                            OrtSession.RunOptions().use { sharedRunOptions ->
                                OnnxPerfHelper.configureArenaShrink(sharedRunOptions)
                                activeRunOptions = sharedRunOptions
                                try {
                                    coroutineScope {
                                        var writtenFrames = 0L
                                        var prefetched = if (prefetchDsp != null && chunkCount > 0) {
                                            async(Dispatchers.IO) {
                                                readChunk(mixInput, totalFrames, 0L, inputLeft, inputRight, pcmScratch)
                                                prefetchDsp.forward(inputLeft, inputRight, specSlots[0])
                                                specSlots[0]
                                            }
                                        } else {
                                            null
                                        }

                                        for (chunkIndex in 0 until chunkCount) {
                                            coroutineContext.ensureActive()
                                            if (cancelRequested.get()) throw CancellationException("Đã hủy xử lý")
                                            val chunkStartedAt = SystemClock.elapsedRealtime()
                                            val curSpec = prefetched?.await() ?: run {
                                                // Sequential path shares the exact FFT implementation and input tensor shape.
                                                readChunk(mixInput, totalFrames, chunkIndex.toLong() * stepFrames, inputLeft, inputRight, pcmScratch)
                                                dsp.forward(inputLeft, inputRight, inputSpec)
                                                inputSpec
                                            }
                                            // Overlap next chunk disk read + STFT only when the extra buffers were admitted.
                                            prefetched = if (prefetchDsp != null && chunkIndex + 1 < chunkCount) {
                                                val nextIndex = chunkIndex + 1
                                                val nextSlot = specSlots[nextIndex and 1]
                                                val nextStart = nextIndex.toLong() * stepFrames
                                                async(Dispatchers.IO) {
                                                    readChunk(mixInput, totalFrames, nextStart, inputLeft, inputRight, pcmScratch)
                                                    prefetchDsp.forward(inputLeft, inputRight, nextSlot)
                                                    nextSlot
                                                }
                                            } else {
                                                null
                                            }

                                            inputDirectBuffer.clear()
                                            inputDirectBuffer.put(curSpec)
                                            inputDirectBuffer.rewind()

                                            val rawOutput = OnnxTensor.createTensor(env, inputDirectBuffer, inputShape).use { tensor ->
                                                session.run(mapOf(inputName to tensor), sharedRunOptions).use { results ->
                                                    val outputTensor = results.get(0) as OnnxTensor
                                                    val view = OnnxPerfHelper.readFloatView(outputTensor)
                                                    val needed = view.remaining()
                                                    val outArr = reusableOutput?.takeIf { it.size == needed }
                                                        ?: FloatArray(needed).also { reusableOutput = it }
                                                    view.get(outArr)
                                                    outArr
                                                }
                                            }
                                coroutineContext.ensureActive()
                                if (cancelRequested.get()) throw CancellationException("Đã hủy xử lý")

                                when (contract.outputType) {
                                    SpectrogramOutputType.COMPLEX_VOCAL_MASK -> {
                                        dsp.applyComplexMask(curSpec, rawOutput, maskedSpec)
                                        dsp.inverseStem(maskedSpec, 0, stemLeft[0], stemRight[0])
                                    }
                                    SpectrogramOutputType.DIRECT_STEMS -> {
                                        for (stem in 0 until outputStemCount) {
                                            dsp.inverseStem(rawOutput, stem, stemLeft[stem], stemRight[stem])
                                        }
                                    }
                                }

                                val isFirst = chunkIndex == 0
                                val isLast = chunkIndex == chunkCount - 1
                                val framesToEmit = if (isLast) {
                                    (totalFrames - writtenFrames).coerceAtLeast(0L).toInt()
                                } else {
                                    stepFrames
                                }

                                for (stem in 0 until outputStemCount) {
                                    val left = stemLeft[stem]
                                    val right = stemRight[stem]
                                    if (!isFirst && overlapFrames > 0) {
                                        val prevL = prevOverlapLeft[stem]
                                        val prevR = prevOverlapRight[stem]
                                        val blendFrames = minOf(overlapFrames, framesToEmit)
                                        for (i in 0 until blendFrames) {
                                            val w = OverlapWindow.weights(i, model.chunking)
                                            left[i] = prevL[i] * w.previous + left[i] * w.current
                                            right[i] = prevR[i] * w.previous + right[i] * w.current
                                        }
                                    }
                                    writeScratch.clear()
                                    for (i in 0 until framesToEmit) {
                                        val l = left[i]
                                        val r = right[i]
                                        writeScratch.putFloat(if (l.isFinite()) l else 0f)
                                        writeScratch.putFloat(if (r.isFinite()) r else 0f)
                                    }
                                    streams[stem].write(writeScratch.array(), 0, framesToEmit * bytesPerFrame)

                                    if (!isLast && overlapFrames > 0) {
                                        left.copyInto(prevOverlapLeft[stem], 0, stepFrames, stepFrames + overlapFrames)
                                        right.copyInto(prevOverlapRight[stem], 0, stepFrames, stepFrames + overlapFrames)
                                    }
                                }
                                writtenFrames += framesToEmit

                                val progress = 0.10f + 0.72f * ((chunkIndex + 1f) / chunkCount.toFloat())
                                emit(SeparationState.Progress(progress.coerceIn(0.10f, 0.82f)))
                                checkpoint("spec_onnx_chunk_${chunkIndex}_complete", progress)
                                logInfo(
                                    event = "spec_onnx_chunk_complete",
                                    fields = mapOf(
                                        "chunk_index" to chunkIndex,
                                        "chunk_count" to chunkCount,
                                        "elapsed_ms" to SystemClock.elapsedRealtime() - chunkStartedAt,
                                    ) + memoryFields(),
                                )
                                        }
                                    }
                                } finally {
                                    activeRunOptions = null
                                }
                            }
                        }
                        streams.forEach { it.flush() }
                    } finally {
                        streams.forEach { runCatching { it.close() } }
                    }
                }
            }

            val expectedBytes = totalFrames * bytesPerFrame
            when (contract.outputType) {
                SpectrogramOutputType.COMPLEX_VOCAL_MASK -> {
                    require(tempRawVocals.length() == expectedBytes) { "Đầu ra vocals PCM sai độ dài" }
                    checkpoint("spec_onnx_residual", 0.84f)
                    emit(SeparationState.Progress(0.84f))
                    StemPcmToolkit.createResidual(
                        mixFile = tempRawMix,
                        vocalsFile = tempRawVocals,
                        destination = tempRawMusic,
                        channels = channels,
                        cancellationCheck = {
                            if (cancelRequested.get()) throw CancellationException("Đã hủy xử lý")
                        },
                    )
                }
                SpectrogramOutputType.DIRECT_STEMS -> {
                    require(
                        tempRawDrums.length() == expectedBytes &&
                            tempRawBass.length() == expectedBytes &&
                            tempRawOther.length() == expectedBytes &&
                            tempRawVocals.length() == expectedBytes,
                    ) { "Đầu ra 4 stem PCM sai độ dài" }
                    checkpoint("spec_onnx_mix_music", 0.84f)
                    emit(SeparationState.Progress(0.84f))
                    sumThreeTracks(
                        a = tempRawDrums,
                        b = tempRawBass,
                        c = tempRawOther,
                        destination = tempRawMusic,
                        totalFrames = totalFrames,
                    )
                }
            }

            val qualityStartedAt = SystemClock.elapsedRealtime()
            val stemMap = if (model.mode == StemMode.FOUR_STEM) {
                linkedMapOf(
                    "vocals" to tempRawVocals,
                    "music" to tempRawMusic,
                    "drums" to tempRawDrums,
                    "bass" to tempRawBass,
                    "other" to tempRawOther,
                )
            } else {
                linkedMapOf(
                    "vocals" to tempRawVocals,
                    "music" to tempRawMusic,
                )
            }
            val reconStems = if (model.mode == StemMode.FOUR_STEM) {
                setOf("vocals", "drums", "bass", "other")
            } else {
                setOf("vocals", "music")
            }
            val qualityReport = StemPcmToolkit.analyze(
                referenceMix = tempRawMix,
                stemFiles = stemMap,
                reconstructionStemNames = reconStems,
                channels = channels,
                seamFrames = seamFrames,
            )
            StemPcmToolkit.logDiagnostics(
                component = TAG,
                taskId = taskId,
                modelId = model.id,
                report = qualityReport,
                analysisElapsedMs = SystemClock.elapsedRealtime() - qualityStartedAt,
            )
            val outputFilterArgs = StemPcmToolkit.buildOutputFilterArguments(sharedGainDb = qualityReport.sharedGainDb)

            checkpoint("spec_onnx_encoding", 0.88f)
            emit(SeparationState.Progress(0.88f))
            val extension = SettingsManager.getAudioFormatExt(context)
            val encodingArgs = SettingsManager.getAudioEncodingArgs(context)

            suspend fun encodeStem(raw: File, baseName: String, phase: String): File {
                val out = FileExportManager.resultFile(context, baseName, extension).also(createdOutputs::add)
                val cmd = "-y -f f32le -ac $channels -ar $sampleRate -i \"${raw.absolutePath}\" " +
                    "$outputFilterArgs $encodingArgs \"${out.absolutePath}\""
                val session = executeFfmpeg(cmd, phase)
                require(ReturnCode.isSuccess(session.returnCode) && out.isFile && out.length() > 0L) {
                    "Không thể mã hóa stem $baseName"
                }
                return out
            }

            val vocalsOutput = encodeStem(tempRawVocals, "vocals", "spec_onnx_encode_vocals")
            val musicOutput = encodeStem(tempRawMusic, "music", "spec_onnx_encode_music")
            val drumsOutput = if (model.mode == StemMode.FOUR_STEM) {
                encodeStem(tempRawDrums, "drums", "spec_onnx_encode_drums")
            } else null
            val bassOutput = if (model.mode == StemMode.FOUR_STEM) {
                encodeStem(tempRawBass, "bass", "spec_onnx_encode_bass")
            } else null
            val otherOutput = if (model.mode == StemMode.FOUR_STEM) {
                encodeStem(tempRawOther, "other", "spec_onnx_encode_other")
            } else null

            outputsCommitted = true
            logInfo(
                event = "spec_onnx_pipeline_success",
                fields = mapOf(
                    "model_id" to model.id,
                    "source_id" to sourceId,
                    "output_count" to createdOutputs.size,
                    "output_bytes" to createdOutputs.sumOf(File::length),
                    "format" to extension,
                    "shared_output_gain_db" to qualityReport.sharedGainDb,
                    "elapsed_ms" to SystemClock.elapsedRealtime() - pipelineStartedAt,
                ) + memoryFields(),
            )
            emit(SeparationState.Progress(1f))
            emit(
                SeparationState.Success(
                    vocalsFile = vocalsOutput,
                    musicFile = musicOutput,
                    drumsFile = drumsOutput,
                    bassFile = bassOutput,
                    otherFile = otherOutput,
                ),
            )
        } catch (cancelled: CancellationException) {
            logInfo(
                event = "spec_onnx_pipeline_cancelled",
                fields = mapOf("elapsed_ms" to SystemClock.elapsedRealtime() - pipelineStartedAt),
            )
            throw cancelled
        } catch (error: Throwable) {
            DiagnosticLogger.error(
                component = TAG,
                event = "spec_onnx_pipeline_failed",
                sessionId = taskId,
                message = error.message,
                fields = mapOf("model_id" to model.id, "out_of_memory" to (error is OutOfMemoryError)),
                error = error,
            )
            throw if (error is OutOfMemoryError) error else Exception(
                "Lỗi khi tách bằng ${model.displayName}: ${error.message ?: "không xác định"}",
                error,
            )
        } finally {
            temporaryFiles.forEach { file -> runCatching { file.delete() } }
            if (!outputsCommitted) createdOutputs.forEach { file -> runCatching { file.delete() } }
        }
    }.flowOn(Dispatchers.IO)

    private fun readChunk(
        input: RandomAccessFile,
        totalFrames: Long,
        startFrame: Long,
        left: FloatArray,
        right: FloatArray,
        scratch: ByteArray,
    ) {
        Arrays.fill(left, 0f)
        Arrays.fill(right, 0f)
        val validEnd = minOf(totalFrames, startFrame + left.size)
        if (validEnd <= startFrame) return
        val frameCount = (validEnd - startFrame).toInt()
        val byteCount = frameCount * bytesPerFrame
        input.seek(startFrame * bytesPerFrame)
        input.readFully(scratch, 0, byteCount)
        val floats = ByteBuffer.wrap(scratch, 0, byteCount).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
        for (i in 0 until frameCount) {
            left[i] = floats.get(i * channels)
            right[i] = floats.get(i * channels + 1)
        }
    }

    private fun sumThreeTracks(
        a: File,
        b: File,
        c: File,
        destination: File,
        totalFrames: Long,
    ) {
        val blockFrames = 8_192
        val bufA = ByteArray(blockFrames * bytesPerFrame)
        val bufB = ByteArray(blockFrames * bytesPerFrame)
        val bufC = ByteArray(blockFrames * bytesPerFrame)
        val outBuf = ByteBuffer.allocate(blockFrames * bytesPerFrame).order(ByteOrder.LITTLE_ENDIAN)
        RandomAccessFile(a, "r").use { inA ->
            RandomAccessFile(b, "r").use { inB ->
                RandomAccessFile(c, "r").use { inC ->
                    BufferedOutputStream(FileOutputStream(destination), 512 * 1024).use { out ->
                        var remaining = totalFrames
                        while (remaining > 0L) {
                            if (cancelRequested.get()) throw CancellationException("Đã hủy xử lý")
                            val frames = minOf(blockFrames.toLong(), remaining).toInt()
                            val bytes = frames * bytesPerFrame
                            inA.readFully(bufA, 0, bytes)
                            inB.readFully(bufB, 0, bytes)
                            inC.readFully(bufC, 0, bytes)
                            val fA = ByteBuffer.wrap(bufA, 0, bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                            val fB = ByteBuffer.wrap(bufB, 0, bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                            val fC = ByteBuffer.wrap(bufC, 0, bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
                            outBuf.clear()
                            repeat(frames * channels) { idx ->
                                val sum = fA.get(idx) + fB.get(idx) + fC.get(idx)
                                outBuf.putFloat(if (sum.isFinite()) sum else 0f)
                            }
                            out.write(outBuf.array(), 0, bytes)
                            remaining -= frames
                        }
                    }
                }
            }
        }
    }

    private suspend fun executeFfmpeg(command: String, phase: String): FFmpegSession =
        suspendCancellableCoroutine { continuation ->
            val terminal = AtomicBoolean(false)
            val sessionId = AtomicLong(-1L)
            continuation.invokeOnCancellation {
                if (terminal.compareAndSet(false, true)) {
                    val id = sessionId.get()
                    if (id >= 0L) {
                        activeFfmpegSessionId.compareAndSet(id, -1L)
                        FFmpegKit.cancel(id)
                    }
                }
            }
            val session = try {
                FFmpegKit.executeAsync(
                    command,
                    { completed ->
                        activeFfmpegSessionId.compareAndSet(completed.sessionId, -1L)
                        if (terminal.compareAndSet(false, true)) {
                            continuation.resumeWith(Result.success(completed))
                        }
                    },
                    null,
                    null,
                )
            } catch (error: Exception) {
                terminal.set(true)
                continuation.resumeWith(Result.failure(error))
                return@suspendCancellableCoroutine
            }
            sessionId.set(session.sessionId)
            activeFfmpegSessionId.set(session.sessionId)
            if (terminal.get()) {
                activeFfmpegSessionId.compareAndSet(session.sessionId, -1L)
                FFmpegKit.cancel(session.sessionId)
            }
        }

    private fun checkpoint(phase: String, progress: Float) {
        ProcessExitDiagnostics.checkpoint(
            context = context,
            taskType = StemService.TASK_TYPE,
            taskId = taskId,
            phase = phase,
            progress = progress,
            modelId = model.id,
        )
    }

    private fun logInfo(event: String, fields: Map<String, Any?> = emptyMap()) {
        DiagnosticLogger.info(TAG, event, taskId, fields = fields)
    }

    private fun memoryFields(): Map<String, Any?> {
        val runtime = Runtime.getRuntime()
        val memoryInfo = ActivityManager.MemoryInfo()
        context.getSystemService(ActivityManager::class.java).getMemoryInfo(memoryInfo)
        return mapOf(
            "java_heap_used_bytes" to runtime.totalMemory() - runtime.freeMemory(),
            "native_heap_allocated_bytes" to Debug.getNativeHeapAllocatedSize(),
            "process_pss_kb" to Debug.getPss(),
            "system_available_ram_bytes" to memoryInfo.availMem,
        )
    }

    private companion object {
        const val TAG = "SpectrogramOnnxSeparator"
    }
}
