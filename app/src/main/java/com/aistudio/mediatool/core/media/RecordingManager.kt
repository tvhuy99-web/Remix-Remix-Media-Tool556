package com.aistudio.mediatool.core.media

import android.content.Context
import android.content.Intent
import android.media.MediaRecorder
import android.media.MediaMetadataRetriever
import android.media.projection.MediaProjection
import android.os.Build
import androidx.core.content.ContextCompat
import com.aistudio.mediatool.core.PersistentTaskState
import com.aistudio.mediatool.core.PersistentTaskStatus
import com.aistudio.mediatool.core.SettingsManager
import com.aistudio.mediatool.core.TaskStateStore
import com.aistudio.mediatool.core.diagnostics.DiagnosticLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

object RecordingManager {
    private var mediaRecorder: MediaRecorder? = null
    private var usingWav = false
    private var activeInternal = false
    private var activeProfile = RecordingProfile.AAC
    private val _recordingProfile = MutableStateFlow(RecordingProfile.AAC)
    val recordingProfile = _recordingProfile.asStateFlow()
    private val _recordingInternal = MutableStateFlow(false)
    val recordingInternal = _recordingInternal.asStateFlow()
    private var timerJob: Job? = null
    private var taskId: String? = null
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val _isRecording = MutableStateFlow(false)
    val isRecording: StateFlow<Boolean> = _isRecording.asStateFlow()
    private val _isStarting = MutableStateFlow(false)
    val isStarting: StateFlow<Boolean> = _isStarting.asStateFlow()
    private val _isFinalizing = MutableStateFlow(false)
    val isFinalizing: StateFlow<Boolean> = _isFinalizing.asStateFlow()
    private val _isPaused = MutableStateFlow(false)
    val isPaused: StateFlow<Boolean> = _isPaused.asStateFlow()
    private val _recordingTimeSec = MutableStateFlow(0)
    val recordingTimeSec: StateFlow<Int> = _recordingTimeSec.asStateFlow()
    private val _outputFile = MutableStateFlow<File?>(null)
    val outputFile: StateFlow<File?> = _outputFile.asStateFlow()
    private val _hasUnsavedFile = MutableStateFlow(false)
    val hasUnsavedFile: StateFlow<Boolean> = _hasUnsavedFile.asStateFlow()
    private val _isPlaybackReady = MutableStateFlow(false)
    val isPlaybackReady: StateFlow<Boolean> = _isPlaybackReady.asStateFlow()
    private val _lastError = MutableStateFlow<String?>(null)
    val lastError: StateFlow<String?> = _lastError.asStateFlow()

    fun restore(context: Context) {
        if (_isRecording.value || _isStarting.value || _isFinalizing.value || WavRecorder.hasPendingWriter) return
        val state = TaskStateStore.load(context, TASK_TYPE) ?: return
        if (state.type != TASK_TYPE) return
        val file = state.outputPaths.firstOrNull()?.let(::File)
        if (state.status == PersistentTaskStatus.SUCCESS && file?.isFile == true && file.length() > 0L) {
            _outputFile.value = file
            _isPlaybackReady.value = true
            _hasUnsavedFile.value = true
            _recordingTimeSec.value = 0
            _lastError.value = state.message
        } else if (state.status == PersistentTaskStatus.INTERRUPTED || state.status == PersistentTaskStatus.FAILED) {
            _lastError.value = "Phiên ghi trước đã bị hệ thống dừng trước khi hoàn tất"
            if (file != null && file.isFile && file.length() > 0L) {
                _isFinalizing.value = true
                val appContext = context.applicationContext
                scope.launch {
                    try {
                        val recovered = withContext(Dispatchers.IO) { recoverRecording(file) }
                        _outputFile.value = file
                        _isPlaybackReady.value = recovered
                        _hasUnsavedFile.value = true
                        if (recovered) {
                            _lastError.value = "Đã khôi phục phần âm thanh ghi được từ phiên trước. Hãy lưu bản ghi."
                            _recordingTimeSec.value = withContext(Dispatchers.IO) { recordingDurationSeconds(file) }
                            TaskStateStore.save(appContext, state.copy(
                                status = PersistentTaskStatus.SUCCESS, progress = 1f,
                                message = _lastError.value,
                            ))
                        } else {
                            _lastError.value = "Không thể hoàn thiện bản ghi trước. Bạn có thể lưu tệp gốc để thử khôi phục sau."
                        }
                    } finally {
                        _isFinalizing.value = false
                    }
                }
            }
        }
        DiagnosticLogger.info(
            component = TAG,
            event = "state_restored",
            sessionId = state.taskId,
            fields = mapOf(
                "status" to state.status,
                "output_present" to (file?.isFile == true && file.length() > 0L),
            ),
        )
    }

