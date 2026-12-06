package com.aistudio.mediatool.core.spatial

import android.content.Context
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import com.aistudio.mediatool.core.FileExportManager
import com.aistudio.mediatool.core.MediaResourceManager
import com.aistudio.mediatool.core.MediaCachePins
import com.aistudio.mediatool.core.SpatialStorageBudget
import com.aistudio.mediatool.core.SettingsManager
import com.aistudio.mediatool.core.diagnostics.DiagnosticLogger
import com.aistudio.mediatool.core.media.MediaEngine
import com.aistudio.mediatool.core.media.MediaProcessingForegroundController
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.ReturnCode
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.coroutineContext

/**
 * Offline exporter for both single-mix and multi-layer 3D soundstage modes.
 * Uses the shared spatial DSP; final tempo/pitch follows the live DSP ordering.
 */
class SoundstageExporter(
    context: Context,
    private val mediaEngine: MediaEngine,
) {
    private val context = context.applicationContext
    sealed interface ExportState {
        data class Progress(val fraction: Float) : ExportState
        data class Success(val outputFile: File) : ExportState
    }

    private val activeSessionId = AtomicLong(-1L)
    private val cancelled = AtomicBoolean(false)
    private val nativeRenderLock = Any()
    private var nativeRenderActive = false

    private fun cancelOwnedNativeRender() = synchronized(nativeRenderLock) {
        if (nativeRenderActive) RealtimeSpatialBridge.cancelActiveRender()
    }

    private fun <T> renderOwned(block: () -> T): T {
        synchronized(nativeRenderLock) {
            if (cancelled.get()) throw CancellationException("Đã hủy xuất tệp")
            nativeRenderActive = true
        }
        try { return block() } finally {
            synchronized(nativeRenderLock) { nativeRenderActive = false }
        }
    }

    fun cancel() {
        cancelled.set(true)
        cancelOwnedNativeRender()
        val id = activeSessionId.getAndSet(-1L)
        if (id >= 0L) FFmpegKit.cancel(id)
    }

    fun export(
        inputUri: Uri,
        config: SoundstageConfig,
        hasVideo: Boolean,
    ): Flow<ExportState> = flow {
        cancelled.set(false)
        val taskId = UUID.randomUUID().toString()
        val workDir = File(context.cacheDir, "soundstage_export_${System.currentTimeMillis()}_${taskId.take(6)}")
            .apply { mkdirs(); MediaCachePins.pin(this) }
        val localSource = File(workDir, "source.bin")
        val decodedPcm = File(workDir, "decoded_48k.f32")
        val renderedPcm = File(workDir, "rendered_48k.f32")
        val ext = if (hasVideo) "mp4" else (config.exportFormat.ext ?: SettingsManager.getAudioFormatExt(context))
        val outputFile = FileExportManager.resultFile(context, "khong_gian_3d", ext)
        var committed = false

        DiagnosticLogger.info(
            component = TAG,
            event = "soundstage_export_start",
            sessionId = taskId,
            fields = config.diagnosticFields() + mapOf("has_video" to hasVideo, "ext" to ext),
        )

        MediaProcessingForegroundController.acquire(context, taskId, "Đang xuất Không gian 3D")
        try {
            emit(ExportState.Progress(0.05f))
            val inputSaf = FFmpegKitConfig.getSafParameterForRead(context, inputUri)
                ?: error("Không thể mở tệp nguồn")
            SpatialStorageBudget.requireFree(workDir, SpatialStorageBudget.uriBytes(context, inputUri) ?: 0L, "sao chép nguồn xuất")
            mediaEngine.materializeInput(inputSaf, localSource)
            coroutineContext.ensureActive()

            emit(ExportState.Progress(0.20f))
            val brirPath = BrirAssetStore.resolveBrirPath(context, config)
            val sourceChannels = probeAudioChannels(localSource)
            val decodeChannels = when {
                sourceChannels >= 8 -> 8
                sourceChannels >= 6 -> 6
                else -> 2
            }
            // Keep the source PCM unchanged for spatialization, as in the current live pipeline.
            // Tempo/pitch is applied to the final stereo mix at encoding time.
            val sourceDuration = SpatialStorageBudget.durationMs(localSource)
            val estimatedFrames = sourceDuration?.let { Math.multiplyExact(it, 48L) } ?: 0L
            val exportBytes = SpatialStorageBudget.exportBytes(estimatedFrames, config.normalized().playbackSpeed)
            val videoBytes = if (hasVideo) localSource.length() * 2L else 0L
            SpatialStorageBudget.requireFree(workDir, exportBytes + videoBytes, "xuất Không gian 3D")
            val decodePipe = runCatching { FFmpegKitConfig.registerNewFFmpegPipe(context) }.getOrNull()
            if (decodePipe != null) {
                emit(ExportState.Progress(0.35f))
                MediaProcessingForegroundController.update(context, taskId, "Đang giải mã & render trực tiếp Không gian 3D")
                val decodeCmd = "-y -i \"${localSource.absolutePath}\" -map 0:a:0? -vn " +
                    "-ac $decodeChannels -ar 48000 -c:a pcm_f32le -f f32le \"$decodePipe\""
                try {
                    coroutineScope {
                        val decodeJob = async(Dispatchers.IO) { runFfmpeg(decodeCmd) }
                        val renderJob = async(Dispatchers.IO) {
                            try {
                                renderOwned {
                                    RealtimeSpatialBridge.renderFile(
                                        inputPcm = File(decodePipe),
                                        outputPcm = renderedPcm,
                                        config = config,
                                        brirPath = brirPath,
                                        inputChannels = decodeChannels,
                                        sampleRate = 48_000,
                                        frameSize = RealtimeSpatialBridge.DEFAULT_FRAME_SIZE,
                                        flushTail = !hasVideo,
                                        isStreamingPipe = true,
                                    )
                                }
                            } catch (err: IllegalStateException) {
                                if (cancelled.get()) throw CancellationException("Đã hủy xuất tệp", err)
                                throw err
                            }
                        }
                        val decodeResult = decodeJob.await()
                        if (!ReturnCode.isSuccess(decodeResult)) {
                            cancelOwnedNativeRender()
                            renderJob.cancel()
                            error("Không thể giải mã tệp nguồn")
                        }
                        renderJob.await()
                    }
                } finally {
                    runCatching { FFmpegKitConfig.closeFFmpegPipe(decodePipe) }
                }
            } else {
                SpatialStorageBudget.requireFree(workDir, exportBytes + videoBytes + SpatialStorageBudget.framesBytes(estimatedFrames, decodeChannels), "giải mã và xuất Không gian 3D")
                val decodeCmd = "-y -i \"${localSource.absolutePath}\" -map 0:a:0? -vn " +
                    "-ac $decodeChannels -ar 48000 -c:a pcm_f32le -f f32le \"${decodedPcm.absolutePath}\""
                val decodeResult = runFfmpeg(decodeCmd)
                require(ReturnCode.isSuccess(decodeResult) && decodedPcm.isFile && decodedPcm.length() >= 8L) {
                    "Không thể giải mã tệp nguồn"
                }
                coroutineContext.ensureActive()

                emit(ExportState.Progress(0.45f))
                MediaProcessingForegroundController.update(context, taskId, "Đang render Không gian 3D")
                try {
                    renderOwned {
                        RealtimeSpatialBridge.renderFile(
                            inputPcm = decodedPcm,
                            outputPcm = renderedPcm,
                            config = config,
                            brirPath = brirPath,
                            inputChannels = decodeChannels,
                            sampleRate = 48_000,
                            frameSize = RealtimeSpatialBridge.DEFAULT_FRAME_SIZE,
                            flushTail = !hasVideo,
                        )
                    }
                } catch (err: IllegalStateException) {
                    if (cancelled.get()) throw CancellationException("Đã hủy xuất tệp", err)
                    throw err
                } finally {
                    decodedPcm.delete()
                }
            }
            coroutineContext.ensureActive()

            emit(ExportState.Progress(0.80f))
            MediaProcessingForegroundController.update(context, taskId, "Đang đóng gói tệp Không gian 3D")
            val speedChanged = kotlin.math.abs(config.normalized().playbackSpeed - 1.0f) > 0.005f
            val videoCodecArg = if (speedChanged) {
                val invSpeed = String.format(java.util.Locale.US, "%.5f", 1.0 / config.normalized().playbackSpeed.toDouble())
                "-vf \"setpts=$invSpeed*PTS\" -c:v mpeg4 -q:v 4 -pix_fmt yuv420p"
            } else {
                "-c:v copy"
            }
            val finalFilter = SpatialExportFilters.finalChain(buildSpeedPitchAudioFilter(config), ext)
            val codecArgs = SpatialExportFilters.codecArgs(ext, config.exportFormat.ffmpegArgs ?: SettingsManager.getAudioEncodingArgs(context))
            val encodeCmd = if (hasVideo) {
                "-y -i \"${localSource.absolutePath}\" -f f32le -ar 48000 -ac 2 -i \"${renderedPcm.absolutePath}\" " +
                    "-map 0:v:0 -map 1:a:0 $videoCodecArg -af \"$finalFilter\" -c:a aac -b:a ${SettingsManager.getAudioBitrateInt(context) / 1000}k " +
                    "-shortest -movflags +faststart \"${outputFile.absolutePath}\""
            } else {
                "-y -f f32le -ar 48000 -ac 2 -i \"${renderedPcm.absolutePath}\" " +
                    "-af \"$finalFilter\" $codecArgs \"${outputFile.absolutePath}\""
            }
            val encodeResult = runFfmpeg(encodeCmd)
            require(ReturnCode.isSuccess(encodeResult) && outputFile.isFile && outputFile.length() > 0L) {
                "Không thể mã hóa tệp đầu ra"
            }

            committed = true
            emit(ExportState.Progress(1f))
            emit(ExportState.Success(outputFile))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            MediaProcessingForegroundController.release(context, taskId, if (committed) "completed" else "aborted")
            try { workDir.deleteRecursively() } finally { MediaCachePins.unpin(workDir) }
            if (!committed) runCatching { outputFile.delete() }
        }
    }.flowOn(Dispatchers.IO).let { MediaResourceManager.coordinateOffline(context, "spatial_export", it) }

    fun exportMultiLayer(
        tracks: List<MultiLayerAudioPlayer.LoadedStemTrack>,
        config: SoundstageConfig,
        sourceVideoUri: Uri? = null,
    ): Flow<ExportState> = flow {
        require(tracks.isNotEmpty()) { "Chưa có lớp âm thanh để xuất" }
        val hasVideo = sourceVideoUri != null
        cancelled.set(false)
        val taskId = UUID.randomUUID().toString()
        val workDir = File(context.cacheDir, "soundstage_multi_export_${System.currentTimeMillis()}_${taskId.take(6)}")
            .apply { mkdirs(); MediaCachePins.pin(this) }
        val localVideo = File(workDir, "source_video.bin")
        val renderedPcm = File(workDir, "rendered_multi_48k.f32")
        val ext = if (hasVideo) "mp4" else (config.exportFormat.ext ?: SettingsManager.getAudioFormatExt(context))
        val outputFile = FileExportManager.resultFile(context, "khong_gian_3d_da_lop", ext)
        var committed = false

        DiagnosticLogger.info(
            component = TAG,
            event = "soundstage_multi_export_start",
            sessionId = taskId,
            fields = config.diagnosticFields() + mapOf("layer_count" to tracks.size, "has_video" to hasVideo, "ext" to ext),
        )

        MediaProcessingForegroundController.acquire(context, taskId, "Đang xuất Không gian 3D đa lớp")
        try {
            emit(ExportState.Progress(0.10f))
            if (sourceVideoUri != null) {
                val inputSaf = FFmpegKitConfig.getSafParameterForRead(context, sourceVideoUri)
                    ?: error("Không thể mở video nguồn")
                SpatialStorageBudget.requireFree(workDir, SpatialStorageBudget.uriBytes(context, sourceVideoUri) ?: 0L, "sao chép video")
                mediaEngine.materializeInput(inputSaf, localVideo)
                coroutineContext.ensureActive()
            }

            emit(ExportState.Progress(0.25f))
            val renderInputs = tracks.map { it.pcmFile }
            SpatialStorageBudget.requireFree(workDir, SpatialStorageBudget.exportBytes(renderInputs.maxOf { it.length() / 8L }, config.normalized().playbackSpeed) + (if (hasVideo) localVideo.length() * 2L else 0L), "xuất đa lớp")

            MediaProcessingForegroundController.update(context, taskId, "Đang render Không gian 3D đa lớp")
            try {
                renderOwned {
                    RealtimeSpatialBridge.renderMultiFiles(
                        inputPcmFiles = renderInputs,
                        layers = tracks.map { it.layer },
                        outputPcm = renderedPcm,
                        config = config,
                        sampleRate = 48_000,
                        frameSize = RealtimeSpatialBridge.DEFAULT_FRAME_SIZE,
                        flushTail = !hasVideo,
                    )
                }
            } catch (err: IllegalStateException) {
                if (cancelled.get()) throw CancellationException("Đã hủy xuất tệp", err)
                throw err
            }
            coroutineContext.ensureActive()

            emit(ExportState.Progress(0.75f))
            MediaProcessingForegroundController.update(context, taskId, "Đang đóng gói tệp Không gian 3D đa lớp")
            val speedChanged = kotlin.math.abs(config.normalized().playbackSpeed - 1.0f) > 0.005f
            val videoCodecArg = if (speedChanged) {
                val invSpeed = String.format(java.util.Locale.US, "%.5f", 1.0 / config.normalized().playbackSpeed.toDouble())
                "-vf \"setpts=$invSpeed*PTS\" -c:v mpeg4 -q:v 4 -pix_fmt yuv420p"
            } else {
                "-c:v copy"
            }
            val finalFilter = SpatialExportFilters.finalChain(buildSpeedPitchAudioFilter(config), ext)
            val codecArgs = SpatialExportFilters.codecArgs(ext, config.exportFormat.ffmpegArgs ?: SettingsManager.getAudioEncodingArgs(context))
            val encodeCmd = if (hasVideo) {
                "-y -i \"${localVideo.absolutePath}\" -f f32le -ar 48000 -ac 2 -i \"${renderedPcm.absolutePath}\" " +
                    "-map 0:v:0 -map 1:a:0 $videoCodecArg -af \"$finalFilter\" -c:a aac -b:a ${SettingsManager.getAudioBitrateInt(context) / 1000}k " +
                    "-shortest -movflags +faststart \"${outputFile.absolutePath}\""
            } else {
                "-y -f f32le -ar 48000 -ac 2 -i \"${renderedPcm.absolutePath}\" " +
                    "-af \"$finalFilter\" $codecArgs \"${outputFile.absolutePath}\""
            }
            val encodeResult = runFfmpeg(encodeCmd)
            require(ReturnCode.isSuccess(encodeResult) && outputFile.isFile && outputFile.length() > 0L) {
                "Không thể mã hóa tệp đầu ra đa lớp"
            }

            committed = true
            emit(ExportState.Progress(1f))
            emit(ExportState.Success(outputFile))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            MediaProcessingForegroundController.release(context, taskId, if (committed) "completed" else "aborted")
            try { workDir.deleteRecursively() } finally { MediaCachePins.unpin(workDir) }
            if (!committed) runCatching { outputFile.delete() }
        }
    }.flowOn(Dispatchers.IO).let { MediaResourceManager.coordinateOffline(context, "spatial_export", it) }


    fun exportMultiSpeakers(
        tracks: List<MultiLayerAudioPlayer.LoadedStemTrack>,
        poses: List<LayerSpatialPose>,
        config: SoundstageConfig,
    ): Flow<ExportState> = flow {
        val safeCount = minOf(tracks.size, poses.size, 6)
        require(safeCount > 0) { "Chưa có loa nào để xuất" }
        val safeTracks = tracks.take(safeCount)
        val safePoses = poses.take(safeCount)
        cancelled.set(false)
        val taskId = UUID.randomUUID().toString()
        val workDir = File(context.cacheDir, "soundstage_speakers_export_${System.currentTimeMillis()}_${taskId.take(6)}")
            .apply { mkdirs(); MediaCachePins.pin(this) }
        val renderedPcm = File(workDir, "rendered_speakers_48k.f32")
        val ext = config.exportFormat.ext ?: SettingsManager.getAudioFormatExt(context)
        val outputFile = FileExportManager.resultFile(context, "khong_gian_3d_nhieu_loa", ext)
        var committed = false

        MediaProcessingForegroundController.acquire(context, taskId, "Đang xuất Phòng nhiều loa 3D")
        try {
            emit(ExportState.Progress(0.15f))
            val renderInputs = safeTracks.map { it.pcmFile }
            SpatialStorageBudget.requireFree(workDir, SpatialStorageBudget.exportBytes(renderInputs.maxOf { it.length() / 8L }, config.normalized().playbackSpeed), "xuất nhiều loa")

            MediaProcessingForegroundController.update(context, taskId, "Đang render Phòng nhiều loa 3D")
            try {
                renderOwned {
                    RealtimeSpatialBridge.renderCustomObjects(
                        inputPcmFiles = renderInputs,
                        poses = safePoses,
                        outputPcm = renderedPcm,
                        config = config,
                        sampleRate = 48_000,
                        frameSize = RealtimeSpatialBridge.DEFAULT_FRAME_SIZE,
                        flushTail = true,
                    )
                }
            } catch (err: IllegalStateException) {
                if (cancelled.get()) throw CancellationException("Đã hủy xuất tệp", err)
                throw err
            }
            coroutineContext.ensureActive()

            emit(ExportState.Progress(0.75f))
            MediaProcessingForegroundController.update(context, taskId, "Đang đóng gói tệp Phòng nhiều loa 3D")
            val finalFilter = SpatialExportFilters.finalChain(buildSpeedPitchAudioFilter(config), ext)
            val codecArgs = SpatialExportFilters.codecArgs(ext, config.exportFormat.ffmpegArgs ?: SettingsManager.getAudioEncodingArgs(context))
            val encodeCmd = "-y -f f32le -ar 48000 -ac 2 -i \"${renderedPcm.absolutePath}\" " +
                "-af \"$finalFilter\" $codecArgs \"${outputFile.absolutePath}\""
            val encodeResult = runFfmpeg(encodeCmd)
            require(ReturnCode.isSuccess(encodeResult) && outputFile.isFile && outputFile.length() > 0L) {
                "Không thể mã hóa tệp đầu ra nhiều loa"
            }

            committed = true
            emit(ExportState.Progress(1f))
            emit(ExportState.Success(outputFile))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } finally {
            MediaProcessingForegroundController.release(context, taskId, if (committed) "completed" else "aborted")
            try { workDir.deleteRecursively() } finally { MediaCachePins.unpin(workDir) }
            if (!committed) runCatching { outputFile.delete() }
        }
    }.flowOn(Dispatchers.IO).let { MediaResourceManager.coordinateOffline(context, "spatial_export", it) }

    private suspend fun runFfmpeg(command: String): ReturnCode =
        suspendCancellableCoroutine { continuation ->
            val terminal = AtomicBoolean(false)
            val idHolder = AtomicLong(-1L)
            continuation.invokeOnCancellation {
                if (terminal.compareAndSet(false, true)) {
                    val id = idHolder.get()
                    if (id >= 0L) {
                        activeSessionId.compareAndSet(id, -1L)
                        FFmpegKit.cancel(id)
                    }
                }
            }
            val session = FFmpegKit.executeAsync(
                command,
                { completed ->
                    activeSessionId.compareAndSet(completed.sessionId, -1L)
                    if (terminal.compareAndSet(false, true)) {
                        continuation.resumeWith(Result.success(completed.returnCode))
                    }
                },
                null,
                null,
            )
            idHolder.set(session.sessionId)
            activeSessionId.set(session.sessionId)
            if (terminal.get()) {
                activeSessionId.compareAndSet(session.sessionId, -1L)
                FFmpegKit.cancel(session.sessionId)
            }
        }




    private fun probeAudioChannels(file: File): Int {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                val mime = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
                if (mime.startsWith("audio/") && fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT)) {
                    return fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                }
            }
            2
        } catch (_: Exception) {
            2
        } finally {
            runCatching { extractor.release() }
        }
    }

    companion object {
        private const val TAG = "SoundstageExporter"

        internal fun buildSpeedPitchAudioFilter(config: SoundstageConfig): String? {
            val v = config.normalized()
            val speed = v.playbackSpeed.toDouble()
            val pitch = v.pitchFactor().toDouble()
            if (kotlin.math.abs(speed - 1.0) < 0.005 && kotlin.math.abs(pitch - 1.0) < 0.003) {
                return null
            }
            // Normalize source rate before changing pitch; asetrate assumes 48 kHz.
            val filters = mutableListOf("aresample=48000")
            val pitchedRate = kotlin.math.round(48_000.0 * pitch).toInt().coerceAtLeast(8_000)
            filters += "asetrate=$pitchedRate"
            filters += "aresample=48000"
            var remaining = (speed / pitch).coerceIn(0.25, 4.0)
            while (remaining > 2.0) {
                filters += "atempo=2.0"
                remaining /= 2.0
            }
            while (remaining < 0.5) {
                filters += "atempo=0.5"
                remaining /= 0.5
            }
            if (kotlin.math.abs(remaining - 1.0) > 0.0005) {
                filters += "atempo=${String.format(java.util.Locale.US, "%.5f", remaining)}"
            }
            return filters.joinToString(",")
        }
    }
}
