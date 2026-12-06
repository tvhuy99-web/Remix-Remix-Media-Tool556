package com.aistudio.mediatool.core.spatial.environment

import android.content.Context
import com.aistudio.mediatool.core.FileExportManager
import com.aistudio.mediatool.core.spatial.HeadphoneEqProfile
import com.aistudio.mediatool.core.SettingsManager
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Random
import java.util.UUID
import kotlin.math.round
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
    private const val BLOCK_FRAMES = 2048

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
        onProgress: (Float) -> Unit = {},
    ): Result<ExportResult> = withContext(Dispatchers.IO) {
        runCatching {
            val unmuted = devices.filter { !it.muted && it.totalFrames > 0L }
            val playingUnmuted = unmuted.filter { it.isPlaying }
            val candidates = if (playingUnmuted.isNotEmpty()) playingUnmuted else unmuted
            val anySolo = candidates.any { it.solo }
            val audible = if (anySolo) candidates.filter { it.solo } else candidates
            if (audible.isEmpty()) {
                error("Không có loa nào để lưu.")
            }

            val maxFrames = audible.maxOf { it.totalFrames }

            val bridge = SteamAudioEnvironmentBridge.create(
                sampleRate = SAMPLE_RATE,
                frameSize = FRAME_SIZE,
                maxSources = EnvironmentAudioPlayer.MAX_DEVICES,
                maxOrder = 2,
                maxDurationSec = 4.0f,
                sofaPath = sofaHrtfPath,
            ) ?: error("Không khởi tạo được lõi Steam Audio để xuất tệp.")

            val tempDir = File(context.cacheDir, "env_export_${UUID.randomUUID().toString().take(8)}").apply {
                mkdirs()
            }
            val rawWav = File(tempDir, "render.wav")
            val ext = SettingsManager.getAudioFormatExt(context)
            val defaultBaseName = preset.name.ifBlank { "moi_truong_3d" }
            val encodedFile = File(tempDir, "encoded.$ext")

            val readers = arrayOfNulls<RandomAccessFile>(EnvironmentAudioPlayer.MAX_DEVICES)
            val cursors = LongArray(EnvironmentAudioPlayer.MAX_DEVICES)

            try {
                val safePreset = preset.normalized()
                val dims = RoomDimensions(safePreset.widthX, safePreset.lengthY, safePreset.heightZ)
                val safeOptions = simulationOptions.copy(
                    directMix = simulationOptions.directMix.coerceIn(0.5f, 1.5f),
                    reflectionsMix = simulationOptions.reflectionsMix.coerceIn(0.0f, 1.5f),
                    enableReflections = simulationOptions.reflectionsMix > 0.001f,
                )
                val baseConfig = safePreset.toEnvironmentConfig().copy(
                    listener = listenerPose.clampedTo(dims),
                    options = safeOptions,
                )
                headphoneEq?.let { bridge.setHeadphoneEq(it) }
                bridge.applyConfig(baseConfig, runSync = false)
                for (i in 0 until EnvironmentAudioPlayer.MAX_DEVICES) {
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
                for (dev in audible) {
                    readers[dev.slotIndex] = RandomAccessFile(dev.pcmFile, "r")
                    bridge.updateSource(
                        EnvironmentSource(
                            index = dev.slotIndex,
                            label = dev.displayName,
                            x = dev.x,
                            y = dev.y,
                            z = dev.z,
                            radiusM = dev.radiusM,
                            gain = dev.gain,
                            directivityWeight = dev.directivityWeight,
                            directivityPower = 1.5f,
                            yawDeg = dev.yawDeg,
                            active = true,
                        ).clampedTo(dims),
                    )
                }
                bridge.runSimulationSync()
                currentCoroutineContext().ensureActive()

                val maxRt60 = audible
                    .mapNotNull { bridge.readSourceTelemetry(it.slotIndex)?.averageRt60Seconds }
                    .filter { it.isFinite() && it > 0.05f }
                    .maxOrNull() ?: 1.2f
                val tailSec = (maxRt60 * 1.15f).coerceIn(0.6f, 4.0f)
                val tailFrames = (SAMPLE_RATE * tailSec).toLong()
                val totalRenderFrames = maxFrames + tailFrames

                val dataByteCount = totalRenderFrames * 2L * 2L
                BufferedOutputStream(FileOutputStream(rawWav), 65536).use { out ->
                    writeWavHeader(out, SAMPLE_RATE, channels = 2, bitsPerSample = 16, dataSize = dataByteCount)

                    val planarIn = FloatArray(EnvironmentAudioPlayer.MAX_DEVICES * BLOCK_FRAMES)
                    val stereoOut = FloatArray(BLOCK_FRAMES * 2)
                    val rawReadBytes = ByteArray(BLOCK_FRAMES * 4)
                    val readBuf = ByteBuffer.wrap(rawReadBytes).order(ByteOrder.LITTLE_ENDIAN)
                    val pcm16Bytes = ByteArray(BLOCK_FRAMES * 4)
                    val pcm16Buf = ByteBuffer.wrap(pcm16Bytes).order(ByteOrder.LITTLE_ENDIAN)
                    val ditherRng = Random(0x5EED16L)

                    var rendered = 0L
                    while (rendered < maxFrames) {
                        currentCoroutineContext().ensureActive()
                        val chunk = minOf(BLOCK_FRAMES.toLong(), maxFrames - rendered).toInt()
                        java.util.Arrays.fill(planarIn, 0f)

                        for (dev in audible) {
                            val slot = dev.slotIndex
                            val reader = readers[slot] ?: continue
                            var written = 0
                            val baseOffset = slot * chunk
                            while (written < chunk) {
                                val remain = (dev.totalFrames - cursors[slot]).toInt()
                                if (remain <= 0) {
                                    if (dev.looping) {
                                        cursors[slot] = 0L
                                        reader.seek(0L)
                                        continue
                                    } else {
                                        break
                                    }
                                }
                                val toRead = minOf(chunk - written, remain)
                                val readBytes = reader.read(rawReadBytes, 0, toRead * 4)
                                if (readBytes <= 0) break
                                val readFrames = readBytes / 4
                                readBuf.position(0)
                                for (i in 0 until readFrames) {
                                    planarIn[baseOffset + written + i] = readBuf.float
                                }
                                cursors[slot] += readFrames.toLong()
                                written += readFrames
                            }
                        }

                        bridge.processMultiSourcePlanar(planarIn, EnvironmentAudioPlayer.MAX_DEVICES, stereoOut, chunk)
                        writeFloatStereoAsPcm16(stereoOut, chunk, pcm16Buf, pcm16Bytes, ditherRng, out)
                        rendered += chunk
                        onProgress((rendered.toFloat() / totalRenderFrames.toFloat()).coerceIn(0f, 0.85f))
                    }

                    // Render natural room reverb tail
                    var tailDone = 0L
                    while (tailDone < tailFrames) {
                        currentCoroutineContext().ensureActive()
                        val chunk = minOf(BLOCK_FRAMES.toLong(), tailFrames - tailDone).toInt()
                        bridge.processTail(stereoOut, chunk)
                        writeFloatStereoAsPcm16(stereoOut, chunk, pcm16Buf, pcm16Bytes, ditherRng, out)
                        tailDone += chunk
                        onProgress(((maxFrames + tailDone).toFloat() / totalRenderFrames.toFloat()).coerceIn(0f, 0.90f))
                    }
                    out.flush()
                }

                currentCoroutineContext().ensureActive()
                val targetFile = if (ext.equals("wav", ignoreCase = true)) {
                    rawWav
                } else {
                    val codec = SettingsManager.getAudioCodecArg(context)
                    val bitrate = if (codec.contains("flac") || codec.contains("pcm")) "" else SettingsManager.getAudioBitrateArg(context)
                    val cmd = "-y -i \"${rawWav.absolutePath}\" $codec $bitrate \"${encodedFile.absolutePath}\""
                    val session = FFmpegKit.execute(cmd)
                    if (!ReturnCode.isSuccess(session.returnCode) || !encodedFile.isFile || encodedFile.length() == 0L) {
                        error("Không mã hóa được tệp âm thanh xuất ra.")
                    }
                    encodedFile
                }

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
            }
        }.onFailure { err ->
            if (err is CancellationException) throw err
        }
    }

    private fun writeFloatStereoAsPcm16(
        stereoOut: FloatArray,
        frames: Int,
        pcm16Buf: ByteBuffer,
        pcm16Bytes: ByteArray,
        ditherRng: Random,
        out: BufferedOutputStream,
    ) {
        pcm16Buf.clear()
        val totalSamples = frames * 2
        for (i in 0 until totalSamples) {
            val s = stereoOut[i].coerceIn(-1f, 1f)
            val dither = ditherRng.nextFloat() - ditherRng.nextFloat()
            val v = round(s * 32767f + dither).toInt().coerceIn(-32768, 32767).toShort()
            pcm16Buf.putShort(v)
        }
        out.write(pcm16Bytes, 0, totalSamples * 2)
    }

    private fun writeWavHeader(
        out: BufferedOutputStream,
        sampleRate: Int,
        channels: Int,
        bitsPerSample: Int,
        dataSize: Long,
    ) {
        val byteRate = sampleRate * channels * bitsPerSample / 8
        val blockAlign = (channels * bitsPerSample / 8).toShort()
        val chunkSize = (36L + dataSize).coerceAtMost(0xFFFFFFFFL).toInt()
        val subChunk2 = dataSize.coerceAtMost(0xFFFFFFFFL).toInt()
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        header.put("RIFF".toByteArray(Charsets.US_ASCII))
        header.putInt(chunkSize)
        header.put("WAVE".toByteArray(Charsets.US_ASCII))
        header.put("fmt ".toByteArray(Charsets.US_ASCII))
        header.putInt(16)
        header.putShort(1) // PCM
        header.putShort(channels.toShort())
        header.putInt(sampleRate)
        header.putInt(byteRate)
        header.putShort(blockAlign)
        header.putShort(bitsPerSample.toShort())
        header.put("data".toByteArray(Charsets.US_ASCII))
        header.putInt(subChunk2)
        out.write(header.array())
    }
}