    fun startRecording(context: Context, profile: RecordingProfile = RecordingProfile.AAC) {
        if (!canStartNewRecording()) return
        _recordingProfile.value = profile
        _recordingInternal.value = false
        prepareStartingState(context, captureMode = "microphone")
        try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, RecordingService::class.java).setAction(RecordingService.ACTION_START_MIC)
                    .putExtra(RecordingService.EXTRA_RECORDING_PROFILE, profile.name),
            )
        } catch (error: Exception) {
            onCaptureFailed(context, error)
        }
    }

    fun startInternalRecording(context: Context, resultCode: Int, permissionData: Intent,
                               profile: RecordingProfile = RecordingProfile.WAV16,
                               includeUnknownUsage: Boolean = false) {
        if (!canStartNewRecording() || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        _recordingProfile.value = RecordingProfile.fromName(profile.name,true)
        _recordingInternal.value = true
        prepareStartingState(context, captureMode = "internal_audio")
        try {
            ContextCompat.startForegroundService(
                context,
                Intent(context, RecordingService::class.java)
                    .setAction(RecordingService.ACTION_START_INTERNAL)
                    .putExtra(RecordingService.EXTRA_RESULT_CODE, resultCode)
                    .putExtra(RecordingService.EXTRA_PERMISSION_DATA, permissionData)
                    .putExtra(RecordingService.EXTRA_RECORDING_PROFILE, profile.name)
                    .putExtra(RecordingService.EXTRA_INCLUDE_UNKNOWN_USAGE, includeUnknownUsage),
            )
        } catch (error: Exception) {
            onCaptureFailed(context, error)
        }
    }

    private fun canStartNewRecording(): Boolean {
        if (_isRecording.value || _isStarting.value || _isFinalizing.value || WavRecorder.hasPendingWriter) return false
        if (_hasUnsavedFile.value) {
            _lastError.value = "Hãy lưu hoặc xóa bản ghi hiện tại trước khi bắt đầu bản mới"
            return false
        }
        return true
    }

    private fun prepareStartingState(context: Context, captureMode: String) {
        taskId = UUID.randomUUID().toString()
        _isStarting.value = true
        _isFinalizing.value = false
        _lastError.value = null
        _recordingTimeSec.value = 0
        TaskStateStore.save(
            context,
            PersistentTaskState(taskId!!, TASK_TYPE, PersistentTaskStatus.RUNNING, message = "Đang khởi tạo ghi âm"),
        )
        DiagnosticLogger.info(
            component = TAG,
            event = "recording_start_requested",
            sessionId = taskId,
            fields = mapOf("capture_mode" to captureMode),
        )
    }

    @Synchronized
    internal fun beginMicrophoneCapture(context: Context, profile: RecordingProfile = RecordingProfile.AAC,
                                        onCaptureEnded: () -> Unit = {}) {
        if (_isRecording.value) return
        activeInternal = false
        activeProfile = profile
        _recordingProfile.value = profile
        _recordingInternal.value = false
        usingWav = profile != RecordingProfile.AAC
        if (usingWav) {
            val target = newRecordingFile(context, "wav")
            try {
                persistRecordingTarget(context,target)
                WavRecorder.startMicrophone(context,target,profile,onCaptureEnded)
                onCaptureStarted(context,target)
            } catch (error: Exception) {
                onCaptureFailed(context,error)
            }
            return
        }
        val target = newRecordingFile(context, "m4a")
        var recorder: MediaRecorder? = null
        try {
            persistRecordingTarget(context, target)
            val activeRecorder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION") MediaRecorder()
            }
            recorder = activeRecorder
            activeRecorder.setAudioSource(MediaRecorder.AudioSource.MIC)
            activeRecorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            activeRecorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            activeRecorder.setAudioEncodingBitRate(SettingsManager.getAudioBitrateInt(context))
            activeRecorder.setAudioSamplingRate(48_000)
            activeRecorder.setOutputFile(target.absolutePath)
            activeRecorder.prepare()
            activeRecorder.start()
            mediaRecorder = activeRecorder
            onCaptureStarted(context, target)
        } catch (error: Exception) {
            if (mediaRecorder === recorder) mediaRecorder = null
            runCatching { recorder?.reset() }
            runCatching { recorder?.release() }
            onCaptureFailed(context, error)
        }
    }

    @Synchronized
    internal fun beginInternalCapture(context: Context, mediaProjection: MediaProjection,
                                      profile: RecordingProfile = RecordingProfile.WAV16,
                                      includeUnknownUsage: Boolean = false, onCaptureEnded: () -> Unit = {}) {
        if (_isRecording.value || Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return
        activeInternal = true
        activeProfile = RecordingProfile.fromName(profile.name,true)
        _recordingProfile.value = activeProfile
        _recordingInternal.value = true
        usingWav = true
        val target = newRecordingFile(context, "wav")
        try {
            persistRecordingTarget(context, target)
            WavRecorder.startInternal(mediaProjection, target, activeProfile, includeUnknownUsage, onCaptureEnded)
            onCaptureStarted(context, target)
        } catch (error: Exception) {
            runCatching { WavRecorder.stopRecording() }
            onCaptureFailed(context, error)
        }
    }

    private fun newRecordingFile(context: Context, extension: String): File =
        File(File(context.filesDir, "recordings").apply { mkdirs() }, "record_${System.currentTimeMillis()}_${UUID.randomUUID()}.$extension")

    private fun persistRecordingTarget(context: Context, target: File) {
        _outputFile.value = target
        // Persist the target before the recorder can write data, even if the
        // process is killed between prepare/start and onCaptureStarted.
        TaskStateStore.save(
            context,
            PersistentTaskState(taskId ?: UUID.randomUUID().toString(), TASK_TYPE,
                PersistentTaskStatus.RUNNING, outputPaths = listOf(target.absolutePath)),
            durable = true,
        )
    }

    private fun onCaptureStarted(context: Context, target: File) {
        _outputFile.value = target
        _isStarting.value = false
        _isRecording.value = true
        _isPaused.value = false
        _isPlaybackReady.value = false
        _hasUnsavedFile.value = false
        TaskStateStore.save(
            context,
            PersistentTaskState(taskId ?: UUID.randomUUID().toString(), TASK_TYPE, PersistentTaskStatus.RUNNING, outputPaths = listOf(target.absolutePath)),
        )
        startTimer()
        DiagnosticLogger.info(
            component = TAG,
            event = "recording_started",
            sessionId = taskId,
            fields = mapOf(
                "capture_mode" to if (activeInternal) "internal_audio" else "microphone",
                "format" to target.extension,
            ),
        )
    }

    @Synchronized
    internal fun onCaptureFailed(context: Context, error: Throwable) {
        runCatching { mediaRecorder?.release() }
        mediaRecorder = null
        runCatching { WavRecorder.stopRecording() }
        _isStarting.value = false
        _isRecording.value = false
        _isPaused.value = false
        val file = _outputFile.value
        val pendingWriter = WavRecorder.hasPendingWriter
        val keep = file != null && (pendingWriter || (file.isFile && file.length() > 0L))
        val recovered = keep && !pendingWriter && recoverRecording(requireNotNull(file))
        _isPlaybackReady.value = recovered
        _hasUnsavedFile.value = keep && !pendingWriter
        if (!keep) {
            file?.delete()
            _outputFile.value = null
        }
        _lastError.value = error.message ?: "Không thể bắt đầu ghi âm"
        if (keep) _lastError.value = "${_lastError.value}. Tệp gốc vẫn được giữ lại."
        timerJob?.cancel()
        TaskStateStore.save(
            context,
            PersistentTaskState(
                taskId ?: "recording", TASK_TYPE,
                if (recovered) PersistentTaskStatus.SUCCESS else if (keep) PersistentTaskStatus.INTERRUPTED else PersistentTaskStatus.FAILED,
                progress = if (recovered) 1f else 0f, message = _lastError.value,
                outputPaths = if (keep) listOf(requireNotNull(file).absolutePath) else emptyList(),
            ),
        )
        _isFinalizing.value = false
        if (pendingWriter) recoverAfterWriter(context)
        DiagnosticLogger.error(
            component = TAG,
            event = "recording_start_failed",
            sessionId = taskId,
            message = _lastError.value,
            fields = mapOf("capture_mode" to if (activeInternal) "internal_audio" else "microphone"),
            error = error,
        )
    }

    fun pauseRecording() {
        if (!_isRecording.value || _isPaused.value) return
        runCatching {
            if (usingWav) WavRecorder.pauseRecording()
            else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) mediaRecorder?.pause()
            _isPaused.value = true
        }.onFailure { error ->
            _lastError.value = error.message
            DiagnosticLogger.error(
                component = TAG,
                event = "recording_pause_failed",
                sessionId = taskId,
                message = error.message,
                error = error,
            )
        }
    }

    fun resumeRecording() {
        if (!_isRecording.value || !_isPaused.value) return
        runCatching {
            if (usingWav) WavRecorder.resumeRecording()
            else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) mediaRecorder?.resume()
            _isPaused.value = false
        }.onFailure { error ->
            _lastError.value = error.message
            DiagnosticLogger.error(
                component = TAG,
                event = "recording_resume_failed",
                sessionId = taskId,
                message = error.message,
                error = error,
            )
        }
    }

    fun stopRecording(context: Context) {
        if (!_isRecording.value && !_isStarting.value) return
        context.startService(Intent(context, RecordingService::class.java).setAction(RecordingService.ACTION_STOP))
    }

    @Synchronized
    internal fun finishCapture(context: Context) {
        if (!_isRecording.value && !_isStarting.value) return
        val finishStartedAt = android.os.SystemClock.elapsedRealtime()
        _isFinalizing.value = true
        _isStarting.value = false
        val success = runCatching {
            if (usingWav) {
                val stopped = WavRecorder.stopRecording()
                if (!stopped && _lastError.value == null) {
                    _lastError.value = WavRecorder.lastError?.message
                        ?: "Không thể hoàn tất tệp WAV trong thời gian cho phép"
                }
                stopped
            } else {
                mediaRecorder?.stop()
                true
            }
        }.getOrElse {
            _lastError.value = it.message ?: "Không thể hoàn tất bản ghi"
            false
        }
        runCatching { mediaRecorder?.release() }
        mediaRecorder = null
        timerJob?.cancel()
        _isRecording.value = false
        _isPaused.value = false
        if (usingWav) _recordingTimeSec.value = WavRecorder.elapsedSeconds
        val file = _outputFile.value
        val nonEmpty = file?.isFile == true && file.length() > 0L
        val pendingWriter = WavRecorder.hasPendingWriter
        val keep = nonEmpty || (file != null && pendingWriter)
        val recovered = !success && nonEmpty && !pendingWriter &&
            recoverRecording(requireNotNull(file))
        val minimumBytes = if (usingWav) WavHeader.HEADER_SIZE.toLong() else 0L
        val fileIsValid = !pendingWriter && file?.isFile == true && file.length() > minimumBytes
        val playable = (success || recovered) && fileIsValid
        _isPlaybackReady.value = playable
        _hasUnsavedFile.value = keep && !pendingWriter
        if (recovered) {
            _lastError.value = "Ghi âm bị gián đoạn; đã giữ và khôi phục phần âm thanh ghi được. Hãy lưu bản ghi."
            _recordingTimeSec.value = recordingDurationSeconds(requireNotNull(file))
        }
        if (!playable) {
            // Never discard non-empty audio just because finalization failed.
            if (!keep) {
                file?.delete()
                _outputFile.value = null
            }
            if (_lastError.value == null) _lastError.value = "Bản ghi không chứa dữ liệu hợp lệ"
            if (keep) _lastError.value = "${_lastError.value}. Tệp gốc vẫn được giữ lại."
            TaskStateStore.save(
                context,
                PersistentTaskState(
                    taskId ?: "recording", TASK_TYPE,
                    if (keep) PersistentTaskStatus.INTERRUPTED else PersistentTaskStatus.FAILED,
                    message = _lastError.value,
                    outputPaths = if (keep) listOf(requireNotNull(file).absolutePath) else emptyList(),
                ),
            )
            DiagnosticLogger.error(
                component = TAG,
                event = "recording_finish_failed",
                sessionId = taskId,
                message = _lastError.value,
                fields = mapOf(
                    "capture_mode" to if (activeInternal) "internal_audio" else "microphone",
                    "elapsed_ms" to android.os.SystemClock.elapsedRealtime() - finishStartedAt,
                    "file_valid" to fileIsValid,
                ),
                error = if (usingWav) WavRecorder.lastError else null,
            )
        } else {
            val original = requireNotNull(file)
            var completedFile = original
            if (usingWav && activeProfile.flac) {
                val candidate = runCatching { RecordingFlacEncoder.encode(original,activeProfile) }
                    .onFailure { _lastError.value = "Không hoàn tất FLAC: ${it.message}. Đã giữ bản WAV lossless." }.getOrNull()
                if (candidate != null) {
                    val committed = runCatching {
                        TaskStateStore.save(context, PersistentTaskState(taskId ?: "recording", TASK_TYPE,
                            PersistentTaskStatus.SUCCESS, progress = 1f, message = _lastError.value,
                            outputPaths = listOf(candidate.absolutePath)), durable = true)
                    }.isSuccess
                    if (committed) {
                        completedFile = candidate
                        _outputFile.value = candidate
                        original.delete()
                    } else {
                        candidate.delete()
                        _lastError.value = "Không lưu được trạng thái FLAC; đã giữ bản WAV lossless"
                    }
                }
            }
            if (completedFile == original) TaskStateStore.save(
                context,
                PersistentTaskState(
                    taskId ?: "recording",
                    TASK_TYPE,
                    PersistentTaskStatus.SUCCESS,
                    progress = 1f,
                    message = _lastError.value,
                    outputPaths = listOf(completedFile.absolutePath),
                ),
            )
            DiagnosticLogger.info(
                component = TAG,
                event = "recording_success",
                sessionId = taskId,
                fields = mapOf(
                    "capture_mode" to if (activeInternal) "internal_audio" else "microphone",
                    "format" to completedFile.extension,
                    "bytes" to completedFile.length(),
                    "duration_seconds" to _recordingTimeSec.value,
                    "elapsed_ms" to android.os.SystemClock.elapsedRealtime() - finishStartedAt,
                ),
            )
        }
        _isFinalizing.value = false
        if (pendingWriter) recoverAfterWriter(context)
    }

    private fun recoverAfterWriter(context: Context) {
        val appContext = context.applicationContext
        scope.launch {
            while (WavRecorder.hasPendingWriter) delay(500)
            restore(appContext)
        }
    }

    private fun recoverRecording(file: File): Boolean = runCatching {
        if (file.extension.equals("wav", ignoreCase = true)) {
            WavRecovery.repair(file) > 0L
        } else {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO).equals("yes", true) &&
                    (retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) > 0L
            } finally {
                retriever.release()
            }
        }
    }.getOrDefault(false)

    private fun recordingDurationSeconds(file: File): Int {
        val retriever = MediaMetadataRetriever()
        return try {
            retriever.setDataSource(file.absolutePath)
            ((retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L) / 1000L)
                .coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
        } catch (_: Exception) {
            0
        } finally {
            runCatching { retriever.release() }
        }
    }

    private fun startTimer() {
        timerJob?.cancel()
        timerJob = scope.launch {
            while (_isRecording.value) {
                delay(1_000)
                if (_isRecording.value) {
                    if (usingWav) _recordingTimeSec.value = WavRecorder.elapsedSeconds
                    else if (!_isPaused.value) _recordingTimeSec.value++
                }
            }
        }
    }

    fun clearOutputFile(context: Context? = null, deleteFile: Boolean = true) {
        val removed = if (deleteFile) _outputFile.value?.let { !it.exists() || it.delete() } else null
        _outputFile.value = null
        _isPlaybackReady.value = false
        _hasUnsavedFile.value = false
        _recordingTimeSec.value = 0
        _lastError.value = null
        context?.let { TaskStateStore.clear(it, TASK_TYPE) }
        DiagnosticLogger.info(
            component = TAG,
            event = "recording_output_cleared",
            sessionId = taskId,
            fields = mapOf("delete_requested" to deleteFile, "removed" to removed),
        )
    }

    private const val TASK_TYPE = "recording"
    private const val TAG = "RecordingManager"
}
