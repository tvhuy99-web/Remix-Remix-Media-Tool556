package com.aistudio.mediatool.core.spatial.environment

import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioTrack
import android.os.Build
import com.aistudio.mediatool.core.diagnostics.DiagnosticLogger
import com.aistudio.mediatool.core.spatial.SpatialAudioBufferController
import com.aistudio.mediatool.core.spatial.SpatialPerformanceMonitor
import java.io.Closeable

/** Owned exclusively by the environment render producer. No callback calls Kotlin. */
internal interface EnvironmentRealtimeOutput : Closeable {
    /** Non-blocking, return accepted stereo frames (not samples). */
    fun write(pcm: FloatArray, sampleOffset: Int, frames: Int): Int
    /** May start a final short prefill. True only once queued content has drained. */
    fun drained(): Boolean
    fun sample(performance: SpatialPerformanceMonitor)

    companion object {
        fun open(): EnvironmentRealtimeOutput {
            if (Build.VERSION.SDK_INT >= 27) {
                val candidate = OboeEnvironmentOutput.tryOpen()
                if (candidate != null) return candidate
                DiagnosticLogger.info("EnvironmentAudioPlayer", "oboe_unavailable_audio_track")
            }
            // Fallback only BEFORE rendering/consuming any input for this stream.
            return TrackEnvironmentOutput()
        }
    }
}

internal class OboeEnvironmentOutput private constructor() : EnvironmentRealtimeOutput {
    private var handle = 0L
    private val stats = LongArray(12)
    private var sampledAt = 0L
    private var previousUnderruns = 0L
    private var previousXruns = -1L

    private external fun nativeOpen(): Long
    private external fun nativeWrite(handle: Long, pcm: FloatArray, offset: Int, frames: Int): Int
    private external fun nativeDrain(handle: Long): Int
    private external fun nativePoll(handle: Long, stats: LongArray): Boolean
    private external fun nativeClose(handle: Long)

    companion object {
        fun tryOpen(): OboeEnvironmentOutput? {
            val output = OboeEnvironmentOutput()
            return try {
                System.loadLibrary("mediatool_spatial")
                output.handle = output.nativeOpen()
                if (output.handle == 0L) null else output
            } catch (error: LinkageError) {
                output.close()
                null
            }
        }
    }

    override fun write(pcm: FloatArray, sampleOffset: Int, frames: Int): Int {
        check(handle != 0L)
        val n = nativeWrite(handle, pcm, sampleOffset, frames)
        check(n in 0..frames) { "Đường phát AAudio bị gián đoạn." }
        return n
    }

    override fun drained(): Boolean {
        val status = nativeDrain(handle)
        check(status >= 0) { "Đường phát AAudio bị gián đoạn khi xả âm thanh." }
        return status == 1
    }

    override fun sample(performance: SpatialPerformanceMonitor) {
        val now = System.nanoTime()
        if (sampledAt != 0L && now - sampledAt < 1_000_000_000L) return
        check(nativePoll(handle, stats)) { "Đường phát AAudio đã ngắt kết nối." }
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
        ))
    }

    override fun close() {
        val old = handle
        handle = 0L
        if (old != 0L) nativeClose(old)
    }
}

private class TrackEnvironmentOutput : EnvironmentRealtimeOutput {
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
        .setBufferSizeInBytes(maxOf(minBytes, 512 * 2 * 4 * 8))
        .setTransferMode(AudioTrack.MODE_STREAM)
        .build()
    private val bufferController: SpatialAudioBufferController
    private var started = false
    private var queued = 0L
    private var played = 0L
    private var lastHead = track.playbackHeadPosition.toLong() and 0xffffffffL

    init {
        try {
            check(track.state == AudioTrack.STATE_INITIALIZED && track.sampleRate == 48_000 &&
                track.channelCount == 2 && track.audioFormat == AudioFormat.ENCODING_PCM_FLOAT)
            bufferController = SpatialAudioBufferController(track, 512, minBytes / 8, "steam_audio_environment")
        } catch (error: Throwable) {
            track.release()
            throw error
        }
    }

    private fun updateHead() {
        val head = track.playbackHeadPosition.toLong() and 0xffffffffL
        played += (head - lastHead) and 0xffffffffL
        lastHead = head
    }

    override fun write(pcm: FloatArray, sampleOffset: Int, frames: Int): Int {
        val written = track.write(pcm, sampleOffset, frames * 2, AudioTrack.WRITE_NON_BLOCKING)
        check(written >= 0 && written % 2 == 0) { "Đường phát AudioTrack bị gián đoạn." }
        queued += written / 2
        if (!started) { track.play(); started = true }
        return written / 2
    }

    override fun drained(): Boolean {
        if (!started) return true
        updateHead()
        return played >= queued
    }

    override fun sample(performance: SpatialPerformanceMonitor) {
        bufferController.observe(performance.sampleTrack(track))
    }

    override fun close() {
        runCatching { track.pause() }
        runCatching { track.flush() }
        runCatching { track.release() }
    }
}
