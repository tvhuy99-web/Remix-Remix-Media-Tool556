package com.aistudio.mediatool.core.spatial

import android.content.BroadcastReceiver
import com.aistudio.mediatool.core.MediaCachePins
import com.aistudio.mediatool.core.SpatialStorageBudget
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Build
import androidx.core.content.ContextCompat
import com.aistudio.mediatool.core.media.MediaEngine
import com.aistudio.mediatool.core.media.MediaProcessingForegroundController
import com.aistudio.mediatool.core.media.OwnedFfmpeg
import com.arthenica.ffmpegkit.ReturnCode
import com.arthenica.ffmpegkit.FFmpegKitConfig
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/**
 * Sample-accurate multi-object real-time 3D player.
 * Supports both 2/4-stem separation layers AND up to 6 independent user-chosen speakers
 * (with different durations and optional per-speaker looping).
 */
class MultiLayerAudioPlayer(
    context: Context,
    initialConfig: SoundstageConfig = SoundstageConfig(),
    private val onInitError: ((String) -> Unit)? = null,
) {
    data class LoadedStemTrack(
        val layer: SoundstageLayer,
        val sourceFile: File,
        val pcmFile: File,
        val frames: Long = 0L,
        val speakerId: String? = null,
        val sourceUriText: String? = null,
        val sampleRate: Int = DEFAULT_SAMPLE_RATE,
    )

    private class BufferedStereoPcmReader(private val raf: RandomAccessFile) {
        private val buffer = ByteArray(65536) // 64 KB = 8,192 stereo float32 frames
        private val byteBuf = ByteBuffer.wrap(buffer).order(ByteOrder.LITTLE_ENDIAN)
        private var bufPos = 0
        private var bufLimit = 0
        private var nextFramePos = 0L

        fun seekFrame(frame: Long) {
            if (frame == nextFramePos) return
            bufPos = 0
            bufLimit = 0
            raf.seek(frame * BYTES_PER_FRAME)
            nextFramePos = frame
        }

        fun readFrames(dstFlat: FloatArray, dstFloatOffset: Int, maxFrames: Int): Int {
            var totalRead = 0
            while (totalRead < maxFrames) {
                val availBytes = bufLimit - bufPos
                if (availBytes < BYTES_PER_FRAME) {
                    if (availBytes > 0) {
                        System.arraycopy(buffer, bufPos, buffer, 0, availBytes)
                    }
                    val n = raf.read(buffer, availBytes, buffer.size - availBytes)
                    if (n <= 0) break
                    bufPos = 0
                    bufLimit = availBytes + n
                }
                val availFrames = (bufLimit - bufPos) / BYTES_PER_FRAME
                if (availFrames <= 0) break
                val take = minOf(maxFrames - totalRead, availFrames)
                byteBuf.position(bufPos)
                var dstIdx = dstFloatOffset + totalRead * 2
                for (i in 0 until take) {
                    dstFlat[dstIdx++] = byteBuf.float
                    dstFlat[dstIdx++] = byteBuf.float
                }
                bufPos += take * BYTES_PER_FRAME
                totalRead += take
                nextFramePos += take.toLong()
            }
            return totalRead
        }

        fun close() {
            raf.close()
        }
    }

    private val context = context.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val released = AtomicBoolean(false)
    private val audioManager = this.context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
    private var focusRequest: AudioFocusRequest? = null
    @Volatile private var hasAudioFocus = false
    @Volatile private var focusDuckGain = 1.0f
    private var noisyReceiverRegistered = false

    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            -> {
                hasAudioFocus = false
                focusDuckGain = 1.0f
                pause()
            }
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                focusDuckGain = 0.25f
            }
            AudioManager.AUDIOFOCUS_GAIN -> {
                hasAudioFocus = true
                focusDuckGain = 1.0f
            }
        }
    }

    private val becomingNoisyReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                pause()
            }
        }
    }

    init {
        runCatching {
            ContextCompat.registerReceiver(
                this.context,
                becomingNoisyReceiver,
                IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            noisyReceiverRegistered = true
        }
    }

    private fun requestPlaybackAudioFocus(): Boolean {
        val am = audioManager ?: return false
        if (hasAudioFocus) return true
        val granted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val req = focusRequest ?: AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .build(),
                )
                .setWillPauseWhenDucked(false)
                .setOnAudioFocusChangeListener(audioFocusListener)
                .build()
                .also { focusRequest = it }
            am.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(
                audioFocusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN,
            ) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
        }
        if (granted) {
            hasAudioFocus = true
            focusDuckGain = 1.0f
        }
        return granted
    }

    private fun abandonPlaybackAudioFocus() {
        val am = audioManager ?: return
        if (!hasAudioFocus) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { runCatching { am.abandonAudioFocusRequest(it) } }
        } else {
            @Suppress("DEPRECATION")
            runCatching { am.abandonAudioFocus(audioFocusListener) }
        }
        hasAudioFocus = false
        focusDuckGain = 1.0f
    }
    private val desiredConfig = AtomicReference(initialConfig.normalized())
    private val customSpeakerPoses = AtomicReference<List<LayerSpatialPose>?>(null)
    @Volatile private var desiredYawDeg = 0f
    @Volatile private var desiredPitchDeg = 0f
    private val playing = AtomicBoolean(false)
    private val seekTargetFrame = AtomicLong(-1L)

    private val _hrtfStatus = MutableStateFlow(PreviewHrtfStatus())
    internal val hrtfStatus = _hrtfStatus.asStateFlow()
    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()

    private val _positionMs = MutableStateFlow(0L)
    val positionMs: StateFlow<Long> = _positionMs.asStateFlow()

    private val _durationMs = MutableStateFlow(0L)
    val durationMs: StateFlow<Long> = _durationMs.asStateFlow()

    private val loadMutex = Mutex()
    private val activeLoad = AtomicReference<Job?>(null)
    private val releaseComplete = CompletableDeferred<Unit>()
    private val playbackLock = Any()
    private var loading = false // guarded by playbackLock
    @Volatile private var loadedTracks: List<LoadedStemTrack> = emptyList()
    @Volatile private var totalFrames: Long = 0L
    @Volatile private var activeSampleRate: Int = DEFAULT_SAMPLE_RATE
    private var playbackJob: Job? = null
    private var cacheDir: File? = null

    private val _stemQuality = MutableStateFlow<StemQualityInspector.Report?>(null)
    internal val stemQuality = _stemQuality.asStateFlow()

    fun currentTracks(): List<LoadedStemTrack> = loadedTracks

    fun currentSampleRate(): Int = activeSampleRate

    private fun probeSampleRate(file: File): Int? {
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(file.absolutePath)
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                if (fmt.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/") &&
                    fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                ) {
                    val sr = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (sr in 8_000..192_000) return sr
                }
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    private fun probeSampleRate(uri: Uri): Int? {
        if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
            return probeSampleRate(File(uri.path!!))
        }
        val extractor = MediaExtractor()
        return try {
            extractor.setDataSource(context, uri, null)
            for (i in 0 until extractor.trackCount) {
                val fmt = extractor.getTrackFormat(i)
                if (fmt.getString(MediaFormat.KEY_MIME).orEmpty().startsWith("audio/") &&
                    fmt.containsKey(MediaFormat.KEY_SAMPLE_RATE)
                ) {
                    val sr = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    if (sr in 8_000..192_000) return sr
                }
            }
            null
        } catch (_: Exception) {
            null
        } finally {
            runCatching { extractor.release() }
        }
    }

    fun updateConfig(config: SoundstageConfig) {
        desiredConfig.set(config.normalized())
    }

    fun updateSpeakerPoses(poses: List<LayerSpatialPose>?) {
        customSpeakerPoses.set(poses?.map { it.normalized() })
    }

    fun updateListenerOrientation(yawDeg: Float, pitchDeg: Float) {
        desiredYawDeg = yawDeg
        desiredPitchDeg = pitchDeg
    }

    private suspend fun loadExclusive(action: suspend () -> Boolean): Boolean = withContext(Dispatchers.IO) {
        loadMutex.withLock {
            synchronized(playbackLock) {
                if (released.get()) return@withLock false
                loading = true
            }
            val owner = checkNotNull(currentCoroutineContext()[Job])
            activeLoad.set(owner)
            try {
                if (released.get()) owner.cancel()
                owner.ensureActive()
                action()
            } finally {
                activeLoad.compareAndSet(owner, null)
                synchronized(playbackLock) { loading = false }
            }
        }
    }

    suspend fun loadStems(stems: List<Pair<SoundstageLayer, File>>, referenceUri: Uri? = null): Boolean = loadExclusive {
        if (stems.isEmpty() || stems.size > MAX_SPEAKERS ||
            stems.map { it.first }.distinct().size != stems.size ||
            stems.any { !it.second.isFile || it.second.length() <= 0L }) return@loadExclusive false
        stopPlaybackSuspend()
        val previousCache = cacheDir
        val workDir = File(context.cacheDir, "soundstage_multilayer_${java.util.UUID.randomUUID()}")
        val decodeTaskId = "soundstage_decode_${java.util.UUID.randomUUID()}"
        var committedLoad = false
        var foreground = false
        var pinned = false
        try {
            MediaProcessingForegroundController.acquire(context, decodeTaskId, "Đang nạp lớp âm thanh 3D")
            foreground = true
            check(workDir.mkdirs()) { "Không thể tạo bộ nhớ tạm cho lớp âm thanh" }
            MediaCachePins.pin(workDir)
            pinned = true
            val decoded = mutableListOf<LoadedStemTrack>()
            var maxFrames = 0L
            val targetRate = MediaCachePins.retainFiles(stems.map { it.second }).use {
                val probedRate = stems.mapNotNull { probeSampleRate(it.second) }.maxOrNull() ?: DEFAULT_SAMPLE_RATE
                for ((index, pair) in stems.withIndex()) {
                    currentCoroutineContext().ensureActive()
                    val (layer, source) = pair
                    SpatialStorageBudget.requireDecode(source, workDir, 2)
                    val pcm = File(workDir, "stem_${index}_${layer.name.lowercase()}.f32")
                    val cmd = "-y -i \"${source.absolutePath}\" -map 0:a:0 -vn -ac 2 -ar $probedRate -c:a pcm_f32le -f f32le \"${pcm.absolutePath}\""
                    val session = OwnedFfmpeg.execute(cmd)
                    if (!ReturnCode.isSuccess(session.returnCode) || !pcm.isFile ||
                        pcm.length() < BYTES_PER_FRAME || pcm.length() % BYTES_PER_FRAME != 0L) return@loadExclusive false
                    val frames = pcm.length() / BYTES_PER_FRAME
                    maxFrames = maxOf(maxFrames, frames)
                    decoded += LoadedStemTrack(layer = layer, sourceFile = source, pcmFile = pcm, frames = frames, sampleRate = probedRate)
                }
                probedRate
            }
            if (maxFrames <= 0L) return@loadExclusive false
            MediaProcessingForegroundController.update(context, decodeTaskId, "Đang kiểm tra độ dài, pha và chất lượng các lớp")
            val reference = File(workDir, "quality_reference.f32")
            var referenceReason: String? = if (referenceUri == null) "Chưa xác minh được tệp gốc của bộ lớp." else null
            val quality = try {
                val usable = if (referenceUri == null) false else try {
                    SpatialStorageBudget.requireFree(workDir, SpatialStorageBudget.framesBytes(maxFrames), "đối chiếu tệp gốc")
                    val input = if (referenceUri.scheme == "file") referenceUri.path else
                        FFmpegKitConfig.getSafParameterForRead(context, referenceUri)
                    check(!input.isNullOrBlank())
                    val command = "-y -i \"$input\" -map 0:a:0 -vn -ac 2 -ar $targetRate -c:a pcm_f32le -f f32le \"${reference.absolutePath}\""
                    val result = OwnedFfmpeg.execute(command)
                    check(ReturnCode.isSuccess(result.returnCode) && reference.length() >= 8L && reference.length() % 8L == 0L)
                    true
                } catch (cancelled: CancellationException) { throw cancelled }
                catch (_: Exception) { referenceReason = "Không đọc được tệp gốc hoặc không đủ dung lượng đối chiếu."; false }
                StemQualityInspector.inspect(decoded.map { it.pcmFile }, reference.takeIf { usable }, referenceReason, targetRate)
            } finally { reference.delete() }
            currentCoroutineContext().ensureActive()
            // No suspension between admission and publication. Old PCM is still owned
            // until the new snapshot is complete. Existing export readers retain it.
            synchronized(playbackLock) {
                check(!released.get()) { "Trình phát đã đóng" }
                cacheDir = workDir
                loadedTracks = decoded.toList()
                activeSampleRate = targetRate
                customSpeakerPoses.set(null)
                _stemQuality.value = quality
                totalFrames = maxFrames
                seekTargetFrame.set(-1L)
                _positionMs.value = 0L
                _durationMs.value = maxFrames * 1_000L / targetRate
                committedLoad = true
            }
            previousCache?.let { dir ->
                try { MediaCachePins.deleteWhenUnused(dir, recursively = true) }
                finally { MediaCachePins.unpin(dir) }
            }
            true
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            onInitError?.invoke(error.message ?: "Không thể nạp lớp âm thanh")
            false
        } finally {
            if (!committedLoad) {
                try { MediaCachePins.deleteWhenUnused(workDir, recursively = true) }
                finally { if (pinned) MediaCachePins.unpin(workDir) }
            }
            if (foreground) MediaProcessingForegroundController.release(context, decodeTaskId, "decode_finished")
        }
    }

    /**
     * Loads up to 6 independent user-chosen audio/video URIs for Multi-Speaker Room mode.
     * Reuses already-decoded PCM cache files for unchanged speaker URIs so adding/removing a
     * speaker stays fast.
     */
    suspend fun loadSpeakers(
        speakers: List<SoundstageSpeakerSlot>,
        mediaEngine: MediaEngine,
    ): Boolean = loadExclusive {
        stopPlaybackSuspend()
        if (speakers.isEmpty()) {
            cleanupCache()
            customSpeakerPoses.set(emptyList())
            return@loadExclusive true
        }

        val decodeTaskId = "soundstage_speakers_${System.currentTimeMillis()}"
        MediaProcessingForegroundController.acquire(context, decodeTaskId, "Đang nạp loa cho Phòng 3D")
        val newPcm = mutableListOf<File>()
        val previousCache = cacheDir
        var committedLoad = false
        try {
            val existingById = loadedTracks.associateBy { it.speakerId }
            val workDir = cacheDir?.takeIf { it.isDirectory }
                ?: File(context.cacheDir, "soundstage_speakers_${java.util.UUID.randomUUID()}").apply { mkdirs() }
                    .also { cacheDir = it; MediaCachePins.pin(it) }

            val targetSlots = speakers.take(MAX_SPEAKERS)
            val targetRate = targetSlots.mapNotNull { slot ->
                probeSampleRate(Uri.parse(slot.sourceUriText))
                    ?: existingById[slot.id]?.takeIf { it.sourceUriText == slot.sourceUriText }?.sampleRate
            }.maxOrNull() ?: DEFAULT_SAMPLE_RATE
            val decoded = mutableListOf<LoadedStemTrack>()
            var maxFrames = 0L
            for ((index, slot) in targetSlots.withIndex()) {
                val cached = existingById[slot.id]
                if (cached != null && cached.sourceUriText == slot.sourceUriText && cached.pcmFile.isFile && cached.frames > 0L && cached.sampleRate == targetRate) {
                    decoded += cached
                    if (cached.frames > maxFrames) maxFrames = cached.frames
                    continue
                }
                val uri = Uri.parse(slot.sourceUriText)
                val localRaw = File(workDir, "src_${slot.id}.bin")
                // Stage replacements separately; a failed decode must not overwrite an active cache file.
                val pcm = File(workDir, "spk_${index}_${slot.id}_${java.util.UUID.randomUUID()}.f32")
                newPcm += pcm
                try {
                    val copied = runCatching {
                        SpatialStorageBudget.requireFree(workDir, SpatialStorageBudget.uriBytes(context, uri) ?: 0L, "sao chép tệp loa")
                        if (uri.scheme == "file" && !uri.path.isNullOrBlank()) {
                            File(uri.path!!).inputStream().use { input ->
                                SpatialStorageBudget.copyChecked(input, localRaw)
                            }
                        } else {
                            context.contentResolver.openInputStream(uri)?.use { input ->
                                SpatialStorageBudget.copyChecked(input, localRaw)
                            } ?: error("Không thể mở tệp loa")
                        }
                        localRaw.isFile && localRaw.length() > 0L
                    }.getOrThrow()
                    if (!copied) return@loadExclusive false
                    SpatialStorageBudget.requireDecode(localRaw, workDir, 2)
                    val cmd = "-y -i \"${localRaw.absolutePath}\" -map 0:a:0? -vn -ac 2 -ar $targetRate -c:a pcm_f32le -f f32le \"${pcm.absolutePath}\""
                    val session = OwnedFfmpeg.execute(cmd)
                    if (!ReturnCode.isSuccess(session.returnCode) || !pcm.isFile || pcm.length() < BYTES_PER_FRAME || pcm.length() % BYTES_PER_FRAME != 0L) {
                        pcm.delete()
                        return@loadExclusive false
                    }
                    val frames = pcm.length() / BYTES_PER_FRAME
                    if (frames > maxFrames) maxFrames = frames
                    decoded += LoadedStemTrack(
                        layer = SoundstageLayer.OTHER,
                        sourceFile = pcm,
                        pcmFile = pcm,
                        frames = frames,
                        speakerId = slot.id,
                        sourceUriText = slot.sourceUriText,
                        sampleRate = targetRate,
                    )
                } finally {
                    localRaw.delete()
                }
            }

            if (decoded.isEmpty() || maxFrames <= 0L) {
                return@loadExclusive false
            }

            currentCoroutineContext().ensureActive()
            check(!released.get()) { "Trình phát đã đóng" }
            synchronized(playbackLock) {
                check(!released.get()) { "Trình phát đã đóng" }
                loadedTracks = decoded.toList()
                activeSampleRate = targetRate
                totalFrames = maxFrames
                seekTargetFrame.set(-1L)
                customSpeakerPoses.set(speakers.take(decoded.size).map { it.pose.normalized() })
                _stemQuality.value = null
                _positionMs.value = 0L
                _durationMs.value = maxFrames * 1_000L / targetRate
                committedLoad = true
            }
            // Retire stale PCM only after publishing the complete replacement.
            val keepPcmPaths = decoded.map { it.pcmFile.absolutePath }.toSet()
            workDir.listFiles()?.forEach { f ->
                if (f.absolutePath !in keepPcmPaths) MediaCachePins.deleteWhenUnused(f)
            }
            true
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            onInitError?.invoke(error.message ?: "Không thể nạp loa")
            false
        } finally {
            if (!committedLoad) {
                newPcm.forEach { it.delete() }
                if (previousCache == null && loadedTracks.isEmpty()) cleanupCache()
            }
            MediaProcessingForegroundController.release(context, decodeTaskId, "speakers_decode_finished")
        }
    }

    fun play(): Unit = synchronized(playbackLock) {
        if (released.get() || loading || loadedTracks.isEmpty() || playing.get()) return@synchronized
        if (!requestPlaybackAudioFocus()) {
            onInitError?.invoke("Không thể xin quyền phát âm thanh. Hãy thử lại.")
            return@synchronized
        }
        playing.set(true)
        _isPlaying.value = true
        if (playbackJob?.isActive != true) startPlaybackLoop()
        Unit
    }

    fun pause() = synchronized(playbackLock) {
        playing.set(false)
        _isPlaying.value = false
        abandonPlaybackAudioFocus()
    }

    fun seekTo(ms: Long) {
        if (totalFrames <= 0L) return
        val clampedMs = ms.coerceIn(0L, _durationMs.value)
        val frame = (clampedMs * activeSampleRate / 1_000L).coerceIn(0L, totalFrames - 1L)
        seekTargetFrame.set(frame)
        _positionMs.value = clampedMs
    }

    fun release() {
        if (!released.compareAndSet(false, true)) return
        activeLoad.get()?.cancel()
        pause()
        if (noisyReceiverRegistered) {
            noisyReceiverRegistered = false
            runCatching { context.unregisterReceiver(becomingNoisyReceiver) }
        }
        // Wait for all load/playback owners before retiring the PCM.
        scope.launch {
            try {
                loadMutex.withLock {
                    stopPlaybackSuspend()
                    cleanupCache()
                }
            } finally {
                releaseComplete.complete(Unit)
                scope.cancel()
            }
        }
    }

    internal suspend fun releaseAndAwait() {
        release()
        releaseComplete.await()
    }

    /** Release idle DSP before heavy work without changing PCM or playhead. */
    suspend fun releaseIdleEngineForHeavyWork() {
        loadExclusive {
            if (!playing.get()) stopPlaybackSuspend()
            true
        }
    }

    private suspend fun stopPlaybackSuspend() {
        val job = synchronized(playbackLock) {
            playing.set(false)
            _isPlaying.value = false
            abandonPlaybackAudioFocus()
            playbackJob.also { playbackJob = null }
        }
        withContext(NonCancellable) { job?.cancelAndJoin() }
        currentCoroutineContext().ensureActive()
    }

    private fun cleanupCache() {
        loadedTracks = emptyList()
        _stemQuality.value = null
        totalFrames = 0L
        seekTargetFrame.set(-1L)
        _positionMs.value = 0L
        _durationMs.value = 0L
        cacheDir?.let { dir ->
            try { MediaCachePins.deleteWhenUnused(dir, recursively = true) } finally { MediaCachePins.unpin(dir) }
        }
        cacheDir = null
    }

    private fun readTrackBlock(
        reader: BufferedStereoPcmReader,
        seam: SpatialLoopSeam,
        trackFrames: Long,
        startFrame: Long,
        framesToRead: Int,
        loop: Boolean,
        dstFlat: FloatArray,
        dstFloatOffset: Int,
    ) {
        if (trackFrames <= 0L || framesToRead <= 0) return
        var filled = 0
        var cursor = if (loop) startFrame % trackFrames else startFrame
        while (filled < framesToRead) {
            if (cursor >= trackFrames) {
                if (!loop) break
                cursor %= trackFrames
            }
            val want = minOf((framesToRead - filled).toLong(), trackFrames - cursor).toInt()
            if (want <= 0) break
            reader.seekFrame(cursor)
            val got = reader.readFrames(dstFlat, dstFloatOffset + filled * 2, want)
            check(got == want) { "Tệp PCM bị thiếu mẫu; hãy nạp lại nguồn âm thanh." }
            if (loop) seam.apply(dstFlat, dstFloatOffset + filled * 2, got, cursor, startFrame + filled, totalFrames)
            filled += got
            cursor += got.toLong()
        }
    }

    private fun startPlaybackLoop() {
        val tracks = loadedTracks
        if (tracks.isEmpty()) return

        playbackJob = scope.launch {
            _hrtfStatus.value = PreviewHrtfStatus(pending = true, requestedPath = desiredConfig.get().customSofaPath)
            val numObjects = tracks.size
            val rate = tracks.first().sampleRate.coerceIn(8_000, 192_000)
            val minBuf = AudioTrack.getMinBufferSize(
                rate,
                AudioFormat.CHANNEL_OUT_STEREO,
                AudioFormat.ENCODING_PCM_FLOAT,
            ).coerceAtLeast(BLOCK_FRAMES * BYTES_PER_FRAME * 4)

            val audioTrack = try { AudioTrack.Builder()
                .setAudioAttributes(
                    AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_MEDIA)
                        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        .apply {
                            if (Build.VERSION.SDK_INT >= 32) {
                                setIsContentSpatialized(true)
                                setSpatializationBehavior(AudioAttributes.SPATIALIZATION_BEHAVIOR_NEVER)
                            }
                        }
                        .build(),
                )
                .setAudioFormat(
                    AudioFormat.Builder()
                        .setSampleRate(rate)
                        .setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .build(),
                )
                .setBufferSizeInBytes(if (Build.VERSION.SDK_INT >= 24) maxOf(minBuf, BLOCK_FRAMES * BYTES_PER_FRAME * 8) else minBuf)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            } catch (error: Exception) {
                playing.set(false)
                _isPlaying.value = false
                abandonPlaybackAudioFocus()
                _hrtfStatus.value = PreviewHrtfStatus()
                onInitError?.invoke(error.message ?: "Không thể mở thiết bị phát Float32.")
                return@launch
            }

            var appliedConfig = desiredConfig.get()
            var appliedCustomPoses = customSpeakerPoses.get()
            var appliedYaw = 0f
            var appliedPitch = 0f
            fun eqKey(cfg: SoundstageConfig) =
                "${cfg.headphoneEqPreset}|${cfg.customEqPath}|${cfg.bassBoostDb}|${cfg.trebleBoostDb}"
            fun resolveEq(cfg: SoundstageConfig) = HeadphoneEqParser.resolveWithTone(
                cfg.headphoneEqPreset, cfg.customEqPath, cfg.bassBoostDb, cfg.trebleBoostDb)
            var activeEqKey = eqKey(appliedConfig)
            var failedEqKey: String? = null
            var failedSofaKey: String? = null
            data class PreparedMulti(val handle: MultiSpatialSessionHandle, val eqKey: String)
            val preparation = SpatialPreparation<PreparedMulti>("multi-spatial-loader") { it.handle.close() }
            val eqPreparation = SpatialPreparation<HeadphoneEqProfile>("multi-spatial-eq-loader")
            var previousSession: MultiSpatialSessionHandle? = null
            var transition: SpatialTransition? = null
            var activeSofaPath = appliedConfig.customSofaPath
            fun finishTransition() {
                previousSession?.let { preparation.retire(PreparedMulti(it, activeEqKey)) }
                previousSession = null
                if (transition != null) _hrtfStatus.value = PreviewHrtfStatus(loaded = true, activePath = activeSofaPath)
                transition = null
            }
            var activeSpeed = appliedConfig.playbackSpeed
            var activePitch = appliedConfig.pitchSemitones

            fun applyAudioTrackPlaybackParams(cfg: SoundstageConfig) {
                val params = audioTrack.playbackParams
                params.speed = cfg.playbackSpeed
                params.pitch = cfg.pitchFactor()
                try {
                    audioTrack.playbackParams = params
                    val actual = audioTrack.playbackParams
                    check(kotlin.math.abs(actual.speed - cfg.playbackSpeed) <= 0.005f &&
                        kotlin.math.abs(actual.pitch - cfg.pitchFactor()) <= 0.005f)
                } catch (error: Exception) {
                    throw IllegalStateException("Thiết bị không áp dụng được tốc độ hoặc cao độ đã chọn; đã dừng phát.", error)
                }
            }

            var nativeSession: MultiSpatialSessionHandle? = null
            val readers = mutableListOf<BufferedStereoPcmReader>()
            try {
                check(audioTrack.state == AudioTrack.STATE_INITIALIZED &&
                    audioTrack.sampleRate == rate && audioTrack.channelCount == 2 &&
                    audioTrack.audioFormat == AudioFormat.ENCODING_PCM_FLOAT) {
                    "Thiết bị không mở được đường phát Float32 stereo $rate Hz."
                }
                var activeSession = RealtimeSpatialBridge.createMultiSession(
                    sampleRate = rate,
                    numObjects = numObjects,
                    frameSize = BLOCK_FRAMES,
                    sofaPath = activeSofaPath,
                )
                nativeSession = activeSession
                check(activeSofaPath == null || activeSession.isSofaLoaded()) { "Không nạp được HRTF đã chọn." }

                fun currentPoseFor(idx: Int, cfg: SoundstageConfig, custom: List<LayerSpatialPose>?): LayerSpatialPose {
                    if (custom != null && idx in custom.indices) return custom[idx]
                    return cfg.poseFor(tracks[idx].layer)
                }

                fun pushAllParams(sess: MultiSpatialSessionHandle, cfg: SoundstageConfig, custom: List<LayerSpatialPose>?) {
                    sess.updateGlobal(cfg)
                    tracks.forEachIndexed { idx, _ ->
                        sess.updateObject(idx, currentPoseFor(idx, cfg, custom))
                    }
                }
                pushAllParams(activeSession, appliedConfig, appliedCustomPoses)
                activeSession.setHeadphoneEq(resolveEq(appliedConfig))
                activeSession.reset()
                _hrtfStatus.value = PreviewHrtfStatus(loaded = true, activePath = activeSofaPath)
                applyAudioTrackPlaybackParams(appliedConfig)

                for (t in tracks) {
                    val reader = RandomAccessFile(t.pcmFile, "r")
                    try {
                        check(reader.length() == Math.multiplyExact(t.frames, BYTES_PER_FRAME.toLong())) {
                            "Dữ liệu PCM không đầy đủ."
                        }
                        readers += BufferedStereoPcmReader(reader)
                    } catch (error: Throwable) {
                        reader.close()
                        throw error
                    }
                }
                // Read endpoint samples once, not at each wrap or render block.
                val loopSeams = tracks.mapIndexed { idx, track ->
                    val reader = readers[idx]
                    val n = minOf(track.frames, 2L).toInt()
                    val head = FloatArray(n * 2)
                    val tail = FloatArray(n * 2)
                    reader.seekFrame(0L)
                    check(reader.readFrames(head, 0, n) == n)
                    reader.seekFrame(track.frames - n)
                    check(reader.readFrames(tail, 0, n) == n)
                    SpatialLoopSeam(track.frames, rate, head, tail)
                }
                val flatInputs = FloatArray(numObjects * BLOCK_FRAMES * 2)
                val mixedOutput = FloatArray(BLOCK_FRAMES * 2)
                val previousOutput = FloatArray(BLOCK_FRAMES * 2)
                var drainRemaining = -1
                var drainWaitStarted = 0L
                var queuedFrames = 0L
                var playedFrames = 0L
                var headLast = audioTrack.playbackHeadPosition.toLong() and 0xffffffffL
                fun updatePlayedFrames() {
                    val now = audioTrack.playbackHeadPosition.toLong() and 0xffffffffL
                    playedFrames += (now - headLast) and 0xffffffffL
                    headLast = now
                }
                fun resetTrackClock() {
                    queuedFrames = 0L
                    playedFrames = 0L
                    headLast = audioTrack.playbackHeadPosition.toLong() and 0xffffffffL
                }
                val performance = SpatialPerformanceMonitor("multi_layer_speaker")
                val bufferController = SpatialAudioBufferController(audioTrack, BLOCK_FRAMES, minBuf / BYTES_PER_FRAME, "multi_layer_speaker")
                var duckEnvelope = 1f
                fun writeOutput(frames: Int) {
                    val samples = frames * 2
                    val targetDuck = focusDuckGain
                    val step = 1f / (rate * 0.02f)
                    for (i in 0 until frames) {
                        duckEnvelope += (targetDuck - duckEnvelope).coerceIn(-step, step)
                        mixedOutput[2 * i] *= duckEnvelope
                        mixedOutput[2 * i + 1] *= duckEnvelope
                    }
                    var offset = 0
                    while (offset < samples && isActive) {
                        val count = audioTrack.write(mixedOutput, offset, samples - offset, AudioTrack.WRITE_BLOCKING)
                        check(count > 0 && count % 2 == 0) { "AudioTrack write failed: $count" }
                        offset += count
                        queuedFrames += count / 2
                    }
                    updatePlayedFrames()
                    bufferController.observe(performance.sampleTrack(audioTrack))
                }
                fun renderBlock() {
                    val started = System.nanoTime()
                    activeSession.processMultiInterleaved(flatInputs, mixedOutput, BLOCK_FRAMES)
                    val fade = transition
                    val old = previousSession
                    if (fade != null && old != null) {
                        old.processMultiInterleaved(flatInputs, previousOutput, BLOCK_FRAMES)
                        fade.mix(previousOutput, mixedOutput, BLOCK_FRAMES)
                        if (fade.finished) finishTransition()
                    }
                    performance.recordRender(System.nanoTime() - started, BLOCK_FRAMES, rate, activeSpeed)
                }
                var currentFrame = (_positionMs.value * rate / 1_000L).coerceIn(0L, totalFrames)

                if (playing.get() && !released.get()) audioTrack.play()
                while (isActive && !released.get()) {
                    if (!playing.get()) {
                        if (audioTrack.playState == AudioTrack.PLAYSTATE_PLAYING) {
                            audioTrack.pause()
                        }
                        performance.markTrackIdle()
                        bufferController.markIdle()
                        _isPlaying.first { it }
                        drainWaitStarted = 0L
                        continue
                    } else if (audioTrack.playState != AudioTrack.PLAYSTATE_PLAYING) {
                        audioTrack.play()
                    }

                    val pendingSeek = seekTargetFrame.getAndSet(-1L)
                    if (pendingSeek >= 0L) {
                        currentFrame = pendingSeek.coerceIn(0L, totalFrames)
                        audioTrack.pause()
                        audioTrack.flush()
                        activeSession.reset()
                        finishTransition()
                        drainRemaining = -1
                        drainWaitStarted = 0L
                        resetTrackClock()
                        if (playing.get()) audioTrack.play()
                    }

                    if (currentFrame >= totalFrames) {
                        if (drainRemaining < 0) {
                            drainRemaining = maxOf(activeSession.drainFrames(), previousSession?.drainFrames() ?: 0)
                        }
                        if (drainRemaining > 0) {
                            Arrays.fill(flatInputs, 0f)
                            renderBlock()
                            val count = minOf(BLOCK_FRAMES, drainRemaining)
                            writeOutput(count)
                            drainRemaining -= count
                            continue
                        }
                        // The AudioTrack buffer is not empty merely because the last write returned.
                        updatePlayedFrames()
                        if (playedFrames < queuedFrames) {
                            val now = android.os.SystemClock.elapsedRealtime()
                            if (drainWaitStarted == 0L) drainWaitStarted = now
                            if (now - drainWaitStarted < 5_000L) {
                                delay(10)
                                continue
                            }
                            onInitError?.invoke("Thiết bị âm thanh không xác nhận đã phát hết bộ đệm.")
                        }
                        drainWaitStarted = 0L
                        audioTrack.pause()
                        audioTrack.flush()
                        resetTrackClock()
                        currentFrame = 0L
                        drainRemaining = -1
                        _positionMs.value = 0L
                        playing.set(false)
                        _isPlaying.value = false
                        activeSession.reset()
                        finishTransition()
                        abandonPlaybackAudioFocus()
                        continue
                    }

                    val curYaw = desiredYawDeg
                    val curPitch = desiredPitchDeg
                    if (kotlin.math.abs(curYaw - appliedYaw) > 0.25f || kotlin.math.abs(curPitch - appliedPitch) > 0.25f) {
                        activeSession.updateListenerOrientation(curYaw, curPitch)
                        previousSession?.updateListenerOrientation(curYaw, curPitch)
                        appliedYaw = curYaw
                        appliedPitch = curPitch
                    }

                    val target = desiredConfig.get()
                    val targetCustom = customSpeakerPoses.get()
                    val sofaKey = target.customSofaPath.orEmpty()
                    if (transition == null) {
                        preparation.take()?.let { ready ->
                            val prepared = ready.result.getOrNull()
                            if (ready.key != sofaKey || target.customSofaPath == activeSofaPath) {
                                prepared?.let(preparation::retire)
                            } else if (prepared == null) {
                                failedSofaKey = sofaKey
                                _hrtfStatus.value = _hrtfStatus.value.copy(pending = false, failed = true, requestedPath = target.customSofaPath)
                                onInitError?.invoke(ready.result.exceptionOrNull()?.message ?: "Không thể nạp HRTF mới")
                            } else {
                                val next = prepared.handle
                                pushAllParams(next, target, targetCustom)
                                next.updateListenerOrientation(appliedYaw, appliedPitch)
                                next.reset()
                                previousSession = activeSession
                                transition = SpatialTransition(activeSession.latencyFrames(), next.latencyFrames(), rate, BLOCK_FRAMES)
                                activeSession = next
                                nativeSession = next
                                activeSofaPath = target.customSofaPath
                                activeEqKey = prepared.eqKey
                                failedSofaKey = null
                                _hrtfStatus.value = _hrtfStatus.value.copy(pending = true, failed = false, requestedPath = activeSofaPath)
                            }
                        }
                        if (transition == null && target.customSofaPath == activeSofaPath) {
                            preparation.invalidateIfPending()
                            if (_hrtfStatus.value.pending || _hrtfStatus.value.failed) {
                                _hrtfStatus.value = PreviewHrtfStatus(loaded = true, activePath = activeSofaPath)
                            }
                        }
                        if (transition == null && target.customSofaPath != activeSofaPath && failedSofaKey != sofaKey) {
                            if (!_hrtfStatus.value.pending || _hrtfStatus.value.requestedPath != target.customSofaPath) {
                                _hrtfStatus.value = _hrtfStatus.value.copy(pending = true, failed = false, requestedPath = target.customSofaPath)
                            }
                            preparation.request(sofaKey) {
                                check(spatialCanOverlapSessions(context)) { "Bộ nhớ đang thấp; giữ HRTF hiện tại." }
                                val eq = resolveEq(target)
                                val next = RealtimeSpatialBridge.createMultiSession(rate, numObjects, BLOCK_FRAMES, target.customSofaPath)
                                try {
                                    check(target.customSofaPath == null || next.isSofaLoaded()) { "Không thể nạp tệp HRTF (.sofa)" }
                                    pushAllParams(next, target, targetCustom)
                                    next.setHeadphoneEq(eq)
                                    next.reset()
                                    PreparedMulti(next, eqKey(target))
                                } catch (error: Throwable) {
                                    next.close()
                                    throw error
                                }
                            }
                        }
                    }
                    if (target != appliedConfig || targetCustom != appliedCustomPoses) {
                        pushAllParams(activeSession, target, targetCustom)
                        if (kotlin.math.abs(target.playbackSpeed - activeSpeed) > 0.005f ||
                            kotlin.math.abs(target.pitchSemitones - activePitch) > 0.05f
                        ) {
                            applyAudioTrackPlaybackParams(target)
                            activeSpeed = target.playbackSpeed
                            activePitch = target.pitchSemitones
                        }
                        appliedConfig = target
                        appliedCustomPoses = targetCustom
                    }
                    val targetEqKey = eqKey(target)
                    eqPreparation.take()?.let { ready ->
                        if (ready.key == targetEqKey) {
                            val eq = ready.result.getOrNull()
                            if (eq != null) {
                                activeSession.setHeadphoneEq(eq)
                                activeEqKey = targetEqKey
                            } else {
                                failedEqKey = targetEqKey
                            }
                        }
                    }
                    if (targetEqKey != activeEqKey && targetEqKey != failedEqKey) {
                        eqPreparation.request(targetEqKey) { resolveEq(target) }
                    }

                    val framesToRead = minOf(BLOCK_FRAMES.toLong(), totalFrames - currentFrame).toInt()
                    Arrays.fill(flatInputs, 0f)
                    val readStarted = System.nanoTime()

                    for (obj in 0 until numObjects) {
                        val trackFrames = tracks[obj].frames.takeIf { it > 0L } ?: totalFrames
                        val pose = currentPoseFor(obj, appliedConfig, appliedCustomPoses)
                        readTrackBlock(
                            reader = readers[obj],
                            seam = loopSeams[obj],
                            trackFrames = trackFrames,
                            startFrame = currentFrame,
                            framesToRead = framesToRead,
                            loop = pose.loop,
                            dstFlat = flatInputs,
                            dstFloatOffset = obj * BLOCK_FRAMES * 2,
                        )
                    }

                    performance.recordDiskRead(System.nanoTime() - readStarted)
                    renderBlock()
                    currentFrame += framesToRead
                    var framesToWrite = framesToRead
                    if (currentFrame >= totalFrames) {
                        drainRemaining = maxOf(activeSession.drainFrames(), previousSession?.drainFrames() ?: 0)
                        val padding = minOf(BLOCK_FRAMES - framesToRead, drainRemaining)
                        framesToWrite += padding
                        drainRemaining -= padding
                    }
                    writeOutput(framesToWrite)
                    _positionMs.value = currentFrame * 1_000L / rate
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                _hrtfStatus.value = PreviewHrtfStatus(failed = !_hrtfStatus.value.loaded, requestedPath = activeSofaPath)
                onInitError?.invoke(error.message ?: "Không thể phát với HRTF đã chọn.")
            } finally {
                playing.set(false)
                _isPlaying.value = false
                abandonPlaybackAudioFocus()
                readers.forEach { runCatching { it.close() } }
                val initFailed = _hrtfStatus.value.failed && !_hrtfStatus.value.loaded
                finishTransition()
                _hrtfStatus.value = PreviewHrtfStatus(failed = initFailed, requestedPath = activeSofaPath)
                nativeSession?.let { preparation.retire(PreparedMulti(it, activeEqKey)) }
                preparation.close()
                eqPreparation.close()
                runCatching { audioTrack.stop() }
                runCatching { audioTrack.release() }
            }
        }
    }

    private companion object {
        const val DEFAULT_SAMPLE_RATE = 48_000
        const val MAX_SPEAKERS = 6
        const val BLOCK_FRAMES = RealtimeSpatialBridge.DEFAULT_FRAME_SIZE
        const val BYTES_PER_FRAME = 2 * Float.SIZE_BYTES
    }
}
