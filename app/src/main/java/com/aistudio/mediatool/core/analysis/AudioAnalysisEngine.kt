package com.aistudio.mediatool.core.analysis

import android.content.Context
import android.net.Uri
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import com.aistudio.mediatool.core.DocumentUtils
import com.aistudio.mediatool.core.media.MixRenderPlan
import com.aistudio.mediatool.core.ml.AiWorkerGate
import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegKitConfig
import com.arthenica.ffmpegkit.FFprobeKit
import com.arthenica.ffmpegkit.MediaInformation
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.roundToLong

internal data class AudioAnalysisProgress(val message: String, val fraction: Float? = null)

internal object AudioAnalysisEngine {
    // The analyzer never creates a second cached copy of a long source merely
    // because its provider cannot be reopened. A local app result is read directly.
    private fun readParameter(context: Context, uri: Uri): String {
        if (uri.scheme == "file") {
            val file = File(requireNotNull(uri.path))
            require(file.isFile && file.canRead()) { "Tệp âm thanh không còn khả dụng" }
            return file.absolutePath
        }
        require(uri.scheme == "content") { "Nguồn âm thanh không được hỗ trợ" }
        return checkNotNull(FFmpegKitConfig.getSafParameterForRead(context,uri)) {
            "Không mở được tệp. Hãy chọn tệp lưu trên thiết bị."
        }
    }

    private fun probe(context: Context, uri: Uri, media: MediaInformation): AudioAnalysisSource {
        val streams = media.streams.filter { it.type == "audio" }
        val stream = streams.firstOrNull() ?: error("Tệp không có âm thanh")
        val prop = stream.allProperties
        val rate = stream.sampleRate?.toIntOrNull() ?: 0
        val channels = prop.optInt("channels",0)
        require(rate in 8000..192000) { "Công cụ hiện hỗ trợ sample rate từ 8 đến 192 kHz" }
        require(channels in 1..2) { "Hiện hỗ trợ mono và stereo. Không tự giảm số kênh của tệp đa kênh." }
        val layout = prop.optString("channel_layout").takeIf { it.isNotBlank() && it != "unknown" }
            ?: if (channels == 1) "mono" else "stereo"
        require(layout == "mono" && channels == 1 || layout == "stereo" && channels == 2) {
            "Bố trí kênh chưa được hỗ trợ; không tự đổi bố trí kênh"
        }
        val codec = prop.optString("codec_name")
        val fmt = prop.optString("sample_fmt")
        val rawBits = prop.optString("bits_per_raw_sample").toIntOrNull()?.takeIf { it > 0 }
        val pcmBits = prop.optInt("bits_per_sample",0).takeIf { it > 0 }
        val bits = rawBits ?: pcmBits ?: Regex("pcm_[suf](8|16|24|32|64)").find(codec)
            ?.groupValues?.get(1)?.toIntOrNull()
        // Integer full-scale detection applies to known linear PCM and FLAC/ALAC,
        // not decoded MP3/AAC or floating-point sources.
        val integerBits = if (codec in setOf("flac","alac") || codec.matches(Regex("pcm_[su](8|16|24|32)(le|be)?")))
            bits?.takeIf { it in 8..32 } ?: 0 else 0
        val streamDuration = prop.optString("duration").toDoubleOrNull()?.takeIf { it.isFinite() && it > 0 }
        val duration = (streamDuration ?: media.duration?.toDoubleOrNull())
            ?.takeIf { it.isFinite() && it > 0 && it < Long.MAX_VALUE/1000.0 }?.times(1000)?.roundToLong()
        require(!codec.matches(Regex("pcm_[su]64(le|be)?"))) {
            "PCM số nguyên 64-bit chưa được hỗ trợ chính xác"
        }
        return AudioAnalysisSource(DocumentUtils.displayName(context,uri),codec,rate,channels,layout,fmt,
            bits,integerBits,duration,streams.size,media.streams.any { it.type == "video" })
    }

