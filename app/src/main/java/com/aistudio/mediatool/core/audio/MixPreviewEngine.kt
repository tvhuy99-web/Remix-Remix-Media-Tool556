package com.aistudio.mediatool.core.audio

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.ReturnCode
import com.aistudio.mediatool.core.diagnostics.DiagnosticLogger
import com.aistudio.mediatool.core.media.MixRenderPlan
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** One bounded PCM stream, one hardware audio clock, exactly the export DSP graph. */
internal object MixPreviewEngine {
    private const val CHANNELS = 2
    private const val FRAME_BYTES = CHANNELS * Float.SIZE_BYTES
    private const val BLOCK_FRAMES = 1024
    private const val RATE = MixRenderPlan.SAMPLE_RATE

    suspend fun play(
        context: Context, plan: MixRenderPlan, startMs: Long,
        onPosition: (Long) -> Unit, onStarted: () -> Unit,
    ) = withContext(Dispatchers.IO) {
        require(startMs in 0 until plan.durationMs)
        val pipe = checkNotNull(FFmpegKitConfig.registerNewFFmpegPipe(context.applicationContext)) {
            "Không tạo được luồng nghe thử đồng bộ"
        }
        var fd: java.io.FileDescriptor? = null
        var audio: AudioTrack? = null
        var sessionId = -1L
        val completed = CompletableDeferred<Boolean>()
        var writtenSamples = 0L
        var playing = false
        var lastPositionUpdate = 0L
        try {
            // Open before starting FFmpeg; a nonblocking reader also handles a
            // failed producer without hanging on a FIFO open or read.
            val reader = Os.open(pipe, OsConstants.O_RDONLY or OsConstants.O_NONBLOCK, 0)
            fd = reader
            val track = createTrack()
            audio = track
            val session = FFmpegKit.executeAsync(plan.previewCommand(pipe, startMs)) { result ->
                completed.complete(ReturnCode.isSuccess(result.returnCode))
            }
            sessionId = session.sessionId
            val bytes = ByteArray(BLOCK_FRAMES * FRAME_BYTES)
            val floatView = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            val samples = FloatArray(BLOCK_FRAMES * CHANNELS)
            var pendingBytes = 0
            var lastReadAt = SystemClock.elapsedRealtime()

            suspend fun updatePosition(force: Boolean = false) {
                val now = SystemClock.elapsedRealtime()
                if (!force && now - lastPositionUpdate < 100L) return
                lastPositionUpdate = now
                val playedFrames = track.playbackHeadPosition.toLong() and 0xffff_ffffL
                val position = (startMs + minOf(playedFrames, writtenSamples / CHANNELS) * 1000L / RATE)
                    .coerceAtMost(plan.durationMs)
                withContext(Dispatchers.Main.immediate) { onPosition(position) }
            }

            while (true) {
                currentCoroutineContext().ensureActive()
                val read = try {
                    Os.read(reader, bytes, pendingBytes, bytes.size - pendingBytes)
                } catch (error: ErrnoException) {
                    if (error.errno == OsConstants.EAGAIN || error.errno == OsConstants.EINTR) 0 else throw error
                }
                if (read <= 0) {
                    if (completed.isCompleted) {
                        require(completed.await()) { "FFmpeg không tạo được luồng nghe thử" }
                        break
                    }
                    require(SystemClock.elapsedRealtime() - lastReadAt < 120_000L) {
                        "Không nhận được PCM nghe thử trong thời gian cho phép"
                    }
                    delay(8L)
                    continue
                }
                lastReadAt = SystemClock.elapsedRealtime()
                pendingBytes += read
                val completeBytes = pendingBytes - pendingBytes % FRAME_BYTES
                if (completeBytes == 0) continue
                val count = completeBytes / Float.SIZE_BYTES
                floatView.position(0)
                floatView.get(samples, 0, count)
                require((0 until count).all { samples[it].isFinite() }) { "Mixer trả PCM không hữu hạn" }
                var offset = 0
                var lastWriteAt = SystemClock.elapsedRealtime()
                while (offset < count) {
                    currentCoroutineContext().ensureActive()
                    val wrote = track.write(samples, offset, count - offset, AudioTrack.WRITE_NON_BLOCKING)
                    require(wrote >= 0) { "AudioTrack không nhận dữ liệu mixer ($wrote)" }
                    if (wrote > 0) {
                        offset += wrote
                        writtenSamples += wrote
                        lastWriteAt = SystemClock.elapsedRealtime()
                    }
                    if (!playing) {
                        track.play()
                        playing = true
                        withContext(Dispatchers.Main.immediate) { onStarted() }
                    }
                    updatePosition()
                    if (wrote == 0) {
                        require(SystemClock.elapsedRealtime() - lastWriteAt < 5_000L) { "AudioTrack bị treo" }
                        delay(5L)
                    }
                }
                pendingBytes -= completeBytes
                if (pendingBytes > 0) System.arraycopy(bytes, completeBytes, bytes, 0, pendingBytes)
            }
            require(pendingBytes == 0 && writtenSamples > 0L) { "Luồng nghe thử không chứa đủ mẫu PCM" }
            val drainStarted = SystemClock.elapsedRealtime()
            while ((track.playbackHeadPosition.toLong() and 0xffff_ffffL) < writtenSamples / CHANNELS) {
                currentCoroutineContext().ensureActive()
                require(SystemClock.elapsedRealtime() - drainStarted < 5_000L) { "AudioTrack không hoàn tất phát" }
                updatePosition()
                delay(20L)
            }
            updatePosition(force = true)
        } finally {
            // Only this worker owns the AudioTrack; don't release from the UI.
            if (sessionId >= 0L && !completed.isCompleted) runCatching { FFmpegKit.cancel(sessionId) }
            fd?.let { runCatching { Os.close(it) } }
            audio?.let { track ->
                DiagnosticLogger.info("MixPreviewEngine", "preview_closed",
                    fields = mapOf("underruns" to runCatching { track.underrunCount }.getOrDefault(-1),
                        "written_frames" to writtenSamples / CHANNELS))
                runCatching { track.pause() }
                runCatching { track.flush() }
                runCatching { track.release() }
            }
            if (sessionId >= 0L && !completed.isCompleted) withContext(NonCancellable) {
                withTimeoutOrNull(5_000L) { completed.await() }
            }
            runCatching { FFmpegKitConfig.closeFFmpegPipe(pipe) }
        }
    }

    private fun createTrack(): AudioTrack {
        val minimum = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
        require(minimum > 0) { "Thiết bị không hỗ trợ phát PCM float stereo" }
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(RATE)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).setEncoding(AudioFormat.ENCODING_PCM_FLOAT).build())
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(maxOf(minimum, BLOCK_FRAMES * FRAME_BYTES * 8))
            .build()
        if (track.state != AudioTrack.STATE_INITIALIZED) {
            track.release()
            error("Không thể khởi tạo AudioTrack cho mixer")
        }
        return track
    }
}
