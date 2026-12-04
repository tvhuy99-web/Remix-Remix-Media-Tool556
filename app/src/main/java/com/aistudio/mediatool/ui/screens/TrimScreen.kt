package com.aistudio.mediatool.ui.screens

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.Divider
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.navigation.NavController
import com.aistudio.mediatool.core.RecentMediaBuffer
import com.aistudio.mediatool.navigation.Route
import com.aistudio.mediatool.ui.components.RecentMediaQuickButton
import com.aistudio.mediatool.core.DocumentUtils
import com.aistudio.mediatool.core.FileExportManager
import com.aistudio.mediatool.core.GetContentWithMimeTypes
import com.aistudio.mediatool.core.SettingsManager
import com.aistudio.mediatool.core.diagnostics.DiagnosticLogger
import com.aistudio.mediatool.core.media.AudioMath
import com.aistudio.mediatool.core.media.MediaEngine
import com.aistudio.mediatool.core.media.TimelineSegments
import com.aistudio.mediatool.core.media.TrimAudioCommandBuilder
import com.aistudio.mediatool.core.media.TrimVideoCommandBuilder
import com.aistudio.mediatool.core.media.VideoTrimCoordinator
import com.aistudio.mediatool.ui.components.PendingUriResultActions
import com.aistudio.mediatool.ui.components.ResultFileActions
import com.aistudio.mediatool.ui.components.ToolScaffold
import com.aistudio.mediatool.ui.components.VideoPlayer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import kotlin.math.abs

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrimScreen(navController: NavController) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val mediaEngine = remember { MediaEngine(context) }
    val videoTrimCoordinator = remember { VideoTrimCoordinator(context, mediaEngine) }
    val focusManager = LocalFocusManager.current
    val keyboardController = LocalSoftwareKeyboardController.current

    var selectedUriText by rememberSaveable { mutableStateOf<String?>(null) }
    val selectedUri = selectedUriText?.let(Uri::parse)
    var fileName by rememberSaveable { mutableStateOf("Chưa chọn") }
    var exoPlayer by remember { mutableStateOf<ExoPlayer?>(null) }
    var startMs by rememberSaveable { mutableStateOf("") }
    var endMs by rememberSaveable { mutableStateOf("") }
    var startFieldFocused by remember { mutableStateOf(false) }
    var endFieldFocused by remember { mutableStateOf(false) }
    var isProcessing by remember { mutableStateOf(false) }
    var progressMsg by remember { mutableStateOf("") }
    var hasOutput by rememberSaveable { mutableStateOf(false) }
    var outputPath by rememberSaveable { mutableStateOf("") }
    var outputUriText by rememberSaveable { mutableStateOf<String?>(null) }
    var outputDisplayName by rememberSaveable { mutableStateOf("") }
    var outputMimeType by rememberSaveable { mutableStateOf("") }
    var outputIsPending by rememberSaveable { mutableStateOf(false) }
    var selectedPreviewJob by remember { mutableStateOf<Job?>(null) }
    var processingJob by remember { mutableStateOf<Job?>(null) }
    var isPreviewingSelection by remember { mutableStateOf(false) }

    fun dismissKeyboard() {
        focusManager.clearFocus(force = true)
        keyboardController?.hide()
    }

    fun stopSelectedPreview() {
        selectedPreviewJob?.cancel()
        selectedPreviewJob = null
        exoPlayer?.pause()
        isPreviewingSelection = false
    }

    fun discardPendingResult() {
        val uri = outputUriText?.let(Uri::parse)
        if (outputIsPending && uri != null) {
            FileExportManager.discardPendingDefaultOutput(context, uri)
        }
        outputUriText = null
        outputDisplayName = ""
        outputMimeType = ""
        outputIsPending = false
        if (outputPath.isNotBlank()) {
            runCatching { File(outputPath).delete() }
        }
        outputPath = ""
        hasOutput = false
    }

    fun previewSelectedSegments() {
        dismissKeyboard()
        if (isPreviewingSelection) {
            stopSelectedPreview()
            return
        }
        val player = exoPlayer ?: run {
            Toast.makeText(context, "Trình phát chưa sẵn sàng", Toast.LENGTH_SHORT).show()
            return
        }
        val parsedTimeline = TimelineSegments.parse(startMs, endMs)
        val segments = parsedTimeline.segments
        if (segments == null || parsedTimeline.error != null || segments.isEmpty()) {
            Toast.makeText(
                context,
                parsedTimeline.error ?: "Hãy chọn ít nhất một đoạn hợp lệ để nghe thử",
                Toast.LENGTH_LONG,
            ).show()
            return
        }

        selectedPreviewJob = coroutineScope.launch {
            isPreviewingSelection = true
            try {
                player.pause()
                for (segment in segments) {
                    if (!isActive) break
                    val start = segment.startMs.coerceAtLeast(0L)
                    val explicitEnd = segment.endMs?.takeIf { it > start }
                    player.seekTo(start)
                    player.play()

                    while (isActive) {
                        val knownDuration = player.duration
                            .takeIf { it != C.TIME_UNSET && it > 0L }
                        val end = explicitEnd ?: knownDuration
                        if (end != null && player.currentPosition >= end - 40L) break
                        if (player.playbackState == Player.STATE_ENDED) break
                        delay(40L)
                    }
                    player.pause()
                }
            } finally {
                runCatching { player.pause() }
                isPreviewingSelection = false
                selectedPreviewJob = null
            }
        }
    }

    fun applyTrimMedia(uri: Uri, name: String) {
        stopSelectedPreview()
        discardPendingResult()
        selectedUriText = uri.toString()
        fileName = name
        startMs = ""
        endMs = ""
        progressMsg = ""
    }

    LaunchedEffect(Unit) {
        RecentMediaBuffer.consumePendingHandoff(Route.Trim.path)?.let { entry ->
            runCatching { entry.contentUri(context) }.onSuccess { uri ->
                applyTrimMedia(uri, entry.displayName)
            }
        }
    }

    val launcher = rememberLauncherForActivityResult(GetContentWithMimeTypes()) { uri: Uri? ->
        uri?.let {
            DocumentUtils.persistReadPermission(context, it)
            applyTrimMedia(it, DocumentUtils.displayName(context, it))
        }
    }

    fun startTrim() {
        stopSelectedPreview()
        dismissKeyboard()
        val inputUri = selectedUri ?: run {
            Toast.makeText(context, "Vui lòng chọn file", Toast.LENGTH_SHORT).show()
            return
        }
        val parsedTimeline = TimelineSegments.parse(startMs, endMs)
        val parsedSegments = parsedTimeline.segments
        if (parsedSegments == null || parsedTimeline.error != null) {
            Toast.makeText(context, parsedTimeline.error ?: "Mốc thời gian không hợp lệ", Toast.LENGTH_LONG).show()
            return
        }

        discardPendingResult()
        isProcessing = true
        progressMsg = "Đang đọc thông tin tệp..."

        processingJob = coroutineScope.launch(Dispatchers.IO) {
            var workDir: File? = null
            var pendingOutput: File? = null
            var pendingDirectUri: Uri? = null
            try {
                val mimeType = context.contentResolver.getType(inputUri).orEmpty()
                val audioExtensions = listOf(".mp3", ".m4a", ".wav", ".flac", ".ogg", ".aac", ".opus")
                val isAudio = mimeType.startsWith("audio/") || audioExtensions.any { fileName.endsWith(it, true) }

                var sourceDurationSec = 0.0
                var sourceHasAudio = isAudio
                var sourceHasVideo = false
                val metadataRead = runCatching {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(context, inputUri)
                        sourceDurationSec = (
                            retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                                ?.toLongOrNull() ?: 0L
                            ) / 1000.0
                        sourceHasAudio = isAudio || retriever
                            .extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO)
                            .equals("yes", true)
                        sourceHasVideo = retriever
                            .extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
                            .equals("yes", true)
                    } finally {
                        retriever.release()
                    }
                }
                if (!isAudio) {
                    require(metadataRead.isSuccess && sourceHasVideo) {
                        "Tệp đã chọn không có luồng video hợp lệ"
                    }
                    require(sourceDurationSec > 0.0) {
                        "Không đọc được thời lượng video nguồn"
                    }
                }

                parsedSegments.forEachIndexed { index, segment ->
                    val startSec = segment.startMs / 1000.0
                    val endSec = segment.endMs?.div(1000.0)
                    require(startSec >= 0.0) {
                        "Mốc bắt đầu đoạn ${index + 1} không hợp lệ"
                    }
                    if (sourceDurationSec > 0.0) {
                        require(startSec < sourceDurationSec) {
                            "Mốc bắt đầu đoạn ${index + 1} nằm ngoài thời lượng tệp"
                        }
                        require(endSec == null || endSec <= sourceDurationSec + 0.05) {
                            "Mốc kết thúc đoạn ${index + 1} nằm ngoài thời lượng tệp"
                        }
                    }
                }

                val totalDurationSec = parsedSegments.sumOf { segment ->
                    val startSec = segment.startMs / 1000.0
                    val endSec = segment.endMs?.div(1000.0)
                    when {
                        endSec != null && endSec > startSec -> endSec - startSec
                        sourceDurationSec > startSec -> sourceDurationSec - startSec
                        else -> 0.0
                    }
                }
                val outputExtension = if (isAudio) SettingsManager.getAudioFormatExt(context) else "mp4"
                val directOutput = if (FileExportManager.hasDefaultSaveLocation(context)) {
                    FileExportManager.createPendingDefaultOutput(context, "trimmed", outputExtension)
                } else {
                    null
                }
                pendingDirectUri = directOutput?.uri
                val outputFile = directOutput?.let { null }
                    ?: FileExportManager.resultFile(context, "trimmed", outputExtension).also { pendingOutput = it }

                if (directOutput != null) {
                    val outputSafPath = mediaEngine.getSafParameter(directOutput.uri, "w")
                        ?: error("Không thể mở tệp đầu ra trong thư mục mặc định")
                    val inputSafPath = mediaEngine.getSafParameter(inputUri)
                        ?: error("Không thể mở tệp đã chọn")
                    if (isAudio) {
                        val built = TrimAudioCommandBuilder.build(
                            inputPath = inputSafPath,
                            outputPath = outputSafPath,
                            segments = parsedSegments,
                            sourceDurationSec = sourceDurationSec,
                            audioEncodingArgs = SettingsManager.getAudioEncodingArgs(context),
                            requestedFadeSec = SettingsManager.getFadeDurationSec(context).toDouble(),
                            outputFormat = ffmpegAudioMuxer(outputExtension),
                        )
                        var succeeded = false
                        mediaEngine.executeFFmpegCommand(
                            built.command,
                            diagnosticPhase = "trim_audio_direct_saf",
                        ).collect { state ->
                            when (state) {
                                is MediaEngine.ExecutionState.Progress -> withContext(Dispatchers.Main) {
                                    progressMsg = "Đang cắt trực tiếp vào thư mục lưu..."
                                }
                                is MediaEngine.ExecutionState.Success -> succeeded = true
                                is MediaEngine.ExecutionState.Error -> Unit
                                else -> Unit
                            }
                        }
                        require(succeeded && FileExportManager.contentLength(context, directOutput.uri) > 0L) {
                            "Không tạo được tệp âm thanh kết quả"
                        }
                        validateAudioOutputUri(context, directOutput.uri, built.expectedDurationSec)
                    } else {
                        val built = TrimVideoCommandBuilder.build(
                            inputPath = inputSafPath,
                            outputPath = outputSafPath,
                            segments = parsedSegments,
                            sourceDurationSec = sourceDurationSec,
                            sourceHasAudio = sourceHasAudio,
                            requestedFadeSec = SettingsManager.getFadeDurationSec(context).toDouble(),
                            outputFormat = "mp4",
                        )
                        var succeeded = false
                        mediaEngine.executeFFmpegCommand(
                            built.command,
                            diagnosticPhase = "trim_video_direct_saf",
                        ).collect { state ->
                            when (state) {
                                is MediaEngine.ExecutionState.Progress -> withContext(Dispatchers.Main) {
                                    progressMsg = "Đang cắt trực tiếp vào thư mục lưu..."
                                }
                                is MediaEngine.ExecutionState.Success -> succeeded = true
                                is MediaEngine.ExecutionState.Error -> Unit
                                else -> Unit
                            }
                        }
                        require(succeeded && FileExportManager.contentLength(context, directOutput.uri) > 0L) {
                            "Không tạo được video kết quả"
                        }
                        validateVideoOutputUri(context, directOutput.uri, built.expectedDurationSec)
                    }

                    withContext(Dispatchers.Main) {
                        progressMsg = "Xử lý thành công – bấm Lưu để giữ kết quả"
                        isProcessing = false
                        hasOutput = true
                        outputPath = ""
                        outputUriText = directOutput.uri.toString()
                        outputDisplayName = directOutput.displayName
                        outputMimeType = directOutput.mimeType
                        outputIsPending = true
                        processingJob = null
                    }
                    pendingDirectUri = null
                } else {
                    val localOutput = requireNotNull(outputFile)
                    if (!isAudio) {
                        videoTrimCoordinator.trim(
                            inputUri = inputUri,
                            outputFile = localOutput,
                            segments = parsedSegments,
                            sourceDurationSec = sourceDurationSec,
                            sourceHasAudio = sourceHasAudio,
                            requestedFadeSec = SettingsManager.getFadeDurationSec(context).toDouble(),
                        ) { message ->
                            withContext(Dispatchers.Main) {
                                progressMsg = message
                            }
                        }
                    } else {
                        val safPath = mediaEngine.getSafParameter(inputUri)
                            ?: error("Không thể mở tệp đã chọn")
                        val audioEncodingArgs = SettingsManager.getAudioEncodingArgs(context)
                        workDir = File(context.cacheDir, "trim_work_${System.currentTimeMillis()}").apply { mkdirs() }
                        val parts = mutableListOf<File>()

                        for ((index, segment) in parsedSegments.withIndex()) {
                            val startSec = segment.startMs / 1000.0
                            val endSec = segment.endMs?.div(1000.0)
                            val durationArgument = endSec
                                ?.minus(startSec)
                                ?.takeIf { it > 0.0 }
                                ?.let { "-t $it" }
                                .orEmpty()
                            val part = File(
                                workDir,
                                "part_${index.toString().padStart(3, '0')}.$outputExtension",
                            )
                            val command = "-y -ss $startSec -i \"$safPath\" $durationArgument -vn $audioEncodingArgs \"${part.absolutePath}\""
                            var succeeded = false
                            mediaEngine.executeFFmpegCommand(
                                command,
                                diagnosticPhase = "trim_audio_segment",
                            ).collect { state ->
                                when (state) {
                                    is MediaEngine.ExecutionState.Progress -> withContext(Dispatchers.Main) {
                                        progressMsg = "Đang cắt đoạn ${index + 1}/${parsedSegments.size}..."
                                    }
                                    is MediaEngine.ExecutionState.Success -> succeeded = true
                                    is MediaEngine.ExecutionState.Error -> withContext(Dispatchers.Main) {
                                        progressMsg = "Không thể xử lý đoạn ${index + 1} (mã ${state.returnCode})"
                                    }
                                    else -> Unit
                                }
                            }
                            require(succeeded && part.isFile && part.length() > 0L) {
                                "Không tạo được đoạn ${index + 1}"
                            }
                            parts += part
                        }

                        val combinedFile = if (parts.size == 1) {
                            parts.first()
                        } else {
                            withContext(Dispatchers.Main) {
                                progressMsg = "Đang nối ${parts.size} đoạn..."
                            }
                            val listFile = File(workDir, "concat.txt").apply {
                                writeText(
                                    parts.joinToString("\n") {
                                        "file '${it.absolutePath.replace("'", "'\\''")}'"
                                    },
                                )
                            }
                            val joinedFile = File(workDir, "joined.$outputExtension")
                            var joined = false
                            mediaEngine.executeFFmpegCommand(
                                "-y -f concat -safe 0 -i \"${listFile.absolutePath}\" -c copy \"${joinedFile.absolutePath}\"",
                                diagnosticPhase = "concat_trim_audio_segments",
                            ).collect { state ->
                                when (state) {
                                    is MediaEngine.ExecutionState.Progress -> withContext(Dispatchers.Main) {
                                        progressMsg = "Đang nối các đoạn..."
                                    }
                                    is MediaEngine.ExecutionState.Success -> joined = true
                                    is MediaEngine.ExecutionState.Error -> withContext(Dispatchers.Main) {
                                        progressMsg = "Không thể nối các đoạn (mã ${state.returnCode})"
                                    }
                                    else -> Unit
                                }
                            }
                            require(joined && joinedFile.isFile && joinedFile.length() > 0L) {
                                "Không tạo được tệp sau khi nối"
                            }
                            joinedFile
                        }

                        val fadeSec = AudioMath.clampedFadeDuration(
                            SettingsManager.getFadeDurationSec(context).toDouble(),
                            totalDurationSec,
                        )
                        if (fadeSec > 0.0) {
                            withContext(Dispatchers.Main) {
                                progressMsg = "Đang áp dụng fade..."
                            }
                            val fadeOutStart = (totalDurationSec - fadeSec).coerceAtLeast(0.0)
                            val fadeFilter = "afade=t=in:st=0:d=$fadeSec,afade=t=out:st=$fadeOutStart:d=$fadeSec"
                            var faded = false
                            mediaEngine.executeFFmpegCommand(
                                "-y -i \"${combinedFile.absolutePath}\" -af \"$fadeFilter\" -vn $audioEncodingArgs \"${localOutput.absolutePath}\"",
                                diagnosticPhase = "apply_trim_audio_fade",
                            ).collect { state ->
                                when (state) {
                                    is MediaEngine.ExecutionState.Progress -> withContext(Dispatchers.Main) {
                                        progressMsg = "Đang hoàn thiện tệp..."
                                    }
                                    is MediaEngine.ExecutionState.Success -> faded = true
                                    is MediaEngine.ExecutionState.Error -> withContext(Dispatchers.Main) {
                                        progressMsg = "Không thể áp dụng fade (mã ${state.returnCode})"
                                    }
                                    else -> Unit
                                }
                            }
                            require(faded) {
                                "Không thể áp dụng hiệu ứng fade"
                            }
                        } else if (!combinedFile.renameTo(localOutput)) {
                            combinedFile.copyTo(localOutput, overwrite = true)
                        }
                        require(localOutput.isFile && localOutput.length() > 0L) {
                            "Không tạo được tệp kết quả"
                        }
                    }

                    withContext(Dispatchers.Main) {
                        progressMsg = "Xử lý thành công"
                        isProcessing = false
                        hasOutput = true
                        outputPath = localOutput.absolutePath
                        outputUriText = null
                        outputDisplayName = ""
                        outputMimeType = ""
                        outputIsPending = false
                        processingJob = null
                    }
                    pendingOutput = null
                }
            } catch (cancelled: CancellationException) {
                pendingOutput?.delete()
                pendingDirectUri?.let { FileExportManager.discardPendingDefaultOutput(context, it) }
                throw cancelled
            } catch (error: Exception) {
                pendingOutput?.delete()
                pendingDirectUri?.let { FileExportManager.discardPendingDefaultOutput(context, it) }
                val message = error.message ?: "Không thể cắt tệp"
                DiagnosticLogger.error(
                    component = "TrimScreen",
                    event = "trim_pipeline_failed",
                    message = message,
                    error = error,
                )
                withContext(Dispatchers.Main) {
                    progressMsg = "Lỗi: $message"
                    isProcessing = false
                    processingJob = null
                    Toast.makeText(context, progressMsg, Toast.LENGTH_LONG).show()
                }
            } finally {
                workDir?.deleteRecursively()
            }
        }
    }

    ToolScaffold(
        title = "Cắt audio / video",
        onNavigateBack = {
            stopSelectedPreview()
            processingJob?.cancel()
            discardPendingResult()
            navController.popBackStack()
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding()
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Button(
                onClick = {
                    dismissKeyboard()
                    launcher.launch(arrayOf("audio/*", "video/*"))
                },
                enabled = !isProcessing,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Chọn file cần cắt")
            }
            RecentMediaQuickButton(
                enabled = !isProcessing,
                onSelect = { uri, name ->
                    dismissKeyboard()
                    applyTrimMedia(uri, name)
                },
            )

            Text(
                text = "File: $fileName",
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            if (selectedUri != null) {
                VideoPlayer(
                    uri = selectedUri,
                    onPlayerReady = { player -> exoPlayer = player },
                )
            }

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = startMs,
                            onValueChange = {
                                startMs = it.filter { char -> char.isDigit() || char == ',' || char == ' ' }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .onFocusChanged { state ->
                                    if (startFieldFocused && !state.isFocused && !endFieldFocused) {
                                        keyboardController?.hide()
                                    }
                                    startFieldFocused = state.isFocused
                                },
                            label = { Text("Bắt đầu (ms, VD: 0, 5000)") },
                            placeholder = { Text("0, 5000") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Text,
                                imeAction = ImeAction.Next,
                            ),
                            keyboardActions = KeyboardActions(
                                onNext = {
                                    focusManager.moveFocus(androidx.compose.ui.focus.FocusDirection.Next)
                                },
                            ),
                        )
                        Button(
                            onClick = {
                                dismissKeyboard()
                                exoPlayer?.let { player ->
                                    val curr = player.currentPosition.toString()
                                    startMs = if (startMs.isBlank()) curr else "$startMs, $curr"
                                }
                            },
                            modifier = Modifier.semantics {
                                contentDescription = "Lấy mốc thời gian bắt đầu đang phát trên trình phát"
                            },
                        ) {
                            Text("Lấy mốc hiện tại")
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = endMs,
                            onValueChange = {
                                endMs = it.filter { char -> char.isDigit() || char == ',' || char == ' ' }
                            },
                            modifier = Modifier
                                .weight(1f)
                                .onFocusChanged { state ->
                                    if (endFieldFocused && !state.isFocused && !startFieldFocused) {
                                        keyboardController?.hide()
                                    }
                                    endFieldFocused = state.isFocused
                                },
                            label = { Text("Kết thúc (VD: 3000, 0)") },
                            placeholder = { Text("3000, 0") },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.Text,
                                imeAction = ImeAction.Done,
                            ),
                            keyboardActions = KeyboardActions(onDone = { dismissKeyboard() }),
                        )
                        Button(
                            onClick = {
                                dismissKeyboard()
                                exoPlayer?.let { player ->
                                    val curr = player.currentPosition.toString()
                                    endMs = if (endMs.isBlank()) curr else "$endMs, $curr"
                                }
                            },
                            modifier = Modifier.semantics {
                                contentDescription = "Lấy mốc thời gian kết thúc đang phát trên trình phát"
                            },
                        ) {
                            Text("Lấy mốc hiện tại")
                        }
                    }

                    OutlinedButton(
                        onClick = ::previewSelectedSegments,
                        enabled = selectedUri != null && !isProcessing,
                        modifier = Modifier
                            .fillMaxWidth()
                            .semantics {
                                contentDescription = if (isPreviewingSelection) {
                                    "Dừng nghe thử các đoạn đang chọn"
                                } else {
                                    "Nghe thử đúng các đoạn đang chọn trước khi cắt"
                                }
                            },
                    ) {
                        Text(
                            if (isPreviewingSelection) {
                                "Dừng nghe thử đoạn đã chọn"
                            } else {
                                "Nghe thử đoạn đã chọn"
                            },
                        )
                    }
                }
            }

            Divider(modifier = Modifier.padding(vertical = 8.dp))

            if (isProcessing || progressMsg.isNotEmpty()) {
                Text(
                    text = progressMsg,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { liveRegion = LiveRegionMode.Polite },
                    textAlign = TextAlign.Center,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                )
                if (isProcessing) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }

            Button(
                onClick = { startTrim() },
                enabled = !isProcessing && selectedUri != null,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Bắt đầu cắt", fontWeight = FontWeight.Bold)
            }

            if (hasOutput) {
                Card(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 8.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        val directUri = outputUriText?.let(Uri::parse)
                        if (directUri != null) {
                            Text(
                                if (outputIsPending) {
                                    "Đã xử lý xong và ghi trực tiếp vào thư mục mặc định. " +
                                        "Bấm Lưu để giữ file; nếu quay lại trước khi lưu, file sẽ tự xóa."
                                } else {
                                    "Đã lưu kết quả: $outputDisplayName"
                                },
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            PendingUriResultActions(
                                uri = directUri,
                                displayName = outputDisplayName,
                                mimeType = outputMimeType,
                                onCommitted = { outputIsPending = false },
                            )
                            Spacer(modifier = Modifier.height(16.dp))
                            Text(
                                "▶ Xem/Nghe file kết quả:",
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(bottom = 8.dp),
                            )
                            VideoPlayer(uri = directUri)
                        } else if (outputPath.isNotBlank()) {
                            Text(
                                "Đã cắt xong! File lưu tạm tại:\n$outputPath",
                                style = MaterialTheme.typography.bodySmall,
                            )
                            Spacer(modifier = Modifier.height(8.dp))
                            ResultFileActions(file = File(outputPath))
                            Spacer(modifier = Modifier.height(16.dp))
                            Text(
                                "▶ Xem/Nghe file kết quả:",
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(bottom = 8.dp),
                            )
                            VideoPlayer(uri = Uri.fromFile(File(outputPath)))
                        }
                    }
                }
            }
        }
    }
}

