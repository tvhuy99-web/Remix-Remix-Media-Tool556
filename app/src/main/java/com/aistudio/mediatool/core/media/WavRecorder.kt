package com.aistudio.mediatool.core.media

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.projection.MediaProjection
import android.os.Build
import android.os.StatFs
import android.os.SystemClock
import androidx.annotation.RequiresApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

object WavRecorder {
    private const val STOP_TIMEOUT_MS = 12_000L
    private const val BLOCK_FRAMES = 2048
    private val running = AtomicBoolean(false)
    private val paused = AtomicBoolean(false)
    private val writtenFrames = AtomicLong(0L)
    @Volatile private var audioRecord: AudioRecord? = null
    @Volatile private var recordingThread: Thread? = null
    @Volatile private var outputFile: File? = null
    @Volatile private var currentFormat = RecordingPcmFormat.LEGACY
    @Volatile var lastError: Throwable? = null
        private set
    private val _signal = MutableStateFlow<RecordingSignalSnapshot?>(null)
    val signal = _signal.asStateFlow()
    val elapsedSeconds: Int get() = (writtenFrames.get() / currentFormat.sampleRate).toInt()
    val isRecording: Boolean get() = running.get()
    val isPaused: Boolean get() = paused.get()
    val hasPendingWriter: Boolean get() = recordingThread?.isAlive == true

    @RequiresApi(Build.VERSION_CODES.Q)
    @SuppressLint("MissingPermission")
    fun startRecording(mediaProjection: MediaProjection, target: File, onCaptureEnded: () -> Unit = {}) =
        startInternal(mediaProjection,target,RecordingProfile.WAV16,false,onCaptureEnded)

    @RequiresApi(Build.VERSION_CODES.Q)
    @Synchronized
    @SuppressLint("MissingPermission")
    fun startInternal(mediaProjection: MediaProjection, target: File, profile: RecordingProfile, includeUnknownUsage: Boolean = false, onCaptureEnded: () -> Unit) {
        val capture = AudioPlaybackCaptureConfiguration.Builder(mediaProjection)
            .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
            .addMatchingUsage(AudioAttributes.USAGE_GAME)
            .apply { if (includeUnknownUsage) addMatchingUsage(AudioAttributes.USAGE_UNKNOWN) }.build()
        start(target,profile,true,"Âm thanh hệ thống",onCaptureEnded) {
            it.setAudioPlaybackCaptureConfig(capture)
        }
    }