    suspend fun analyze(context: Context, uri: Uri, onProgress: (AudioAnalysisProgress) -> Unit): AudioAnalysisReport =
        withContext(Dispatchers.IO) {
            val gate = AiWorkerGate.shared
            val lease = gate.tryAcquire("audio_analysis",UUID.randomUUID().toString())
                ?: error("Đang có tác vụ AI hoặc phân tích khác. Hãy dừng hoặc hoàn tất tác vụ đó.")
            val released = AtomicBoolean(false)
            var offlineLease: java.io.Closeable? = null
            fun releaseLeases() {
                if (released.compareAndSet(false,true)) {
                    try { offlineLease?.close() } finally { gate.release(lease) }
                }
            }
            val completed = CompletableDeferred<Boolean>()
            val cleanupDone = AtomicBoolean(false)
            val activeDone = AtomicReference<CompletableDeferred<*>?>(null)
            var id = -1L
            var pipe: String? = null
            var fd: FileDescriptor? = null
            try {
                onProgress(AudioAnalysisProgress("Đang chờ tài nguyên xử lý..."))
                offlineLease = com.aistudio.mediatool.core.MediaResourceManager.acquireOffline(context, "audio_analysis")
                onProgress(AudioAnalysisProgress("Đang đọc thông tin tệp..."))
                // Limit protocol use and metadata fields. In particular, don't
                // follow network playlists or load arbitrarily large cover tags.
                val probeDone = CompletableDeferred<MediaInformation?>()
                val probePath = readParameter(context,uri)
                val probeCommand = "-v error -protocol_whitelist file,saf,pipe -show_entries " +
                    "stream=codec_type,codec_name,sample_rate,channels,channel_layout,sample_fmt,bits_per_raw_sample,bits_per_sample,duration:format=duration " +
                    "-of json ${MixRenderPlan.quoted(probePath)}"
                activeDone.set(probeDone)
                val probeSession = FFprobeKit.getMediaInformationFromCommandAsync(probeCommand, { result ->
                    probeDone.complete(if (ReturnCode.isSuccess(result.returnCode)) result.mediaInformation else null)
                    if (cleanupDone.get() && activeDone.get() === probeDone) releaseLeases()
                }, null, 5000)
                id = probeSession.sessionId
                val media = withTimeoutOrNull(60_000L) { probeDone.await() }
                    ?: error("Không đọc được thông tin tệp hoặc đã quá thời gian cho phép")
                currentCoroutineContext().ensureActive()
                val source = probe(context,uri,media)
                val input = readParameter(context,uri)
                val pipePath = checkNotNull(FFmpegKitConfig.registerNewFFmpegPipe(context.applicationContext)) {
                    "Không tạo được luồng phân tích"
                }
                pipe = pipePath
                val reader = Os.open(pipePath,OsConstants.O_RDONLY or OsConstants.O_NONBLOCK,0)
                fd = reader
                NativeAudioAnalyzer(source.sampleRate,source.channels,source.integerBits).use { native ->
                    // Explicit sample-format conversion is the only permitted
                    // conversion. Reject a changed rate/layout instead of silently
                    // resampling/downmixing; fail rather than publish partial audio.
                    val command = AudioAnalysisDecodeCommand.build(input,pipePath,source)
                    id = -1L
                    activeDone.set(completed)
                    val session = FFmpegKit.executeAsync(command) { result ->
                        completed.complete(ReturnCode.isSuccess(result.returnCode))
                        if (cleanupDone.get() && activeDone.get() === completed) releaseLeases()
                    }
                    id = session.sessionId
                    val frameBytes = source.channels*8
                    val bytes = ByteArray(NativeAudioAnalyzer.BLOCK_FRAMES*frameBytes)
                    val direct = ByteBuffer.allocateDirect(bytes.size).order(ByteOrder.LITTLE_ENDIAN)
                    val block = DoubleArray(NativeAudioAnalyzer.BLOCK_VALUES)
                    val timeline = AnalysisTimeline()
                    val findings = AnalysisFindings(source.sampleRate)
                    var pending = 0
                    var completionObserved = false
                    var lastRead = SystemClock.elapsedRealtime()
                    var lastProgress = 0L

                    fun process(count: Int) {
                        require(count > 0 && count % frameBytes == 0) { "Luồng PCM bị thiếu mẫu ở cuối tệp" }
                        direct.clear()
                        direct.put(bytes,0,count)
                        direct.flip()
                        native.process(direct,count/frameBytes,block)
                        findings.add(timeline.frames,count/frameBytes,block)
                        timeline.add(count/frameBytes,block)
                    }
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val n = try {
                            Os.read(reader,bytes,pending,bytes.size-pending)
                        } catch (error: ErrnoException) {
                            if (error.errno == OsConstants.EAGAIN || error.errno == OsConstants.EINTR) 0 else throw error
                        }
                        val now = SystemClock.elapsedRealtime()
                        if (n <= 0) {
                            if (completed.isCompleted) {
                                require(completed.await()) { "FFmpeg không giải mã hoàn chỉnh được tệp" }
                                if (completionObserved) break
                                // Confirm EOF after the callback: the last read may
                                // have raced with the final producer write.
                                completionObserved = true
                                continue
                            }
                            require(now-lastRead < 120_000L) { "Không nhận được âm thanh trong thời gian cho phép" }
                            delay(5)
                            continue
                        }
                        completionObserved = false
                        lastRead = now
                        pending += n
                        if (pending == bytes.size) {
                            process(pending)
                            pending = 0
                        }
                        if (now-lastProgress >= 200L) {
                            val ms = timeline.frames*1000L/source.sampleRate
                            val percent = source.durationMs?.takeIf { it > 0 }
                                ?.let { (ms.toDouble()/it).toFloat().coerceIn(0f,0.98f) }
                            onProgress(AudioAnalysisProgress("Đang phân tích ${ms/1000} giây âm thanh",percent))
                            lastProgress = now
                        }
                    }
                    if (pending > 0) process(pending)
                    currentCoroutineContext().ensureActive()
                    require(timeline.frames > 0L) { "Không có mẫu âm thanh để phân tích" }
                    onProgress(AudioAnalysisProgress("Đang tổng hợp kết quả...",0.99f))
                    AudioAnalysisReport.fromNative(source,native.finish(),timeline.points(),findings.finish())
                }
            } finally {
                val done = activeDone.get()
                if (id >= 0L && done?.isCompleted == false) runCatching { FFmpegKit.cancel(id) }
                fd?.let { runCatching { Os.close(it) } }
                if (id >= 0L && done?.isCompleted == false) withContext(NonCancellable) {
                    withTimeoutOrNull(5_000L) { done.await() }
                }
                pipe?.let { runCatching { FFmpegKitConfig.closeFFmpegPipe(it) } }
                cleanupDone.set(true)
                if (id < 0L || done?.isCompleted != false) releaseLeases()
                // A late completion releases its own gate lease only.
            }
        }
}
