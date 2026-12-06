package com.aistudio.mediatool.ui.screens

import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.Saver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.navigation.NavController
import com.aistudio.mediatool.core.RecentMediaBuffer
import com.aistudio.mediatool.navigation.Route
import com.aistudio.mediatool.ui.components.RecentMediaQuickButton
import com.aistudio.mediatool.core.DocumentUtils
import com.aistudio.mediatool.core.FileExportManager
import com.aistudio.mediatool.core.GetMultipleContentsWithMimeTypes
import com.aistudio.mediatool.core.SettingsManager
import com.aistudio.mediatool.core.diagnostics.DiagnosticLogger
import com.aistudio.mediatool.core.media.AudioMath
import com.aistudio.mediatool.core.media.JoinAudioMode
import com.aistudio.mediatool.core.media.JoinFadeCurve
import com.aistudio.mediatool.core.media.JoinAudioPlan
import com.aistudio.mediatool.core.media.JoinAudioInspector
import com.aistudio.mediatool.core.media.MixRenderPlan
import com.aistudio.mediatool.core.media.TruePeakAnalyzer
import com.aistudio.mediatool.core.media.TruePeakLimiter
import com.aistudio.mediatool.ui.components.CompactDropdown
import com.aistudio.mediatool.ui.components.AccessibleSliderColumn
import com.aistudio.mediatool.core.media.MediaEngine
import com.aistudio.mediatool.ui.components.AudioPreviewSource
import com.aistudio.mediatool.ui.components.PendingUriResultActions
import com.aistudio.mediatool.ui.components.ResultFileActions
import com.aistudio.mediatool.ui.components.ToolScaffold
import com.aistudio.mediatool.ui.components.UnifiedAudioPlayer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private val UriStateListSaver = Saver<androidx.compose.runtime.snapshots.SnapshotStateList<Uri>, ArrayList<String>>(
    save = { values -> ArrayList(values.map(Uri::toString)) },
    restore = { values -> mutableStateListOf<Uri>().apply { addAll(values.map(Uri::parse)) } },
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun JoinScreen(navController: NavController) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val mediaEngine = remember { MediaEngine(context) }

    val selectedUris = rememberSaveable(saver = UriStateListSaver) { mutableStateListOf<Uri>() }

    var isProcessing by remember { mutableStateOf(false) }
    var joinModeIndex by rememberSaveable { mutableIntStateOf(0) }
    var crossfadeSeconds by rememberSaveable { mutableFloatStateOf(3f) }
    var curveIndex by rememberSaveable { mutableIntStateOf(1) }
    var progressMsg by remember { mutableStateOf("") }
    var hasOutput by rememberSaveable { mutableStateOf(false) }
    var outputPath by rememberSaveable { mutableStateOf("") }
    var outputUriText by rememberSaveable { mutableStateOf<String?>(null) }
    var outputDisplayName by rememberSaveable { mutableStateOf("") }
    var outputMimeType by rememberSaveable { mutableStateOf("") }
    var outputIsPending by rememberSaveable { mutableStateOf(false) }

    fun clearResultState() {
        hasOutput = false
        outputPath = ""
        outputUriText = null
        outputDisplayName = ""
        outputMimeType = ""
        outputIsPending = false
    }

    LaunchedEffect(Unit) {
        RecentMediaBuffer.consumePendingHandoff(Route.Join.path)?.let { entry ->
            if (!entry.isVideo) {
                runCatching { entry.contentUri(context) }.onSuccess { uri ->
                    if (uri !in selectedUris) selectedUris.add(uri)
                    clearResultState()
                }
            }
        }
    }

    val launcher = rememberLauncherForActivityResult(GetMultipleContentsWithMimeTypes()) { uris ->
        uris.forEach { uri ->
            DocumentUtils.persistReadPermission(context, uri)
            if (uri !in selectedUris) selectedUris.add(uri)
        }
        clearResultState()
    }

    fun startJoinAudio() {
        try {
            if (selectedUris.size < 2) {
                Toast.makeText(context, "Vui lòng chọn ít nhất 2 file để nối", Toast.LENGTH_SHORT).show()
                return
            }

            isProcessing = true
            progressMsg = "Đang chuẩn bị nối..."
            clearResultState()
            val inputUris = selectedUris.toList()
            val mode = JoinAudioMode.entries[joinModeIndex]
            val fade = crossfadeSeconds.toDouble()
            val curve = JoinFadeCurve.entries[curveIndex]
            val preferred = SettingsManager.getAudioOutputFormat(context)
            val bitrate = SettingsManager.getAudioBitrateInt(context)

            coroutineScope.launch(Dispatchers.IO) {
                var pendingOutput: File? = null
                var pendingDirectUri: Uri? = null
                val staged = mutableListOf<File>()
                var concatList: File? = null
                var verifyDir: File? = null
                try {
                    val sources = if (mode == JoinAudioMode.COPY) {
                        // Local files make concat demuxer reopening/seek deterministic.
                        inputUris.map { uri ->
                            mediaEngine.copyUriToCache(uri, "join_original").also(staged::add)
                                .let { JoinAudioInspector.probe(it.absolutePath) }
                        }
                    } else inputUris.map { uri ->
                        val probePath = mediaEngine.getSafParameter(uri) ?: error("Không đọc được nguồn")
                        JoinAudioInspector.probe(probePath)
                    }
                    val globalFadeSec = if (mode == JoinAudioMode.SETTINGS) SettingsManager.getFadeDurationSec(context).toDouble() else 0.0
                    val plan = JoinAudioPlan.build(sources,mode,preferred,globalFadeSec,fade,curve)
                    val ext = plan.extension
                    val verifyLocally = mode == JoinAudioMode.COPY || mode == JoinAudioMode.CROSSFADE
                    val directOutput = if (!verifyLocally && FileExportManager.hasDefaultSaveLocation(context)) {
                        FileExportManager.createPendingDefaultOutput(context, "joined_audio", ext)
                    } else {
                        null
                    }
                    pendingDirectUri = directOutput?.uri
                    val outputFile = if (directOutput == null) {
                        FileExportManager.resultFile(context, "joined_audio", ext).also { pendingOutput = it }
                    } else {
                        null
                    }
                    val outputTarget = directOutput?.let {
                        mediaEngine.getSafParameter(it.uri, "w")
                            ?: error("Không thể mở tệp đầu ra trong thư mục mặc định")
                    } ?: requireNotNull(outputFile).absolutePath

                    val totalDurationMs = plan.expectedDurationMs
                    if (directOutput == null && totalDurationMs > 0L) {
                        val channelCount = if (plan.outputLayout == "mono") 1 else if (plan.outputLayout == "stereo") 2
                            else sources.maxOf { it.channels }
                        val pcmEstimate = (totalDurationMs.toDouble() * plan.inputRate * channelCount * 4 / 1000).toLong()
                        val reserve = 128L*1024*1024
                        require(android.os.StatFs(context.cacheDir.absolutePath).availableBytes >= pcmEstimate + reserve) {
                            "Không đủ dung lượng tạm để tạo bản nối; hãy chọn thư mục lưu hoặc giải phóng dung lượng."
                        }
                    }
                    val allDurationsKnown = totalDurationMs > 0
                    val safPaths = if (mode == JoinAudioMode.COPY) sources.map { it.path }
                        else inputUris.map { mediaEngine.getSafParameter(it) ?: error("Không đọc được nguồn") }
                    val inputs = safPaths.joinToString(" ") { "-i ${MixRenderPlan.quoted(it)}" }
                    val formatArg = " -f ${joinAudioMuxer(ext)}" + if (ext == "wav") " -rf64 auto" else ""
                    val command = if (mode == JoinAudioMode.COPY) {
                        val list = File.createTempFile("join_list_",".ffconcat",context.cacheDir)
                        concatList = list
                        list.writeText("ffconcat version 1.0\n" + safPaths.joinToString("\n") { local ->
                            // FFconcat single-quote escaping. All paths are locally staged.
                            "file '" + local.replace("'","'\\''") + "'"
                        } + "\n")
                        "-y -f concat -safe 0 -i ${MixRenderPlan.quoted(list.absolutePath)} -map 0:a:0 -c:a copy$formatArg ${MixRenderPlan.quoted(outputTarget)}"
                    } else {
                        "-y $inputs -filter_complex ${MixRenderPlan.quoted(plan.graph)} -map ${MixRenderPlan.quoted("[outa]")} " +
                            "${plan.outputFormat.encodingArgs(bitrate)}$formatArg ${MixRenderPlan.quoted(outputTarget)}"
                    }

                    suspend fun verifyCopy(output: File) {
                        val directory = File(context.cacheDir, "join_verify_${java.util.UUID.randomUUID()}").apply { mkdirs() }
                        verifyDir = directory
                        val expected = File(directory,"expected.md5")
                        val actual = File(directory,"actual.md5")
                        val codec = checkNotNull(plan.verifyPcmCodec)
                        // Independently decode and concatenate source PCM for the reference.
                        // The original packet copy is only accepted if its decoded samples match.
                        val refGraph = sources.indices.joinToString(";") { i ->
                            "[$i:a:0]asetpts=N/SR/TB[verify_$i]"
                        } + ";" + sources.indices.joinToString("") { "[verify_$it]" } +
                            "concat=n=${sources.size}:v=0:a=1[verify]"
                        suspend fun hash(command: String, hashFile: File) {
                            var ok = false
                            mediaEngine.executeFFmpegCommand(command,"join_verify_pcm").collect { state ->
                                if (state is MediaEngine.ExecutionState.Success) ok = true
                                if (state is MediaEngine.ExecutionState.Error) error("Không xác minh được PCM đã nối")
                            }
                            require(ok && hashFile.isFile)
                        }
                        hash("-y $inputs -filter_complex ${MixRenderPlan.quoted(refGraph)} -map ${MixRenderPlan.quoted("[verify]")} -c:a $codec -f md5 ${MixRenderPlan.quoted(expected.absolutePath)}",expected)
                        hash("-y -i ${MixRenderPlan.quoted(output.absolutePath)} -map 0:a:0 -c:a $codec -f md5 ${MixRenderPlan.quoted(actual.absolutePath)}",actual)
                        val referenceHash = expected.readText().trim()
                        val outputHash = actual.readText().trim()
                        require(referenceHash.matches(Regex("MD5=[0-9a-fA-F]{32}")) && referenceHash == outputHash) {
                            "Stream copy không khớp PCM nối nguyên bản; hãy chọn Nối lossless"
                        }
                    }
                    var peakDescription = ""
                    var succeeded = false
                    
                    mediaEngine.executeFFmpegCommand(
                        command,
                        diagnosticPhase = if (directOutput != null) "join_audio_direct_saf" else "join_audio",
                    ).collect { state ->
                        withContext(Dispatchers.Main) {
                            when (state) {
                                is MediaEngine.ExecutionState.Connecting -> {
                                    progressMsg = "Đang khởi tạo FFmpeg..."
                                }
                                is MediaEngine.ExecutionState.Progress -> {
                                    val percent = AudioMath.progressPercent(state.timeInMilliseconds, totalDurationMs)
                                    progressMsg = if (totalDurationMs > 0L) "Đang xử lý: $percent%" else "Đang xử lý…"
                                }
                                is MediaEngine.ExecutionState.Success -> succeeded = true
                                is MediaEngine.ExecutionState.Error -> error("FFmpeg không thể nối một hoặc nhiều tệp")
                            }
                        }
                    }
                    require(succeeded) { "Không tạo được tệp kết quả" }
                    if (directOutput != null) require(FileExportManager.contentLength(context,directOutput.uri)>0L)
                    else require(requireNotNull(outputFile).isFile && outputFile.length()>0L)
                    if (mode == JoinAudioMode.COPY) {
                        withContext(Dispatchers.Main) { progressMsg = "Đang kiểm chứng PCM nối nguyên bản..." }
                        verifyCopy(requireNotNull(outputFile))
                    }
                    if (mode == JoinAudioMode.CROSSFADE) {
                        withContext(Dispatchers.Main) { progressMsg = "Đang đo đỉnh tín hiệu crossfade..." }
                        val peak = TruePeakAnalyzer.measure(requireNotNull(outputFile))
                        require(!TruePeakLimiter.exceedsCeiling(peak,-1.0)) {
                            "Crossfade vượt trần true peak sau mã hóa; hãy chọn chuyển tiếp Linear hoặc giảm gain nguồn."
                        }
                        if (peak.isFinite()) peakDescription = " • ${"%.2f".format(java.util.Locale.US,peak)} dBTP"
                    }
                    val outRead = if (directOutput != null) mediaEngine.getSafParameter(directOutput.uri)
                        ?: error("Không đọc được tệp đầu ra") else requireNotNull(outputFile).absolutePath
                    val checked = JoinAudioInspector.probe(outRead)
                    if (totalDurationMs > 0L && checked.durationMs > 0L) {
                        require(kotlin.math.abs(checked.durationMs-totalDurationMs) <= maxOf(250L, (totalDurationMs*0.001).toLong())) {
                            "Thời lượng tệp nối không khớp dự kiến"
                        }
                    }
                    if (mode != JoinAudioMode.SETTINGS) {
                        require(checked.sampleRate == plan.inputRate && checked.layout == plan.outputLayout) {
                            "Sample rate hoặc bố trí kênh đầu ra không khớp"
                        }
                    }
                    withContext(Dispatchers.Main) {
                        val detail = when (mode) {
                            JoinAudioMode.COPY -> "PCM trùng khớp — không mã hóa lại"
                            JoinAudioMode.CROSSFADE -> "Crossfade ${plan.appliedCrossfadesMs.sum()} ms • ${plan.outputFormat.label}$peakDescription"
                            else -> "${plan.outputFormat.label} • ${checked.sampleRate} Hz • ${checked.layout}"
                        }
                        progressMsg = "Nối thành công • $detail" +
                            if (globalFadeSec > 0.0 && !allDurationsKnown) " (bỏ qua fade vì thiếu thời lượng)" else ""
                        hasOutput = true
                        if (directOutput != null) {
                            outputPath = ""
                            outputUriText = directOutput.uri.toString()
                            outputDisplayName = directOutput.displayName
                            outputMimeType = directOutput.mimeType
                            outputIsPending = true
                            pendingDirectUri = null
                        } else {
                            outputPath = requireNotNull(outputFile).absolutePath
                            outputUriText = null
                            pendingOutput = null
                        }
                        isProcessing = false
                        Toast.makeText(context,"Nối file thành công!",Toast.LENGTH_SHORT).show()
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    pendingOutput?.delete()
                    pendingDirectUri?.let { FileExportManager.discardPendingDefaultOutput(context, it) }
                    throw cancelled
                } catch (e: Exception) {
                    pendingOutput?.delete()
                    pendingDirectUri?.let { FileExportManager.discardPendingDefaultOutput(context, it) }
                    DiagnosticLogger.error(
                        component = "JoinScreen",
                        event = "join_pipeline_failed",
                        message = e.message,
                        error = e,
                    )
                    withContext(Dispatchers.Main) {
                        progressMsg = "Không thể nối tệp: ${e.message ?: "lỗi không xác định"}"
                        isProcessing = false
                        Toast.makeText(context, progressMsg, Toast.LENGTH_LONG).show()
                    }
                } finally {
                    staged.forEach { it.delete() }
                    concatList?.delete()
                    verifyDir?.deleteRecursively()
                }
            }
        } catch (e: Exception) {
            DiagnosticLogger.error(
                component = "JoinScreen",
                event = "join_start_failed",
                message = e.message,
                error = e,
            )
            Toast.makeText(context, "Lỗi khi bắt đầu: ${e.message}", Toast.LENGTH_LONG).show()
            isProcessing = false
        }
    }

    ToolScaffold(
        title = "Nối nhiều tệp audio",
        onNavigateBack = { navController.popBackStack() },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            val mode = JoinAudioMode.entries[joinModeIndex]
            val currentFormatStr = when (mode) {
                JoinAudioMode.COPY -> "PCM/FLAC nguyên bản (chỉ khi tương thích)"
                JoinAudioMode.LOSSLESS -> "Tự chọn độ sâu bit theo nguồn"
                JoinAudioMode.CROSSFADE -> "WAV float32 / WAV24 / FLAC24"
                else -> SettingsManager.getAudioOutputFormat(context).label + " " + SettingsManager.getAudioBitrateArg(context)
            }

            Surface(
                modifier = Modifier.fillMaxWidth(),
                color = MaterialTheme.colorScheme.secondaryContainer,
                shape = MaterialTheme.shapes.medium,
            ) {
                Text(
                    "Đầu ra: $currentFormatStr",
                    textAlign = TextAlign.Center,
                    modifier = Modifier.padding(12.dp),
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                )
            }

            if (!isProcessing) {
                CompactDropdown(label = "Cách nối", values = JoinAudioMode.entries.map { it.label },
                    selectedIndex = joinModeIndex, onSelected = { joinModeIndex = it; clearResultState() },
                    modifier = Modifier.fillMaxWidth())
                if (mode == JoinAudioMode.CROSSFADE) {
                    AccessibleSliderColumn(label = "Crossfade: ${"%.1f".format(java.util.Locale.US,crossfadeSeconds)} giây",
                        value = crossfadeSeconds, valueRange = 0.1f..10f,
                        onValueChange = { crossfadeSeconds = it; clearResultState() })
                    CompactDropdown(label = "Dạng chuyển tiếp", values = JoinFadeCurve.entries.map { it.label },
                        selectedIndex = curveIndex, onSelected = { curveIndex = it; clearResultState() },
                        modifier = Modifier.fillMaxWidth())
                    Text("Hai đoạn chồng lên nhau nên tổng thời lượng giảm. Giới hạn fade theo độ dài từng tệp; kiểm tra trần −1 dBTP.",
                        style = MaterialTheme.typography.bodySmall)
                } else if (mode == JoinAudioMode.COPY) {
                    Text("Chỉ PCM/FLAC có thông số giống nhau. Dùng bộ nhớ tạm để kiểm chứng PCM; không tự chuyển sang mã hóa lại.",
                        style = MaterialTheme.typography.bodySmall)
                } else if (mode == JoinAudioMode.LOSSLESS) {
                    Text("Giữ sample rate/kênh chung; nếu khác nhau dùng rate cao nhất và stereo cho nguồn mono/stereo. Không áp dụng fade tự động.",
                        style = MaterialTheme.typography.bodySmall)
                }
            }

            Button(
                onClick = { launcher.launch(arrayOf("audio/*")) },
                enabled = !isProcessing,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Chọn Thêm File Audio (Chọn nhiều được)")
            }
            RecentMediaQuickButton(
                actionLabelPrefix = "Thêm bài vừa làm",
                audioOnly = true,
                enabled = !isProcessing,
                onSelect = { uri, _ ->
                    if (uri !in selectedUris) selectedUris.add(uri)
                    clearResultState()
                },
            )

            Card(
                modifier = Modifier.fillMaxWidth(),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Column(modifier = Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(text = "Danh sách file (${selectedUris.size}):", fontWeight = FontWeight.Bold)
                    if (selectedUris.isEmpty()) {
                        Text("Chưa chọn file nào.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                    } else {
                        selectedUris.forEachIndexed { index, uri ->
                            val name = DocumentUtils.displayName(context, uri)
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(4.dp),
                            ) {
                                Text(
                                    text = "${index + 1}. $name",
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.weight(1f),
                                )
                                TextButton(
                                    onClick = {
                                        selectedUris.add(index + 1, uri)
                                        clearResultState()
                                    },
                                    enabled = !isProcessing,
                                    modifier = Modifier.semantics {
                                        contentDescription = "Lặp lại file $name một lần ngay sau vị trí ${index + 1}"
                                    },
                                ) {
                                    Text("Lặp lại")
                                }
                                IconButton(
                                    onClick = {
                                        selectedUris.removeAt(index)
                                        clearResultState()
                                    },
                                    enabled = !isProcessing,
                                    modifier = Modifier.semantics {
                                        contentDescription = "Xóa file $name khỏi danh sách"
                                    },
                                ) {
                                    Icon(
                                        Icons.Default.Delete,
                                        contentDescription = null,
                                        tint = MaterialTheme.colorScheme.error,
                                    )
                                }
                            }
                        }
                    }
                }
            }

            UnifiedAudioPlayer(
                sources = selectedUris.mapIndexed { index, uri ->
                    AudioPreviewSource(
                        id = "$index:${uri}",
                        label = "${index + 1}. ${DocumentUtils.displayName(context, uri)}",
                        uri = uri,
                    )
                },
                title = "Nghe thử file đã chọn",
            )

            if (isProcessing || progressMsg.isNotEmpty()) {
                Text(
                    text = progressMsg,
                    modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite },
                    textAlign = TextAlign.Center,
                    fontWeight = FontWeight.Bold,
                    color = MaterialTheme.colorScheme.primary,
                )
                if (isProcessing) {
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                }
            }

            Button(
                onClick = { startJoinAudio() },
                enabled = !isProcessing && selectedUris.size >= 2,
                modifier = Modifier.fillMaxWidth().padding(top = 16.dp),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.errorContainer,
                    contentColor = MaterialTheme.colorScheme.onErrorContainer,
                ),
            ) {
                Text("BẮT ĐẦU NỐI FILE", color = Color(0xFFFF0000), fontWeight = FontWeight.Bold)
            }

            if (hasOutput) {
                Card(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer),
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        val directUri = outputUriText?.let(Uri::parse)
                        if (directUri != null) {
                            Text(
                                if (outputIsPending) {
                                    "Nối xong và đã ghi trực tiếp vào thư mục mặc định. " +
                                        "Bấm Lưu để giữ file; rời màn trước khi lưu sẽ tự xóa."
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
                            // Pending SAF outputs are intentionally deleted on leaving
                            // their screen. Analyze only after explicit user commit.
                            if (!outputIsPending) OutlinedButton(
                                onClick = { navController.navigate(Route.AudioAnalyzer.forSources(directUri)) },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("Phân tích kết quả đã lưu") }
                            Spacer(modifier = Modifier.height(16.dp))
                            UnifiedAudioPlayer(
                                sources = listOf(
                                    AudioPreviewSource(
                                        id = "joined-output-direct",
                                        label = "Kết quả nối",
                                        uri = directUri,
                                    ),
                                ),
                                title = "Nghe file kết quả",
                            )
                        } else if (outputPath.isNotBlank()) {
                            Text("Nối xong! File tạm:\n$outputPath", style = MaterialTheme.typography.bodySmall)
                            Spacer(modifier = Modifier.height(8.dp))
                            ResultFileActions(file = File(outputPath))
                            OutlinedButton(onClick = { navController.navigate(Route.AudioAnalyzer.forSources(Uri.fromFile(File(outputPath)))) },
                                modifier = Modifier.fillMaxWidth()) { Text("Phân tích kết quả") }
                            Spacer(modifier = Modifier.height(16.dp))
                            UnifiedAudioPlayer(
                                sources = listOf(
                                    AudioPreviewSource(
                                        id = "joined-output",
                                        label = "Kết quả nối",
                                        uri = Uri.fromFile(File(outputPath)),
                                    ),
                                ),
                                title = "Nghe file kết quả",
                            )
                        }
                    }
                }
            }

            OutlinedButton(
                onClick = {
                    selectedUris.clear()
                    clearResultState()
                },
                enabled = !isProcessing,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text("Xóa danh sách hiện tại")
            }
        }
    }
}

private fun joinAudioMuxer(extension: String): String = when (extension.lowercase()) {
    "m4a", "aac" -> "mp4"
    "mp3" -> "mp3"
    "wav" -> "wav"
    "flac" -> "flac"
    "ogg" -> "ogg"
    "opus" -> "opus"
    else -> "mp4"
}