    @Synchronized
    @SuppressLint("MissingPermission")
    fun startMicrophone(context: Context, target: File, profile: RecordingProfile, onCaptureEnded: () -> Unit) {
        val manager = context.getSystemService(AudioManager::class.java)
        val unprocessed = manager?.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED).equals("true",true)
        val source = if (unprocessed) MediaRecorder.AudioSource.UNPROCESSED else MediaRecorder.AudioSource.MIC
        start(target,profile,false,if (unprocessed) "Microphone UNPROCESSED" else "Microphone MIC (Android có thể xử lý tín hiệu)",onCaptureEnded) {
            it.setAudioSource(source)
        }
    }

    @SuppressLint("MissingPermission")
    private fun start(target: File, profile: RecordingProfile, internal: Boolean, source: String,
                      onCaptureEnded: () -> Unit, configure: (AudioRecord.Builder) -> Unit) {
        check(!running.get() && audioRecord == null && !hasPendingWriter) { "Phiên ghi trước chưa giải phóng xong" }
        val pcm = profile.pcm(internal)
        target.parentFile?.mkdirs()
        check(!target.exists()) { "Tệp ghi âm đã tồn tại" }
        require(RecordingStoragePolicy.remainingPcmBytes(StatFs(target.parentFile!!.absolutePath).availableBytes,0L,pcm,profile.flac) >= pcm.bytesPerSecond) {
            "Không đủ dung lượng để bắt đầu bản ghi"
        }
        lastError = null
        paused.set(false)
        writtenFrames.set(0)
        _signal.value = null
        currentFormat = pcm
        val mask = if (pcm.channels == 1) AudioFormat.CHANNEL_IN_MONO else AudioFormat.CHANNEL_IN_STEREO
        val encoding = if (pcm.sampleFormat == RecordingSampleFormat.PCM16) AudioFormat.ENCODING_PCM_16BIT else AudioFormat.ENCODING_PCM_FLOAT
        val minBuffer = AudioRecord.getMinBufferSize(pcm.sampleRate,mask,encoding)
        require(minBuffer > 0) { "Thiết bị không hỗ trợ định dạng PCM đã chọn; hãy chọn định dạng khác" }
        val builder = AudioRecord.Builder().setAudioFormat(AudioFormat.Builder()
            .setSampleRate(pcm.sampleRate).setEncoding(encoding).setChannelMask(mask).build())
            .setBufferSizeInBytes(maxOf(minBuffer*4, pcm.sampleRate*pcm.channels*(if (encoding == AudioFormat.ENCODING_PCM_FLOAT) 4 else 2)/2))
        configure(builder)
        val recorder = builder.build()
        try {
            require(recorder.state == AudioRecord.STATE_INITIALIZED && recorder.sampleRate == pcm.sampleRate &&
                recorder.channelCount == pcm.channels && recorder.audioFormat == encoding) {
                "AudioRecord không hỗ trợ cấu hình đã yêu cầu"
            }
            // Persist an identifiable header before capture begins.
            FileOutputStream(target).use { it.write(pcm.header(0L)); it.fd.sync() }
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING) { "Không thể bắt đầu ghi âm" }
            outputFile = target
            audioRecord = recorder
            running.set(true)
            recordingThread = Thread({
                writeAudioData(recorder,target,pcm,profile.flac,source,onCaptureEnded)
            },"MediaTool-WavRecorder").apply { isDaemon = true; start() }
        } catch (error: Throwable) {
            running.set(false)
            runCatching { recorder.stop() }; runCatching { recorder.release() }
            audioRecord = null; recordingThread = null; outputFile = null
            throw error
        }
    }

    @Synchronized
    fun stopRecording(): Boolean {
        val target = outputFile
        running.set(false); paused.set(false)
        runCatching { audioRecord?.stop() }
        val thread = recordingThread
        if (thread != null && thread !== Thread.currentThread()) runCatching { thread.join(STOP_TIMEOUT_MS) }
        if (thread?.isAlive == true) {
            lastError = IllegalStateException("Không thể hoàn tất WAV trong thời gian cho phép")
            thread.interrupt()
            if (thread !== Thread.currentThread()) runCatching { thread.join(1000) }
        }
        // The writer releases its own recorder after the native read has ended.
        recordingThread = thread?.takeIf { it.isAlive }
        outputFile = null
        return !hasPendingWriter && lastError == null && writtenFrames.get() > 0L && target?.isFile == true
    }

    fun pauseRecording() { if (running.get()) paused.set(true) }
    fun resumeRecording() { if (running.get()) paused.set(false) }

    private fun writeAudioData(recorder: AudioRecord, target: File, pcm: RecordingPcmFormat, flac: Boolean,
                               source: String, onCaptureEnded: () -> Unit) {
        val samples = FloatArray(BLOCK_FRAMES*pcm.channels)
        val shorts = if (pcm.sampleFormat == RecordingSampleFormat.PCM16) ShortArray(samples.size) else null
        val outputBytes = ByteBuffer.allocate(BLOCK_FRAMES*pcm.frameBytes).order(ByteOrder.LITTLE_ENDIAN)
        val meter = RecordingSignalAccumulator(pcm.channels)
        var total = 0L
        var lastUpdate = 0L
        var lastStorageCheck = 0L
        var budget = 0L
        try {
            BufferedOutputStream(FileOutputStream(target,true),64*1024).use { output ->
                while (running.get() && !Thread.currentThread().isInterrupted) {
                    val read = if (shorts != null) recorder.read(shorts,0,shorts.size,AudioRecord.READ_BLOCKING)
                        else recorder.read(samples,0,samples.size,AudioRecord.READ_BLOCKING)
                    if (read < 0) {
                        if (!running.get()) break
                        error("AudioRecord.read thất bại: $read")
                    }
                    if (read == 0 || paused.get()) continue
                    require(read % pcm.channels == 0) { "AudioRecord trả số mẫu không tròn frame" }
                    if (shorts != null) for (i in 0 until read) samples[i] = shorts[i]/32768f
                    val now = SystemClock.elapsedRealtime()
                    if (lastStorageCheck == 0L || now-lastStorageCheck >= 1000L) {
                        output.flush()
                        budget = RecordingStoragePolicy.remainingPcmBytes(
                            StatFs(target.parentFile!!.absolutePath).availableBytes,total,pcm,flac)
                        lastStorageCheck = now
                    }
                    val frames = minOf(read/pcm.channels.toLong(),budget/pcm.frameBytes,
                        (pcm.maxPcmBytes-total)/pcm.frameBytes).toInt()
                    outputBytes.clear()
                    for (frame in 0 until frames) {
                        val offset = frame*pcm.channels
                        meter.addFrame(samples,offset,if (shorts != null) 32767f/32768f else 1f)
                        for (channel in 0 until pcm.channels) {
                            if (shorts != null) outputBytes.putShort(shorts[offset+channel])
                            else pcm.writeSample(samples[offset+channel],outputBytes)
                        }
                    }
                    if (frames > 0) {
                        output.write(outputBytes.array(),0,frames*pcm.frameBytes)
                        val bytes = frames.toLong()*pcm.frameBytes
                        total += bytes; budget -= bytes
                        writtenFrames.addAndGet(frames.toLong())
                    }
                    if (now-lastUpdate >= 100L) {
                        _signal.value = meter.snapshot(pcm.sampleRate,budget/pcm.bytesPerSecond,source)
                        lastUpdate = now
                    }
                    if (frames < read/pcm.channels || budget < pcm.frameBytes) {
                        error("Đã đạt giới hạn dung lượng/RIFF; giữ lại phần âm thanh đã ghi")
                    }
                }
                output.flush()
            }
        } catch (error: Throwable) {
            if (lastError == null) lastError = error
        } finally {
            runCatching { recorder.stop() }; runCatching { recorder.release() }
            if (audioRecord === recorder) audioRecord = null
            runCatching { WavRecovery.repair(target,pcm) }.onFailure { if (lastError == null) lastError = it }
            val unexpectedEnd = running.getAndSet(false)
            if (unexpectedEnd) runCatching(onCaptureEnded)
        }
    }
}
