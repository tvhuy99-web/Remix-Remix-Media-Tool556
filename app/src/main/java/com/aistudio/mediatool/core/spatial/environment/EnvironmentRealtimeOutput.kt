package com.aistudio.mediatool.core.spatial.environment

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.media.AudioRouting
import android.os.Handler
import android.os.Looper
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import android.os.Build
import com.aistudio.mediatool.core.diagnostics.DiagnosticLogger
import com.aistudio.mediatool.core.spatial.SpatialAudioBufferController
import com.aistudio.mediatool.core.spatial.SpatialPerformanceMonitor
import java.io.Closeable

/** Owned exclusively by the environment render producer. No callback calls Kotlin. */
internal interface EnvironmentRealtimeOutput : Closeable {
    /** Non-blocking, return accepted stereo frames (not samples). */
    fun write(pcm: FloatArray, sampleOffset: Int, frames: Int): Int
    /** AAudio can reserve a complete DSP block before the producer renders. */
    fun readyForBlock(): Boolean = true
    val backendName: String
    val bufferTargetFrames: Int
    /** May start a final short prefill. True only once queued content has drained. */
    fun drained(): Boolean
    fun sample(performance: SpatialPerformanceMonitor): Long

    companion object {
        fun open(targetFrames: Int = 1024, preferAudioTrack: Boolean = false): EnvironmentRealtimeOutput {
            require(targetFrames in 1024..16384 && targetFrames % 512 == 0)
            if (!preferAudioTrack && Build.VERSION.SDK_INT >= 27) {
                val candidate = OboeEnvironmentOutput.tryOpen(targetFrames)
                if (candidate != null) return candidate
                DiagnosticLogger.info("EnvironmentAudioPlayer", "oboe_unavailable_audio_track")
            }
            // Fallback only BEFORE rendering/consuming any input for this stream.
            return TrackEnvironmentOutput(targetFrames)
        }
    }
}

internal class EnvironmentOutputFailure(val code: Int, val streamState: Int, operation: String) :
    IllegalStateException("AAudio $operation: mã lỗi $code, trạng thái $streamState")

internal class OboeEnvironmentOutput private constructor(override val bufferTargetFrames: Int) : EnvironmentRealtimeOutput {
    private var handle = 0L
    private val stats = LongArray(16)
    private var sampledAt = 0L
    private var previousUnderruns = 0L
    private var previousXruns = -1L

    private external fun nativeOpen(targetFrames: Int): Long
    private external fun nativeErrorCode(handle: Long): Int
    private external fun nativeStreamState(handle: Long): Int
    private external fun nativeWritable(handle: Long): Int
    private external fun nativeWrite(handle: Long, pcm: FloatArray, offset: Int, frames: Int): Int
    private external fun nativeDrain(handle: Long): Int
    private external fun nativePoll(handle: Long, stats: LongArray): Boolean
    private external fun nativeClose(handle: Long)

    companion object {
        fun tryOpen(targetFrames: Int = 1024): OboeEnvironmentOutput? {
            require(targetFrames in 1024..16384 && targetFrames % 512 == 0)
            val output = OboeEnvironmentOutput(targetFrames)
            return try {
                System.loadLibrary("mediatool_spatial")
                output.handle = output.nativeOpen(targetFrames)
                if (output.handle == 0L) null else output
            } catch (error: LinkageError) {
                output.close()
                null
            }
        }
    }

    override val backendName = "AAudio"

    private fun failure(operation: String): Nothing = throw EnvironmentOutputFailure(
        if (handle != 0L) nativeErrorCode(handle) else 0,
        if (handle != 0L) nativeStreamState(handle) else -1, operation)

    override fun readyForBlock(): Boolean {
        val writable = nativeWritable(handle)
        if (writable < 0) failure("reserve")
        return writable >= 512
    }

    override fun write(pcm: FloatArray, sampleOffset: Int, frames: Int): Int {
        check(handle != 0L)
        val n = nativeWrite(handle, pcm, sampleOffset, frames)
        if (n !in 0..frames) failure("write")
        return n
    }

    override fun drained(): Boolean {
        val status = nativeDrain(handle)
        if (status < 0) failure("drain")
        if (status == 1) {
            readStats(stats)
            DiagnosticLogger.info("SpatialPerformance", "oboe_drain_complete", fields = mapOf(
                "accepted_frames" to stats[12], "callback_consumed_frames" to stats[13],
                "last_content_end" to stats[14], "drain_method" to stats[15],
                "callback_underruns" to stats[0], "missing_frames" to stats[1], "aaudio_xruns" to stats[2],
            ))
        }
        return status == 1
    }

    override fun sample(performance: SpatialPerformanceMonitor): Long {
        val now = System.nanoTime()
        if (sampledAt != 0L && now - sampledAt < 1_000_000_000L) return 0L
        readStats(stats)
        sampledAt = now
        val underruns = (stats[0] - previousUnderruns).coerceAtLeast(0)
        val xruns = if (previousXruns >= 0 && stats[2] >= previousXruns) stats[2] - previousXruns else 0
        // Keep the two counters separately in diagnostics (may overlap).
        performance.recordUnderruns(maxOf(underruns, xruns))
        previousUnderruns = stats[0]
        previousXruns = stats[2]
        DiagnosticLogger.info("SpatialPerformance", "oboe_output_window", fields = mapOf(
            "callback_underruns" to stats[0], "missing_frames" to stats[1], "aaudio_xruns" to stats[2],
            "queue_frames" to stats[3], "queue_target_frames" to stats[4], "burst_frames" to stats[5],
            "hardware_buffer_frames" to stats[6], "hardware_capacity_frames" to stats[7],
            "performance_mode" to stats[8], "sharing_mode" to stats[9],
            "estimated_output_pending_frames" to stats[11],
            "accepted_frames" to stats[12], "callback_consumed_frames" to stats[13],
        ))
        return maxOf(underruns, xruns)
    }

