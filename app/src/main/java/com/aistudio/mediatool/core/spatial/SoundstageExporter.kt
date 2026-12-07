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
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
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

    private suspend fun <T> renderOwned(block: () -> T): T = coroutineScope {
        val owner = checkNotNull(coroutineContext[Job])
        synchronized(nativeRenderLock) {
            owner.ensureActive()
            if (cancelled.get()) throw CancellationException("Đã hủy xuất tệp")
            check(!nativeRenderActive) { "Đang render một tác vụ khác" }
            // Reset before publication, not in the subsequent native bridge call.
            RealtimeSpatialBridge.prepareRenderCancellation()
            nativeRenderActive = true
        }
        val watcher = launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
            try { awaitCancellation() } finally {
                if (!owner.isActive) cancelOwnedNativeRender()
            }
        }
        try {
            owner.ensureActive()
            block().also {
                owner.ensureActive()
                if (cancelled.get()) throw CancellationException("Đã hủy xuất tệp")
            }
        } finally {
            synchronized(nativeRenderLock) { nativeRenderActive = false }
            watcher.cancel()
        }
    }

    fun cancel() {
        cancelled.set(true)
        cancelOwnedNativeRender()
        val id = activeSessionId.get()
        if (id >= 0L) runCatching { FFmpegKit.cancel(id) }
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
        val decodedPcm = File(workDir, "decoded_native.f32")
        val renderedPcm = File(workDir, "rendered_native.f32")
        val audioFormat = SpatialExportFilters.resolveFormat(config.exportFormat, SettingsManager.getAudioOutputFormat(context))
        val bitrate = SettingsManager.getAudioBitrateInt(context)
        val ext = if (hasVideo) "mp4" else audioFormat.extension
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
            if (config.mode == SoundstageMode.BRIR_ROOM) check(brirPath != null) { "Không tìm thấy BRIR đã chọn." }
            HrtfSelection.requireUsable(if (brirPath == null) config.customSofaPath else null)
            val sourceFormat = probeSpatialInput(localSource)
            val decodeChannels = sourceFormat.engineChannels
            val renderRate = sourceFormat.sampleRate
            val fullBrir = brirPath?.let { BrirRoomStore.readWavInfo(File(it)) }
            fullBrir?.requireAdmission(context, renderRate, RealtimeSpatialBridge.DEFAULT_FRAME_SIZE)
            val tailSeconds = maxOf(31, fullBrir?.let { 2 * ((it.frames + it.sampleRate - 1) / it.sampleRate).toInt() + 2 } ?: 0)
            // Keep the source PCM unchanged for spatialization, as in the current live pipeline.
            // Tempo/pitch is applied to the final stereo mix at encoding time.
            val sourceDuration = SpatialStorageBudget.durationMs(localSource)
            val estimatedFrames = sourceDuration?.let { Math.addExact(Math.multiplyExact(it, renderRate.toLong()), 999L) / 1_000L } ?: 0L
            val exportBytes = SpatialStorageBudget.exportBytes(estimatedFrames, config.normalized().playbackSpeed, tailSeconds = tailSeconds, sampleRate = renderRate)
            val videoBytes = if (hasVideo) localSource.length() * 2L else 0L
            SpatialStorageBudget.requireFree(workDir, exportBytes + videoBytes, "xuất Không gian 3D")
            // A FIFO writer can block forever if HRTF/BRIR native initialization
            // fails before the reader opens, or if FFmpeg fails before opening
            // the writer. Stage exact Float32 PCM on disk instead. No resampling
            // or precision change compared to the previous decoder command.
            SpatialStorageBudget.requireFree(workDir, Math.addExact(Math.addExact(exportBytes, videoBytes),
                SpatialStorageBudget.framesBytes(estimatedFrames, decodeChannels)), "giải mã và xuất Không gian 3D")
            emit(ExportState.Progress(0.35f))
            MediaProcessingForegroundController.update(context, taskId, "Đang giải mã PCM Float32")
            val decodeCmd = "-y -i \"${localSource.absolutePath}\" -map 0:a:0? -vn " +
                "${sourceFormat.ffmpegDecodeArgs()} -c:a pcm_f32le -f f32le \"${decodedPcm.absolutePath}\""
            val decodeResult = runFfmpeg(decodeCmd)
            val frameBytes = decodeChannels * 4L
            require(ReturnCode.isSuccess(decodeResult) && decodedPcm.isFile &&
                decodedPcm.length() >= frameBytes && decodedPcm.length() % frameBytes == 0L) {
                "Không thể giải mã đầy đủ tệp nguồn"
            }
            coroutineContext.ensureActive()
            // Recheck with measured frame count (metadata can be absent or wrong).
            val actualFrames = decodedPcm.length() / frameBytes
            SpatialStorageBudget.requireFree(workDir, Math.addExact(
                SpatialStorageBudget.exportBytes(actualFrames, config.normalized().playbackSpeed, tailSeconds = tailSeconds, sampleRate = renderRate), videoBytes),
                "render Không gian 3D")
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
                        channelMask = sourceFormat.channelMask ?: 0,
                        sampleRate = renderRate,
                        frameSize = RealtimeSpatialBridge.DEFAULT_FRAME_SIZE,
                        flushTail = !hasVideo || fullBrir != null,
                        resetCancellation = false,
                    )
                }
            } catch (err: IllegalStateException) {
                if (cancelled.get()) throw CancellationException("Đã hủy xuất tệp", err)
                throw err
            } finally { decodedPcm.delete() }
            coroutineContext.ensureActive()

            emit(ExportState.Progress(0.80f))
            MediaProcessingForegroundController.update(context, taskId, "Đang đóng gói tệp Không gian 3D")
            val speedChanged = kotlin.math.abs(config.normalized().playbackSpeed - 1.0f) > 0.005f
            // BRIR video keeps the real decay after picture EOF. Clone the final
            // frame until the rendered audio stream ends, rather than truncate it.
            val videoCodecArg = if (hasVideo && fullBrir != null) {
                val invSpeed = String.format(java.util.Locale.US, "%.5f", 1.0 / config.normalized().playbackSpeed.toDouble())
                val filter = (if (speedChanged) "setpts=$invSpeed*PTS," else "") + "tpad=stop_mode=clone:stop=-1"
                "-vf \"$filter\" -c:v mpeg4 -q:v 4 -pix_fmt yuv420p"
            } else if (speedChanged) {
                val invSpeed = String.format(java.util.Locale.US, "%.5f", 1.0 / config.normalized().playbackSpeed.toDouble())
                "-vf \"setpts=$invSpeed*PTS\" -c:v mpeg4 -q:v 4 -pix_fmt yuv420p"
            } else {
                "-c:v copy"
            }
            val finalFilter = SpatialExportFilters.finalChain(buildSpeedPitchAudioFilter(config, renderRate), if (hasVideo) com.aistudio.mediatool.core.media.AudioOutputFormat.M4A else audioFormat, renderRate)
            val codecArgs = SpatialExportFilters.codecArgs(config.exportFormat,audioFormat,bitrate)
            val encodeCmd = if (hasVideo) {
                "-y -i \"${localSource.absolutePath}\" -f f32le -ar $renderRate -ac 2 -i \"${renderedPcm.absolutePath}\" " +
                    "-map 0:v:0 -map 1:a:0 $videoCodecArg -af \"$finalFilter\" -c:a aac -b:a ${bitrate / 1000}k " +
                    "-shortest -movflags +faststart \"${outputFile.absolutePath}\""
            } else {
                "-y -f f32le -ar $renderRate -ac 2 -i \"${renderedPcm.absolutePath}\" " +
                    "-af \"$finalFilter\" $codecArgs \"${outputFile.absolutePath}\""
            }
            val encodeResult = runFfmpeg(encodeCmd)
            require(ReturnCode.isSuccess(encodeResult) && outputFile.isFile && outputFile.length() > 0L) {
                "Không thể mã hóa tệp đầu ra"
            }

            coroutineContext.ensureActive()
            if (cancelled.get()) throw CancellationException("Đã hủy xuất tệp")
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
        MediaCachePins.retainFiles(tracks.map { it.pcmFile }).use {
        require(tracks.all { it.frames > 0L && it.pcmFile.length() == Math.multiplyExact(it.frames, 8L) }) {
            "Dữ liệu PCM đa lớp không đầy đủ; không xuất tệp thiếu âm thanh."
        }
        val hasVideo = sourceVideoUri != null
        cancelled.set(false)
        val taskId = UUID.randomUUID().toString()
        val workDir = File(context.cacheDir, "soundstage_multi_export_${System.currentTimeMillis()}_${taskId.take(6)}")
            .apply { mkdirs(); MediaCachePins.pin(this) }
        val localVideo = File(workDir, "source_video.bin")
        val renderedPcm = File(workDir, "rendered_multi_48k.f32")
        val audioFormat = SpatialExportFilters.resolveFormat(config.exportFormat, SettingsManager.getAudioOutputFormat(context))
        val bitrate = SettingsManager.getAudioBitrateInt(context)
        val ext = if (hasVideo) "mp4" else audioFormat.extension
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
            val renderRate = tracks.first().sampleRate.coerceIn(8_000, 192_000)
            val renderInputs = tracks.map { it.pcmFile }
            SpatialStorageBudget.requireFree(workDir, SpatialStorageBudget.exportBytes(renderInputs.maxOf { it.length() / 8L }, config.normalized().playbackSpeed, sampleRate = renderRate) + (if (hasVideo) localVideo.length() * 2L else 0L), "xuất đa lớp")

            MediaProcessingForegroundController.update(context, taskId, "Đang render Không gian 3D đa lớp")
            try {
                renderOwned {
                    RealtimeSpatialBridge.renderMultiFiles(
                        inputPcmFiles = renderInputs,
                        layers = tracks.map { it.layer },
                        outputPcm = renderedPcm,
                        config = config,
                        sampleRate = renderRate,
                        frameSize = RealtimeSpatialBridge.DEFAULT_FRAME_SIZE,
                        flushTail = !hasVideo,
                        resetCancellation = false,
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
            val finalFilter = SpatialExportFilters.finalChain(buildSpeedPitchAudioFilter(config, renderRate), if (hasVideo) com.aistudio.mediatool.core.media.AudioOutputFormat.M4A else audioFormat, renderRate)
            val codecArgs = SpatialExportFilters.codecArgs(config.exportFormat,audioFormat,bitrate)
            val encodeCmd = if (hasVideo) {
                "-y -i \"${localVideo.absolutePath}\" -f f32le -ar $renderRate -ac 2 -i \"${renderedPcm.absolutePath}\" " +
                    "-map 0:v:0 -map 1:a:0 $videoCodecArg -af \"$finalFilter\" -c:a aac -b:a ${bitrate / 1000}k " +
                    "-shortest -movflags +faststart \"${outputFile.absolutePath}\""
            } else {
                "-y -f f32le -ar $renderRate -ac 2 -i \"${renderedPcm.absolutePath}\" " +
                    "-af \"$finalFilter\" $codecArgs \"${outputFile.absolutePath}\""
            }
            val encodeResult = runFfmpeg(encodeCmd)
            require(ReturnCode.isSuccess(encodeResult) && outputFile.isFile && outputFile.length() > 0L) {
                "Không thể mã hóa tệp đầu ra đa lớp"
            }

            coroutineContext.ensureActive()
            if (cancelled.get()) throw CancellationException("Đã hủy xuất tệp")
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
        }
    }.flowOn(Dispatchers.IO).let { MediaResourceManager.coordinateOffline(context, "spatial_export", it) }


    fun exportMultiSpeakers(
        tracks: List<MultiLayerAudioPlayer.LoadedStemTrack>,
        poses: List<LayerSpatialPose>,
        config: SoundstageConfig,
    ): Flow<ExportState> = flow {
        require(tracks.size in 1..6 && tracks.size == poses.size) {
            "Danh sách loa chưa đồng bộ; hãy nạp lại trước khi xuất."
        }
        val safeTracks = tracks
        val safePoses = poses
        MediaCachePins.retainFiles(safeTracks.map { it.pcmFile }).use {
        require(safeTracks.all { it.frames > 0L && it.pcmFile.length() == Math.multiplyExact(it.frames, 8L) }) {
            "Dữ liệu PCM của loa không đầy đủ; không xuất tệp thiếu âm thanh."
        }
        cancelled.set(false)
        val taskId = UUID.randomUUID().toString()
        val workDir = File(context.cacheDir, "soundstage_speakers_export_${System.currentTimeMillis()}_${taskId.take(6)}")
            .apply { mkdirs(); MediaCachePins.pin(this) }
        val renderedPcm = File(workDir, "rendered_speakers_48k.f32")
        val audioFormat = SpatialExportFilters.resolveFormat(config.exportFormat, SettingsManager.getAudioOutputFormat(context))
        val bitrate = SettingsManager.getAudioBitrateInt(context)
        val ext = audioFormat.extension
        val outputFile = FileExportManager.resultFile(context, "khong_gian_3d_nhieu_loa", ext)
        var committed = false

        MediaProcessingForegroundController.acquire(context, taskId, "Đang xuất Phòng nhiều loa 3D")
        try {
            emit(ExportState.Progress(0.15f))
            val renderRate = safeTracks.first().sampleRate.coerceIn(8_000, 192_000)
            val renderInputs = safeTracks.map { it.pcmFile }
            SpatialStorageBudget.requireFree(workDir, SpatialStorageBudget.exportBytes(renderInputs.maxOf { it.length() / 8L }, config.normalized().playbackSpeed, sampleRate = renderRate), "xuất nhiều loa")

            MediaProcessingForegroundController.update(context, taskId, "Đang render Phòng nhiều loa 3D")
            try {
                renderOwned {
                    RealtimeSpatialBridge.renderCustomObjects(
                        inputPcmFiles = renderInputs,
                        poses = safePoses,
                        outputPcm = renderedPcm,
                        config = config,
                        sampleRate = renderRate,
                        frameSize = RealtimeSpatialBridge.DEFAULT_FRAME_SIZE,
                        flushTail = true,
                        resetCancellation = false,
                    )
                }
            } catch (err: IllegalStateException) {
                if (cancelled.get()) throw CancellationException("Đã hủy xuất tệp", err)
                throw err
            }
            coroutineContext.ensureActive()

            emit(ExportState.Progress(0.75f))
            MediaProcessingForegroundController.update(context, taskId, "Đang đóng gói tệp Phòng nhiều loa 3D")
            val finalFilter = SpatialExportFilters.finalChain(buildSpeedPitchAudioFilter(config, renderRate), audioFormat, renderRate)
            val codecArgs = SpatialExportFilters.codecArgs(config.exportFormat,audioFormat,bitrate)
            val encodeCmd = "-y -f f32le -ar $renderRate -ac 2 -i \"${renderedPcm.absolutePath}\" " +
                "-af \"$finalFilter\" $codecArgs \"${outputFile.absolutePath}\""
            val encodeResult = runFfmpeg(encodeCmd)
            require(ReturnCode.isSuccess(encodeResult) && outputFile.isFile && outputFile.length() > 0L) {
                "Không thể mã hóa tệp đầu ra nhiều loa"
            }

            coroutineContext.ensureActive()
            if (cancelled.get()) throw CancellationException("Đã hủy xuất tệp")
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
        }
    }.flowOn(Dispatchers.IO).let { MediaResourceManager.coordinateOffline(context, "spatial_export", it) }

    private suspend fun runFfmpeg(command: String): ReturnCode {
        coroutineContext.ensureActive()
        if (cancelled.get()) throw CancellationException("Đã hủy xuất tệp")
        val result = com.aistudio.mediatool.core.media.OwnedFfmpeg.execute(command, activeSessionId).returnCode
        coroutineContext.ensureActive()
        if (cancelled.get()) throw CancellationException("Đã hủy xuất tệp")
        return result
    }

    private fun probeSpatialInput(file: File): SpatialInputFormat {
        val extractor = MediaExtractor()
        try {
            extractor.setDataSource(file.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                if (fmt.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")) {
                    require(fmt.containsKey(MediaFormat.KEY_CHANNEL_COUNT) && fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)) {
                        "Không xác định được định dạng PCM của nguồn; không tự suy đoán số kênh hoặc tần số lấy mẫu."
                    }
                    SpatialInputFormat.requireKnownLayout(fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
                        if (fmt.containsKey(MediaFormat.KEY_CHANNEL_MASK)) fmt.getInteger(MediaFormat.KEY_CHANNEL_MASK) else null)
                    return SpatialInputFormat(
                        sampleRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE),
                        channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT),
                        channelMask = if (fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT) > 2 && fmt.containsKey(MediaFormat.KEY_CHANNEL_MASK)) fmt.getInteger(MediaFormat.KEY_CHANNEL_MASK) else null,
                    )
                }
            }
            error("Không tìm thấy luồng âm thanh tương thích để nghe thử và xuất.")
        } finally {
            runCatching { extractor.release() }
        }
    }

    companion object {
        private const val TAG = "SoundstageExporter"

        internal fun buildSpeedPitchAudioFilter(config: SoundstageConfig, renderRate: Int = 48000): String? {
            val v = config.normalized()
            val speed = v.playbackSpeed.toDouble()
            val pitch = v.pitchFactor().toDouble()
            if (kotlin.math.abs(speed - 1.0) < 0.005 && kotlin.math.abs(pitch - 1.0) < 0.003) {
                return null
            }
            require(renderRate in 8000..192000)
            val filters = mutableListOf("aresample=$renderRate")
            val pitchedRate = kotlin.math.round(renderRate * pitch).toInt()
            filters += "asetrate=$pitchedRate"
            filters += "aresample=$renderRate"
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
