package com.aistudio.mediatool.core.spatial.environment

import android.content.Context
import com.aistudio.mediatool.core.FileExportManager
import com.aistudio.mediatool.core.MediaResourceManager
import com.aistudio.mediatool.core.MediaCachePins
import com.aistudio.mediatool.core.SpatialStorageBudget
import com.aistudio.mediatool.core.spatial.HeadphoneEqProfile
import com.aistudio.mediatool.core.spatial.SpatialExportFilters
import com.aistudio.mediatool.core.spatial.SoundstageExportFormat
import com.aistudio.mediatool.core.SettingsManager
import com.arthenica.ffmpegkit.ReturnCode
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * Offline renderer for Mode #5 (`Môi trường 3D`).
 * Captures the exact 3D Steam Audio mix heard at [listenerPose] from all active [devices],
 * including directional ray-traced reflections and the natural room reverb tail, then encodes
 * and saves to the user's default MediaTool output folder with an optional custom file name.
 */
object EnvironmentAudioExporter {

    private const val SAMPLE_RATE = EnvironmentAudioPlayer.SAMPLE_RATE
    private const val FRAME_SIZE = 512
    private const val BLOCK_FRAMES = FRAME_SIZE

    data class ExportResult(
        val savedDisplayName: String,
        val outputPathOrUri: String,
    )