    internal fun readStats(destination: LongArray) {
        require(destination.size >= 16)
        if (handle == 0L || !nativePoll(handle, destination)) failure("poll")
    }

    override fun close() {
        val old = handle
        handle = 0L
        if (old != 0L) nativeClose(old)
    }
}

internal class TrackEnvironmentOutput(private val requestedTargetFrames: Int = 1024) : EnvironmentRealtimeOutput {
    override val backendName = "AudioTrack"
    private val minBytes = AudioTrack.getMinBufferSize(48_000, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
        .coerceAtLeast(512 * 2 * 4 * 2)
    private val track = AudioTrack.Builder()
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).apply {
                if (Build.VERSION.SDK_INT >= 32) {
                    setIsContentSpatialized(true)
                    setSpatializationBehavior(AudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER)
                }
            }.build())
        .setAudioFormat(AudioFormat.Builder().setSampleRate(48_000).setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
            .setEncoding(AudioFormat.ENCODING_PCM_FLOAT).build())
        .setBufferSizeInBytes(maxOf(minBytes, 512 * 2 * 4 * 8, requestedTargetFrames * 8))
        .setTransferMode(AudioTrack.MODE_STREAM)
        .build()
    private val bufferController: SpatialAudioBufferController
    override val bufferTargetFrames: Int
    private var started = false
    private var submitted = 0L
    private var contentEnd = 0L
    private var played = 0L
    private val silentGuard = FloatArray(512 * 2)
    private var lastHead = track.playbackHeadPosition.toLong() and 0xffffffffL
    private val closed = AtomicBoolean(false)
    private val routeChanged = AtomicBoolean(false)
    private val firstRoute = AtomicInteger(0)
    private val routingListener = AudioRouting.OnRoutingChangedListener { routing ->
        if (!closed.get()) {
            val id = runCatching { routing.routedDevice?.id }.getOrNull()
            if (id != null) {
                val original = firstRoute.get()
                if (original == 0) firstRoute.compareAndSet(0, id)
                else if (id != original) routeChanged.set(true)
            }
        }
    }

    init {
        try {
            check(track.state == AudioTrack.STATE_INITIALIZED && track.sampleRate == 48_000 &&
                track.channelCount == 2 && track.audioFormat == AudioFormat.ENCODING_PCM_FLOAT)
            bufferController = SpatialAudioBufferController(track, 512,
                maxOf(minBytes / 8, requestedTargetFrames), "steam_audio_environment")
            bufferTargetFrames = minOf(requestedTargetFrames, track.bufferSizeInFrames.coerceAtLeast(1))
            if (Build.VERSION.SDK_INT >= 31) {
                // Ensure a very short one-shot is not trapped by the startup threshold.
                track.setStartThresholdInFrames(1)
            }
            track.addOnRoutingChangedListener(routingListener, Handler(Looper.getMainLooper()))
        } catch (error: Throwable) {
            track.release()
            throw error
        }
    }

    private fun checkRoute() {
        check(!closed.get() && !routeChanged.get()) { "Thiết bị phát âm thanh đã thay đổi." }
    }

    private fun updateHead() {
        val head = track.playbackHeadPosition.toLong() and 0xffffffffL
        played += (head - lastHead) and 0xffffffffL
        lastHead = head
    }

    override fun write(pcm: FloatArray, sampleOffset: Int, frames: Int): Int {
        checkRoute()
        val written = track.write(pcm, sampleOffset, frames * 2, AudioTrack.WRITE_NON_BLOCKING)
        check(written >= 0 && written % 2 == 0) { "Đường phát AudioTrack bị gián đoạn." }
        submitted += written / 2
        if (written > 0) contentEnd = submitted
        if (!started && submitted >= bufferTargetFrames) startIfReady()
        return written / 2
    }

    private fun startIfReady() {
        if (started || submitted == 0L) return
        track.play(); started = true
        track.routedDevice?.id?.let { firstRoute.compareAndSet(0, it) }
    }

    override fun drained(): Boolean {
        checkRoute()
        // Force-start short one-shots even if they did not fill the requested buffer.
        startIfReady()
        if (!started) return true
        updateHead()
        if (played >= contentEnd) return true
        // Older routes can wait for a filled start buffer even if the clip is
        // shorter than that buffer. Pad only the unstarted tail with silence.
        // Count guard frames in the transport timeline, never as content.
        if (played == 0L && submitted < track.bufferSizeInFrames.toLong()) {
            val frames = minOf(512L, track.bufferSizeInFrames.toLong() - submitted).toInt()
            val written = track.write(silentGuard, 0, frames * 2, AudioTrack.WRITE_NON_BLOCKING)
            check(written >= 0 && written % 2 == 0) { "Không xả được đường phát AudioTrack." }
            submitted += written / 2
        }
        return false
    }

    override fun sample(performance: SpatialPerformanceMonitor): Long {
        checkRoute()
        val delta = performance.sampleTrack(track)
        bufferController.observe(delta)
        return delta.toLong()
    }

    override fun close() {
        if (!closed.compareAndSet(false, true)) return
        runCatching { track.removeOnRoutingChangedListener(routingListener) }
        runCatching { track.pause() }
        runCatching { track.flush() }
        runCatching { track.release() }
    }
}