private fun ffmpegAudioMuxer(extension: String): String = when (extension.lowercase()) {
    "m4a", "aac" -> "mp4"
    "mp3" -> "mp3"
    "wav" -> "wav"
    "flac" -> "flac"
    "ogg" -> "ogg"
    "opus" -> "opus"
    else -> "mp4"
}

private fun validateAudioOutputUri(context: Context, uri: Uri, expectedDurationSec: Double) {
    require(FileExportManager.contentLength(context, uri) > 0L) { "Âm thanh kết quả đang rỗng" }
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(context, uri)
        val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull() ?: 0L
        require(durationMs > 0L) { "Âm thanh kết quả không có thời lượng hợp lệ" }
        if (expectedDurationSec > 0.0) {
            val actualSec = durationMs / 1000.0
            val toleranceSec = maxOf(1.0, expectedDurationSec * 0.08)
            require(abs(actualSec - expectedDurationSec) <= toleranceSec) {
                "Thời lượng âm thanh kết quả sai: mong đợi khoảng %.2f giây, nhận %.2f giây"
                    .format(expectedDurationSec, actualSec)
            }
        }
    } finally {
        retriever.release()
    }
}

private fun validateVideoOutputUri(context: Context, uri: Uri, expectedDurationSec: Double) {
    require(FileExportManager.contentLength(context, uri) > 0L) { "Video kết quả đang rỗng" }
    val retriever = MediaMetadataRetriever()
    try {
        retriever.setDataSource(context, uri)
        val hasVideo = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO).equals("yes", true)
        val durationMs = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
            ?.toLongOrNull() ?: 0L
        val width = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)
            ?.toIntOrNull() ?: 0
        val height = retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)
            ?.toIntOrNull() ?: 0
        require(hasVideo && width > 0 && height > 0) { "Video kết quả không có luồng hình hợp lệ" }
        require(durationMs > 0L) { "Video kết quả không có thời lượng hợp lệ" }
        if (expectedDurationSec > 0.0) {
            val actualSec = durationMs / 1000.0
            val toleranceSec = maxOf(1.0, expectedDurationSec * 0.08)
            require(abs(actualSec - expectedDurationSec) <= toleranceSec) {
                "Thời lượng video kết quả sai: mong đợi khoảng %.2f giây, nhận %.2f giây"
                    .format(expectedDurationSec, actualSec)
            }
        }
    } finally {
        retriever.release()
    }
}