    suspend fun exportFromListenerPose(
        context: Context,
        preset: SavedEnvironmentPreset,
        listenerPose: ListenerPose,
        devices: List<EnvironmentAudioPlayer.PlacedAudioDevice>,
        customFileName: String?,
        simulationOptions: EnvironmentSimulationOptions = EnvironmentSimulationOptions(
            qualityTier = EnvironmentQualityTier.HIGH_FIDELITY,
        ),
        sofaHrtfPath: String? = null,
        headphoneEq: HeadphoneEqProfile? = null,
        exportFormat: SoundstageExportFormat = SoundstageExportFormat.DEFAULT,
        simulationThreads: Int = 2,
        dspThreads: Int = 2,
        onProgress: (Float) -> Unit = {},
    ): Result<ExportResult> = withContext(Dispatchers.IO) {
        val lease = MediaResourceManager.acquireOffline(context, "steam_audio_export")
        try {
        runCatching {
            val audible = EnvironmentMixPolicy.forExport(devices)
            if (audible.isEmpty()) {
                error("Không có loa nào để lưu.")
            }

            MediaCachePins.retainFiles(audible.map { it.pcmFile }).use {
            val maxFrames = audible.maxOf { it.totalFrames }
            val loopSeams = audible.map { dev -> dev.loopSeam ?: EnvironmentLoopSeam.read(listOf(dev.pcmFile), dev.totalFrames, SAMPLE_RATE).single() }
            val plan = EnvironmentReflectionPlan.resolve(preset.toEnvironmentConfig(), simulationOptions)
            val tailWatchdogSec = plan.drainWatchdogSec
            SpatialStorageBudget.requireFree(context.cacheDir, SpatialStorageBudget.exportBytes(maxFrames, 1f, tailWatchdogSec + 1), "xuất môi trường 3D")

            if (simulationOptions.qualityTier.fullConvolution || simulationOptions.longRoomIr) {
                EnvironmentQualityAdmission.requireSwitchMemory(context, simulationOptions.qualityTier, audible.size, plan.capacitySec)
            }
            val bridge = SteamAudioEnvironmentBridge.create(
                sampleRate = SAMPLE_RATE,
                frameSize = FRAME_SIZE,
                maxSources = audible.size, // Same quality, compact indices for sources actually exported.
                maxOrder = simulationOptions.qualityTier.reflectionCapacityOrder,
                maxDurationSec = plan.capacitySec, // identical room-derived capacity as live
                sofaPath = sofaHrtfPath,
                qualityTier = simulationOptions.qualityTier,
                simulationThreads = simulationThreads,
                dspThreads = dspThreads,
            ) ?: error("Không khởi tạo được Steam Audio/HRTF đã chọn để xuất tệp.")

            val tempDir = File(context.cacheDir, "env_export_${UUID.randomUUID().toString().take(8)}").apply {
                mkdirs()
                MediaCachePins.pin(this)
            }
            val rawPcm = File(tempDir, "render.f32")
            val audioFormat = SpatialExportFilters.resolveFormat(exportFormat, SettingsManager.getAudioOutputFormat(context))
            val bitrate = SettingsManager.getAudioBitrateInt(context)
            val ext = audioFormat.extension
            val defaultBaseName = preset.name.ifBlank { "moi_truong_3d" }
            val encodedFile = File(tempDir, "encoded.$ext")

            val readers = arrayOfNulls<RandomAccessFile>(audible.size)
            val cursors = LongArray(audible.size)

            try {
                val safePreset = preset.normalized()
                val dims = RoomDimensions(safePreset.widthX, safePreset.lengthY, safePreset.heightZ)
                val safeOptions = EnvironmentMixPolicy.options(simulationOptions)
                val baseConfig = safePreset.toEnvironmentConfig().copy(
                    listener = listenerPose.clampedTo(dims),
                    options = safeOptions,
                    sources = emptyList(),
                )
                headphoneEq?.let { bridge.setHeadphoneEq(it) }
                check(bridge.applyConfig(baseConfig, runSync = false, plan = plan)) { "Không áp dụng được cấu hình môi trường 3D" }
                for (i in audible.indices) {
                    bridge.updateSource(
                        EnvironmentSource(
                            index = i,
                            label = "Loa ${i + 1}",
                            x = 0f,
                            y = 0f,
                            z = 1.4f,
                            gain = 0f,
                            active = false,
                        ),
                    )
                }
                for ((slot, dev) in audible.withIndex()) {
                    val reader = RandomAccessFile(dev.pcmFile, "r")
                    readers[slot] = reader
                    check(reader.length() == Math.multiplyExact(dev.totalFrames, 4L)) {
                        "Dữ liệu PCM của loa không đầy đủ; không xuất tệp thiếu âm thanh."
                    }
                    bridge.updateSource(EnvironmentMixPolicy.source(dev, slot, true, dims))
                }
                bridge.runSimulationSync()
                val tier = safeOptions.qualityTier
                check(bridge.isFullConvolution() == tier.fullConvolution) { "Sai thuật toán phản xạ đã chọn." }
                for (slot in audible.indices) {
                    val field = checkNotNull(bridge.readAmbisonicsDiagnostics(slot))
                    check(field.activeOrder == tier.ambisonicsOrder && field.capacityChannels == tier.reflectionCapacityChannels) {
                        "Không tạo được độ phân giải không gian đã chọn."
                    }
                    if (safeOptions.enableReflections) check(field.simulatedChannels == tier.ambisonicsChannels &&
                        field.irFrames >= kotlin.math.ceil(plan.durationSec * SAMPLE_RATE).toInt()) {
                        "Mô phỏng phản xạ chưa đủ kênh hoặc độ dài; không xuất tệp chất lượng thấp hơn."
                    }
                }
                currentCoroutineContext().ensureActive()

                // Query actual native latency, and drain the SDK's real effect state.
                val latencyFrames = bridge.processingLatencyFrames().toLong()
                val tailLimit = maxFrames + SAMPLE_RATE.toLong() * tailWatchdogSec
                var skipped = 0L
                var writtenFrames = 0L
                BufferedOutputStream(FileOutputStream(rawPcm), 65536).use { out ->

                    val planarIn = FloatArray(audible.size * BLOCK_FRAMES)
                    val stereoOut = FloatArray(BLOCK_FRAMES * 2)
                    val rawReadBytes = ByteArray(BLOCK_FRAMES * 4)
                    val readBuf = ByteBuffer.wrap(rawReadBytes).order(ByteOrder.LITTLE_ENDIAN)
                    val floatBytes = ByteArray(BLOCK_FRAMES * 8)
                    val floatBuf = ByteBuffer.wrap(floatBytes).order(ByteOrder.LITTLE_ENDIAN)
                    fun writeBlock() {
                        val start = minOf(BLOCK_FRAMES.toLong(), latencyFrames - skipped).toInt()
                        skipped += start
                        val count = BLOCK_FRAMES - start
                        floatBuf.clear()
                        for (i in start * 2 until (start + count) * 2) {
                            val s = stereoOut[i]
                            check(s.isFinite() && kotlin.math.abs(s) <= 1.000001f) { "Tín hiệu render 3D không hợp lệ." }
                            floatBuf.putFloat(s)
                        }
                        out.write(floatBytes, 0, count * 8)
                        writtenFrames += count
                    }

                    var rendered = 0L
                    var nextDiskCheck = 0L
                    while (rendered < maxFrames) {
                        if (rendered >= nextDiskCheck) {
                            SpatialStorageBudget.requireFree(tempDir)
                            nextDiskCheck = rendered + SAMPLE_RATE * 5L
                        }
                        currentCoroutineContext().ensureActive()
                        val chunk = minOf(BLOCK_FRAMES.toLong(), maxFrames - rendered).toInt()
                        java.util.Arrays.fill(planarIn, 0f)

                        for ((slot, dev) in audible.withIndex()) {
                            val reader = checkNotNull(readers[slot])
                            var written = 0
                            val baseOffset = slot * BLOCK_FRAMES
                            while (written < chunk) {
                                val remain = dev.totalFrames - cursors[slot]
                                if (remain <= 0) {
                                    if (dev.looping) {
                                        cursors[slot] = 0L
                                        reader.seek(0L)
                                        continue
                                    } else {
                                        break
                                    }
                                }
                                val toRead = minOf((chunk - written).toLong(), remain).toInt()
                                reader.readFully(rawReadBytes, 0, toRead * 4)
                                val readFrames = toRead
                                readBuf.position(0)
                                for (i in 0 until readFrames) {
                                    val sample = readBuf.float
                                    check(sample.isFinite()) { "Tệp PCM nguồn chứa mẫu không hợp lệ." }
                                    planarIn[baseOffset + written + i] = sample
                                }
                                if (dev.looping) {
                                    val cursor = cursors[slot]
                                    val cycleStart = rendered + written - cursor
                                    loopSeams[slot].apply(planarIn, baseOffset + written, readFrames, cursor,
                                        headWrap = cycleStart > 0, tailWrap = dev.totalFrames < maxFrames - cycleStart)
                                }
                                cursors[slot] += readFrames.toLong()
                                written += readFrames
                            }
                        }

                        check(bridge.processMultiSourcePlanar(planarIn, audible.size, stereoOut, BLOCK_FRAMES)) {
                            "Lỗi render âm thanh môi trường 3D"
                        }
                        writeBlock()
                        rendered += chunk
                        onProgress((0.85f * rendered.toFloat() / maxFrames.toFloat()).coerceIn(0f, 0.85f))
                    }

                    // Preserve the full final padded block, then drain every DSP stage.
                    while (writtenFrames < maxFrames || bridge.hasPendingTail()) {
                        currentCoroutineContext().ensureActive()
                        check(writtenFrames < tailLimit) { "Đuôi vang chưa kết thúc sau $tailWatchdogSec giây; không xuất tệp bị cắt." }
                        if (writtenFrames >= nextDiskCheck) {
                            SpatialStorageBudget.requireFree(tempDir)
                            nextDiskCheck = writtenFrames + SAMPLE_RATE * 5L
                        }
                        check(bridge.processTail(stereoOut, BLOCK_FRAMES)) { "Lỗi xả đuôi vang môi trường 3D" }
                        writeBlock()
                        onProgress(0.85f)
                    }
                    onProgress(0.90f)
                    out.flush()
                }

                currentCoroutineContext().ensureActive()
                // Identical format/bit depth and peak guard as the other spatial modes.
                // Float32 output bypasses integer dither; lossless codecs have no bitrate flag.
                val codec = SpatialExportFilters.codecArgs(exportFormat, audioFormat, bitrate)
                val finalFilter = SpatialExportFilters.finalChain(null, audioFormat)
                val cmd = "-y -f f32le -ar $SAMPLE_RATE -ac 2 -i \"${rawPcm.absolutePath}\" -af \"$finalFilter\" $codec \"${encodedFile.absolutePath}\""
                val session = com.aistudio.mediatool.core.media.OwnedFfmpeg.execute(cmd)
                check(ReturnCode.isSuccess(session.returnCode) && encodedFile.isFile && encodedFile.length() > 0L) {
                    "Không mã hóa được tệp âm thanh xuất ra."
                }
                val targetFile = encodedFile

                currentCoroutineContext().ensureActive()
                onProgress(0.95f)
                val rawName = customFileName?.trim()?.takeIf { it.isNotEmpty() } ?: defaultBaseName
                val finalName = FileExportManager.buildSaveFileName(rawName = rawName, extension = ext)
                val savedUri = FileExportManager.saveToDefaultLocation(
                    context = context,
                    source = targetFile,
                    customFileName = finalName,
                )
                onProgress(1.0f)
                ExportResult(savedDisplayName = finalName, outputPathOrUri = savedUri.toString())
            } finally {
                for (i in readers.indices) {
                    runCatching { readers[i]?.close() }
                }
                bridge.close()
                runCatching { tempDir.deleteRecursively() }
                MediaCachePins.unpin(tempDir)
            }
            }
        }.onFailure { err ->
            if (err is CancellationException) throw err
        }
        } finally { lease.close() }
    }

}
