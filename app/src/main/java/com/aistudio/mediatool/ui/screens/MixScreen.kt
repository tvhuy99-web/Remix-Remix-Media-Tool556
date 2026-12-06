package com.aistudio.mediatool.ui.screens

import android.content.Context
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.common.MediaItem
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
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
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.navigation.NavController
import com.aistudio.mediatool.core.RecentMediaBuffer
import com.aistudio.mediatool.navigation.Route
import com.aistudio.mediatool.ui.components.RecentMediaQuickButton
import com.aistudio.mediatool.core.GetContentWithMimeTypes
import com.aistudio.mediatool.core.GetMultipleContentsWithMimeTypes
import com.aistudio.mediatool.core.DocumentUtils
import com.aistudio.mediatool.core.diagnostics.DiagnosticLogger
import com.aistudio.mediatool.core.FileExportManager
import com.aistudio.mediatool.core.SettingsManager
import com.aistudio.mediatool.core.media.MediaEngine
import com.aistudio.mediatool.core.media.AudioMath
import com.aistudio.mediatool.core.media.TimelineSegments
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import com.aistudio.mediatool.core.media.MixRenderPlan
import com.aistudio.mediatool.core.media.MixTrackConfig
import com.aistudio.mediatool.core.media.TimelineSegment
import com.aistudio.mediatool.core.audio.MixPreviewEngine
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import com.aistudio.mediatool.ui.components.AccessibleCheckboxRow
import com.aistudio.mediatool.ui.components.AccessibleSliderColumn
import com.aistudio.mediatool.ui.components.ToolScaffold
import com.aistudio.mediatool.ui.components.ResultFileActions

data class BgAudioItem(
    val id: String = java.util.UUID.randomUUID().toString(),
    val uri: Uri,
    val name: String,
    val starts: String = "",
    val ends: String = "",
    val volume: Float = 0.3f,
    val pan: Int = 50, // 0=Trái, 50=Giữa, 100=Phải
    val pansStr: String = "" // Cho Pan Nâng cao (mỗi đoạn 1 giá trị)
)


private val BgAudioStateListSaver = Saver<androidx.compose.runtime.snapshots.SnapshotStateList<BgAudioItem>, ArrayList<String>>(
    save = { items ->
        ArrayList(items.flatMap { item ->
            listOf(
                item.id,
                item.uri.toString(),
                item.name,
                item.starts,
                item.ends,
                item.volume.toString(),
                item.pan.toString(),
                item.pansStr,
            )
        })
    },
    restore = { values ->
        mutableStateListOf<BgAudioItem>().apply {
            addAll(values.chunked(8).mapNotNull { row ->
                val uri = row.getOrNull(1)?.let(Uri::parse) ?: return@mapNotNull null
                BgAudioItem(
                    id = row.getOrNull(0).orEmpty().ifBlank { java.util.UUID.randomUUID().toString() },
                    uri = uri,
                    name = row.getOrNull(2).orEmpty().ifBlank { "Âm thanh" },
                    starts = row.getOrNull(3).orEmpty(),
                    ends = row.getOrNull(4).orEmpty(),
                    volume = row.getOrNull(5)?.toFloatOrNull()?.coerceIn(0f, 1.5f) ?: 0.3f,
                    pan = row.getOrNull(6)?.toIntOrNull()?.coerceIn(0, 100) ?: 50,
                    pansStr = row.getOrNull(7).orEmpty(),
                )
            })
        }
    },
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MixScreen(navController: NavController) {
    val context = LocalContext.current
    val coroutineScope = rememberCoroutineScope()
    val mediaEngine = remember { MediaEngine(context) }
    
    var isMixModeVideo by rememberSaveable { mutableStateOf(false) }
    
    // Base File
    var baseUriText by rememberSaveable { mutableStateOf<String?>(null) }
    val baseUri = baseUriText?.let(Uri::parse)
    var baseName by rememberSaveable { mutableStateOf("Chưa chọn") }
    var baseStarts by rememberSaveable { mutableStateOf("") }
    var baseEnds by rememberSaveable { mutableStateOf("") }
    var muteBaseVideo by rememberSaveable { mutableStateOf(false) }
    var baseVolume by rememberSaveable { mutableStateOf(1.0f) }
    var basePan by rememberSaveable { mutableStateOf(50) }
    
    // Background Audios
    val bgAudios = rememberSaveable(saver = BgAudioStateListSaver) { mutableStateListOf<BgAudioItem>() }
    var loopBg by rememberSaveable { mutableStateOf(false) }
    var autoDuck by rememberSaveable { mutableStateOf(false) }
    
    var isProcessing by remember { mutableStateOf(false) }
    var isPreviewing by remember { mutableStateOf(false) }
    var previewJob by remember { mutableStateOf<Job?>(null) }
    var previewPositionMs by remember { mutableLongStateOf(0L) }
    var previewStartText by rememberSaveable { mutableStateOf("0") }
    var playingAudioIndex by remember { mutableStateOf(-1) }
    var singleAudioPlayer by remember { mutableStateOf<ExoPlayer?>(null) }
    var progressMsg by remember { mutableStateOf("Sẵn sàng") }
    var hasOutput by rememberSaveable { mutableStateOf(false) }
    var outputPath by rememberSaveable { mutableStateOf("") }
    
    var showLiveConsole by remember { mutableStateOf(false) }
    
    var advPanEnabled by rememberSaveable { mutableStateOf(false) }
    var showAdvPanDialog by remember { mutableStateOf(false) }
    var basePansStr by rememberSaveable { mutableStateOf("") }
    
    // Players for Preview
    var basePlayer by remember { mutableStateOf<ExoPlayer?>(null) }
    var isBasePlaying by remember { mutableStateOf(false) }
    
    if (showLiveConsole) {
        LiveConsoleDialog(
            context = context,
            baseUri = baseUri,
            baseName = baseName,
            bgAudios = bgAudios,
            muteBaseVideo = muteBaseVideo,
            baseVolume = baseVolume,
            basePan = basePan,
            onDismissRequest = { showLiveConsole = false },
            onApply = { bStart, bEnd, bgStarts, bgEnds ->
                baseStarts = bStart
                baseEnds = bEnd
                
                val updatedAudios = bgAudios.mapIndexed { index, audio ->
                    audio.copy(
                        starts = bgStarts.getOrNull(index) ?: "",
                        ends = bgEnds.getOrNull(index) ?: ""
                    )
                }
                bgAudios.clear()
                bgAudios.addAll(updatedAudios)
                
                showLiveConsole = false
                Toast.makeText(context, "Đã áp dụng mốc thời gian từ Trạm trộn DJ", Toast.LENGTH_SHORT).show()
            }
        )
    }

    // Clean up players on dispose
    DisposableEffect(Unit) {
        onDispose {
            basePlayer?.release()
            previewJob?.cancel()
            singleAudioPlayer?.release()
        }
    }

    // A changed project must never keep playing an obsolete render graph.
    val previewProjectKey = listOf(baseUriText, baseStarts, baseEnds, baseVolume, basePan,
        basePansStr, muteBaseVideo, loopBg, autoDuck, advPanEnabled, isMixModeVideo, bgAudios.toList())
    LaunchedEffect(previewProjectKey) {
        if (isPreviewing) {
            previewJob?.cancel()
            progressMsg = "Đã đổi cấu hình; hãy phát lại để nghe đúng bản mix mới"
        }
    }

    LaunchedEffect(Unit) {
        RecentMediaBuffer.consumePendingHandoff(Route.Mix.path)?.let { entry ->
            runCatching { entry.contentUri(context) }.onSuccess { uri ->
                isMixModeVideo = entry.isVideo
                baseUriText = uri.toString()
                baseName = entry.displayName
            }
        }
    }

    val launcherBase = rememberLauncherForActivityResult(GetContentWithMimeTypes()) { uri ->
        if (uri != null) {
            DocumentUtils.persistReadPermission(context, uri)
            baseUriText = uri.toString()
            baseName = DocumentUtils.displayName(context, uri)
            
            // Release existing player so it reloads the new file
            basePlayer?.release()
            basePlayer = null
            isBasePlaying = false
            hasOutput = false
            outputPath = ""
        }
    }

    val launcherBg = rememberLauncherForActivityResult(GetMultipleContentsWithMimeTypes()) { uris ->
        uris.forEach { uri ->
            DocumentUtils.persistReadPermission(context, uri)
            if (bgAudios.size < 5 && bgAudios.none { it.uri == uri }) {
                val name = DocumentUtils.displayName(context, uri)
                bgAudios.add(BgAudioItem(uri = uri, name = name))
                hasOutput = false
                outputPath = ""
            } else {
                Toast.makeText(context, "Chỉ được chọn tối đa 5 nhạc nền", Toast.LENGTH_SHORT).show()
            }
        }
    }


    fun toggleBasePlayer() {
        if (isPreviewing || isProcessing) return
        if (baseUri == null) {
            Toast.makeText(context, "Chưa chọn file gốc", Toast.LENGTH_SHORT).show()
            return
        }
        if (isBasePlaying && basePlayer != null) {
            basePlayer?.pause()
            isBasePlaying = false
        } else {
            if (basePlayer == null) {
                basePlayer = ExoPlayer.Builder(context).build().apply {
                    setMediaItem(MediaItem.fromUri(baseUri!!))
                    prepare()
                    addListener(object : androidx.media3.common.Player.Listener {
                        override fun onPlaybackStateChanged(state: Int) {
                            if (state == androidx.media3.common.Player.STATE_ENDED) {
                                isBasePlaying = false
                            }
                        }
                    })
                }
            }
            val vol = if (muteBaseVideo) 0f else baseVolume
            basePlayer?.volume = vol
            
            // Try to parse starts as Long
            try {
                val startsSplit = baseStarts.split(",").filter { it.isNotBlank() }
                if (startsSplit.isNotEmpty()) {
                    val s = startsSplit[0].trim().toLongOrNull() ?: 0L
                    if (s >= 0) basePlayer?.seekTo(s)
                }
            } catch (e: Exception) {}
            
            basePlayer?.play()
            isBasePlaying = true
        }
    }

    data class TrackSnapshot(
        val uri: Uri, val segments: List<TimelineSegment>, val gain: Float,
        val pan: Int, val pans: List<Int>, val name: String,
    )
    data class ProjectSnapshot(
        val base: TrackSnapshot, val backgrounds: List<TrackSnapshot>,
        val video: Boolean, val mute: Boolean, val loop: Boolean, val duck: Boolean, val fade: Double,
    )

    fun snapshotProject(): ProjectSnapshot {
        val uri = requireNotNull(baseUri) { "Chưa chọn file gốc" }
        require(bgAudios.isNotEmpty()) { "Cần ít nhất 1 nhạc nền" }
        fun track(source: Uri, starts: String, ends: String, gain: Float, pan: Int, pans: String, name: String): TrackSnapshot {
            val parsed = TimelineSegments.parse(starts, ends)
            val segments = requireNotNull(parsed.segments) { "$name: ${parsed.error ?: "Mốc thời gian không hợp lệ"}" }
            val advanced = if (advPanEnabled) pans.split(",").mapNotNull { it.trim().toIntOrNull() } else emptyList()
            return TrackSnapshot(source, segments, gain, pan, advanced, name)
        }
        return ProjectSnapshot(
            track(uri, baseStarts, baseEnds, baseVolume, basePan, basePansStr, baseName),
            bgAudios.map { track(it.uri, it.starts, it.ends, it.volume, it.pan, it.pansStr, it.name) },
            isMixModeVideo, muteBaseVideo, loopBg, autoDuck,
            SettingsManager.getFadeDurationSec(context).toDouble(),
        )
    }

    suspend fun preparePlan(project: ProjectSnapshot): MixRenderPlan = withContext(Dispatchers.IO) {
        fun read(track: TrackSnapshot): MixTrackConfig {
            val retriever = android.media.MediaMetadataRetriever()
            val duration: Long
            val hasAudio: Boolean
            try {
                retriever.setDataSource(context, track.uri)
                duration = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull() ?: 0L
                hasAudio = retriever.extractMetadata(android.media.MediaMetadataRetriever.METADATA_KEY_HAS_AUDIO).equals("yes", true)
            } finally {
                retriever.release()
            }
            require(duration > 0L) { "Không đọc được thời lượng: ${track.name}" }
            val input = mediaEngine.getSafParameter(track.uri) ?: error("Không đọc được: ${track.name}")
            return MixTrackConfig(input, duration, track.segments, track.gain, track.pan, track.pans, hasAudio)
        }
        val base = read(project.base)
        val backgrounds = project.backgrounds.map(::read)
        require(backgrounds.all { it.hasAudio }) { "Nhạc nền không chứa luồng âm thanh hợp lệ" }
        MixRenderPlan.build(base, backgrounds, project.video, project.mute, project.loop, project.duck, project.fade)
    }

    fun togglePreviewMix() {
        if (previewJob != null) {
            previewJob?.cancel()
            return
        }
        if (isProcessing) return
        val project = runCatching { snapshotProject() }.getOrElse {
            Toast.makeText(context, it.message, Toast.LENGTH_LONG).show()
            return
        }
        val start = previewStartText.trim().toLongOrNull()
        if (start == null || start < 0L) {
            Toast.makeText(context, "Mốc nghe thử phải là mili-giây không âm", Toast.LENGTH_LONG).show()
            return
        }
        basePlayer?.pause()
        isBasePlaying = false
        singleAudioPlayer?.release()
        singleAudioPlayer = null
        playingAudioIndex = -1
        previewPositionMs = start
        isPreviewing = true
        progressMsg = "Đang khởi tạo mixer PCM đồng bộ..."
        previewJob = coroutineScope.launch {
            try {
                val plan = preparePlan(project)
                require(start < plan.durationMs) { "Mốc nghe thử nằm ngoài timeline" }
                MixPreviewEngine.play(context, plan, start,
                    onPosition = { previewPositionMs = it },
                    onStarted = { progressMsg = "Đang nghe thử bản mix (đầy đủ hiệu ứng)" },
                )
                progressMsg = "Đã phát hết timeline"
            } catch (cancelled: CancellationException) {
                if (progressMsg.startsWith("Đang")) progressMsg = "Đã dừng nghe thử"
                throw cancelled
            } catch (error: Exception) {
                progressMsg = "Không thể nghe thử: ${error.message}"
                DiagnosticLogger.error("MixScreen", "mix_preview_failed", message = error.message, error = error)
            } finally {
                isPreviewing = false
                previewJob = null
            }
        }
    }

    fun getCurrentPlayerMs(): Long =
        if (isPreviewing) previewPositionMs else basePlayer?.currentPosition ?: 0L

    fun startProcessing() {
        if (isProcessing || previewJob != null) return
        val project = runCatching { snapshotProject() }.getOrElse {
            Toast.makeText(context, it.message, Toast.LENGTH_LONG).show()
            return
        }
        basePlayer?.pause()
        isBasePlaying = false
        singleAudioPlayer?.release()
        singleAudioPlayer = null
        playingAudioIndex = -1
        isProcessing = true
        progressMsg = "Đang chuẩn bị ghép..."
        hasOutput = false

        coroutineScope.launch {
            var pendingOutput: File? = null
            try {
                withContext(Dispatchers.IO) {
                    val plan = preparePlan(project)
                    val ext = if (project.video) "mp4" else SettingsManager.getAudioFormatExt(context)
                    val output = FileExportManager.resultFile(context, "mixed", ext)
                    pendingOutput = output
                    val acodec = if (project.video) "-c:a aac" else SettingsManager.getAudioCodecArg(context)
                    val abitrate = if (project.video) "-b:a ${SettingsManager.getAudioBitrateInt(context) / 1000}k"
                    else if (!(acodec.contains("flac") || acodec.contains("pcm"))) SettingsManager.getAudioBitrateArg(context)
                    else ""
                    val vcodec = if (project.video) "-c:v copy -movflags +faststart" else ""
                    val maps = if (project.video) "-map 0:v:0 -map ${MixRenderPlan.quoted("[outa]")}" else "-map ${MixRenderPlan.quoted("[outa]")}"
                    val command = "-y ${plan.inputs} -filter_complex ${MixRenderPlan.quoted(plan.graph)} $maps $vcodec $acodec $abitrate ${MixRenderPlan.quoted(output.absolutePath)}"
                    var succeeded = false
                    mediaEngine.executeFFmpegCommand(command, diagnosticPhase = "mix_media").collect { state ->
                        withContext(Dispatchers.Main) {
                            when (state) {
                                is MediaEngine.ExecutionState.Connecting -> progressMsg = "Khởi tạo..."
                                is MediaEngine.ExecutionState.Progress -> {
                                    val percent = AudioMath.progressPercent(state.timeInMilliseconds, plan.durationMs)
                                    progressMsg = "Đang xử lý: $percent%"
                                }
                                is MediaEngine.ExecutionState.Success -> succeeded = true
                                is MediaEngine.ExecutionState.Error -> error("Ghép thất bại: ${state.failStackTrace}")
                            }
                        }
                    }
                    require(succeeded && output.isFile && output.length() > 0L) { "Không tạo được tệp kết quả" }
                    withContext(Dispatchers.Main) {
                        progressMsg = "Ghép thành công!"
                        hasOutput = true
                        outputPath = output.absolutePath
                        pendingOutput = null
                    }
                }
            } catch (cancelled: CancellationException) {
                pendingOutput?.delete()
                throw cancelled
            } catch (error: Exception) {
                pendingOutput?.delete()
                progressMsg = "Lỗi: ${error.message}"
                DiagnosticLogger.error("MixScreen", "mix_pipeline_failed", message = error.message, error = error)
            } finally {
                isProcessing = false
            }
        }
    }

    ToolScaffold(
        title = "Trộn nhiều luồng",
        onNavigateBack = { navController.popBackStack() },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Button(
                onClick = { isMixModeVideo = !isMixModeVideo },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                )
            ) {
                Text(
                    text = if (isMixModeVideo) "Chế độ Video (Chạm để đổi sang Audio)" else "Chế độ Audio (Chạm để đổi sang Video)",
                    textAlign = TextAlign.Center
                )
            }

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(
                    onClick = { showLiveConsole = true },
                    enabled = !isPreviewing && !isProcessing,
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.primary)
                ) {
                    Text(text = "LIVE MIXER", fontWeight = FontWeight.Bold)
                }
                OutlinedButton(
                    onClick = { showAdvPanDialog = true },
                    modifier = Modifier.weight(1f),
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.secondary)
                ) {
                    Text(text = "PAN NÂNG CAO", fontWeight = FontWeight.Bold)
                }
            }

            OutlinedButton(
                onClick = { navController.navigate(com.aistudio.mediatool.navigation.Route.Trim.path) },
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.outlinedButtonColors(
                    containerColor = MaterialTheme.colorScheme.tertiaryContainer,
                    contentColor = MaterialTheme.colorScheme.onTertiaryContainer
                )
            ) {
                Text("✂️ Công cụ Cắt (Trim) nhạc", textAlign = TextAlign.Center)
            }

            // [1] BASE FILE
            Text(if (isMixModeVideo) "1. VIDEO GỐC" else "1. ÂM THANH GỐC", color = MaterialTheme.colorScheme.error, fontWeight = FontWeight.Bold)
            
            Button(onClick = { 
                if (isMixModeVideo) launcherBase.launch(arrayOf("video/*")) else launcherBase.launch(arrayOf("audio/*")) 
            }, modifier = Modifier.fillMaxWidth()) {
                Text(if (isMixModeVideo) "Chọn Video gốc" else "Chọn Âm thanh gốc")
            }
            RecentMediaQuickButton(
                actionLabelPrefix = "Dùng bài vừa làm làm gốc",
                onSelect = { uri, name ->
                    RecentMediaBuffer.latest.value?.let { isMixModeVideo = it.isVideo }
                    baseUriText = uri.toString()
                    baseName = name
                },
            )
            
            Text("Tệp: $baseName", fontWeight = FontWeight.Bold)
            
            OutlinedTextField(
                value = baseStarts,
                onValueChange = { baseStarts = it },
                label = { Text("Mốc bắt đầu file gốc (ms · 1000 = 1 giây)") },
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { contentDescription = "Mốc bắt đầu file gốc, đơn vị mili-giây, 1000 bằng 1 giây" },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text)
            )
            Button(onClick = { 
                baseStarts = getCurrentPlayerMs().toString()
            }, modifier = Modifier.fillMaxWidth()) {
                Text("Lấy mốc bắt đầu hiện tại")
            }
            
            OutlinedTextField(
                value = baseEnds,
                onValueChange = { baseEnds = it },
                label = { Text("Mốc kết thúc file gốc (ms)") },
                modifier = Modifier
                    .fillMaxWidth()
                    .semantics { contentDescription = "Mốc kết thúc file gốc, đơn vị mili-giây" },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text)
            )
            Button(onClick = { 
                baseEnds = getCurrentPlayerMs().toString()
            }, modifier = Modifier.fillMaxWidth()) {
                Text("Lấy mốc kết thúc hiện tại")
            }
            
            if (isMixModeVideo) {
                AccessibleCheckboxRow(
                    checked = muteBaseVideo,
                    onCheckedChange = { muteBaseVideo = it },
                    text = "Tắt âm thanh gốc của Video"
                )
            }

            AccessibleSliderColumn(
                label = "Âm lượng: ${(baseVolume * 100).toInt()}%",
                contentDesc = "Âm lượng video/nhạc gốc",
                value = baseVolume,
                onValueChange = { baseVolume = it; if (basePlayer != null) basePlayer?.volume = it },
                valueRange = 0f..1.5f
            )
            
            AccessibleSliderColumn(
                label = "Cân bằng kênh (Pan L/R): $basePan",
                contentDesc = "Cân bằng kênh trái phải gốc",
                value = basePan.toFloat(),
                onValueChange = { basePan = it.toInt() },
                valueRange = 0f..100f
            )

            Button(onClick = { toggleBasePlayer() }, enabled = !isPreviewing && !isProcessing, modifier = Modifier.fillMaxWidth()) {
                Text(if (isBasePlaying) "Tạm dừng File Gốc" else "Phát File Gốc")
            }
            
            Divider(modifier = Modifier.padding(vertical = 8.dp))

            // [2] BG AUDIOS
            Text("2. DANH SÁCH NHẠC NỀN", color = Color(0xFF00AA00), fontWeight = FontWeight.Bold)
            
            Button(onClick = { launcherBg.launch(arrayOf("audio/*")) }, modifier = Modifier.fillMaxWidth()) {
                Text("Thêm Nhạc nền (Được chọn nhiều)")
            }
            
            if (bgAudios.isEmpty()) {
                Text("Chưa có bản nhạc nền nào.", color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            
            bgAudios.forEachIndexed { index, audio ->
                Card(modifier = Modifier.fillMaxWidth(), colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)) {
                    Column(modifier = Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("Nhạc ${index + 1}: ${audio.name}", color = Color(0xFF00AA00), modifier = Modifier.weight(1f), fontWeight = FontWeight.Bold)
                            IconButton(onClick = {
                                if (playingAudioIndex == index) {
                                    singleAudioPlayer?.release()
                                    singleAudioPlayer = null
                                    playingAudioIndex = -1
                                } else if (playingAudioIndex > index) {
                                    playingAudioIndex -= 1
                                }
                                bgAudios.removeAt(index)
                            }) {
                                Icon(Icons.Default.Delete, contentDescription = "Xóa", tint = MaterialTheme.colorScheme.error)
                            }
                        }
                        
                        OutlinedTextField(
                            value = audio.starts,
                            onValueChange = { newValue -> bgAudios[index] = audio.copy(starts = newValue) },
                            label = { Text("Mốc bắt đầu nhạc ${index + 1} (ms · 1000 = 1 giây)") },
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics { contentDescription = "Mốc bắt đầu nhạc nền ${index + 1}, đơn vị mili-giây" },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text)
                        )
                        OutlinedTextField(
                            value = audio.ends,
                            onValueChange = { newValue -> bgAudios[index] = audio.copy(ends = newValue) },
                            label = { Text("Mốc kết thúc nhạc ${index + 1} (ms)") },
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics { contentDescription = "Mốc kết thúc nhạc nền ${index + 1}, đơn vị mili-giây" },
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Text)
                        )
                        
                        AccessibleSliderColumn(
                            label = "Âm lượng: ${(audio.volume * 100).toInt()}%",
                            contentDesc = "Âm lượng nhạc nền ${index + 1}",
                            value = audio.volume,
                            onValueChange = { bgAudios[index] = audio.copy(volume = it) },
                            valueRange = 0f..1.5f
                        )
                        
                        AccessibleSliderColumn(
                            label = "Cân bằng kênh: ${audio.pan}",
                            contentDesc = "Cân bằng kênh nhạc nền ${index + 1}",
                            value = audio.pan.toFloat(),
                            onValueChange = { bgAudios[index] = audio.copy(pan = it.toInt()) },
                            valueRange = 0f..100f
                        )
                        Button(
                            enabled = !isPreviewing && !isProcessing,
                            onClick = {
                                if (playingAudioIndex == index) {
                                    singleAudioPlayer?.pause()
                                    singleAudioPlayer?.release()
                                    singleAudioPlayer = null
                                    playingAudioIndex = -1
                                } else {
                                    singleAudioPlayer?.release()
                                    val player = ExoPlayer.Builder(context).build().apply {
                                        setMediaItem(MediaItem.fromUri(audio.uri))
                                        volume = audio.volume
                                        prepare()
                                        playWhenReady = true
                                        addListener(object : androidx.media3.common.Player.Listener {
                                            override fun onPlaybackStateChanged(state: Int) {
                                                if (state == androidx.media3.common.Player.STATE_ENDED) {
                                                    playingAudioIndex = -1
                                                }
                                            }
                                        })
                                    }
                                    singleAudioPlayer = player
                                    playingAudioIndex = index
                                }
                            },
                            modifier = Modifier.fillMaxWidth().padding(top = 4.dp)
                        ) {
                            Text(if (playingAudioIndex == index) "Dừng bài này" else "Nghe thử bài này")
                        }
                    }
                }
            }

            Divider(modifier = Modifier.padding(vertical = 8.dp))

            AccessibleCheckboxRow(
                checked = loopBg,
                onCheckedChange = { loopBg = it },
                text = "Lặp lại nhạc nền"
            )
            AccessibleCheckboxRow(
                checked = autoDuck,
                onCheckedChange = { autoDuck = it },
                text = "Auto-Ducking (Tự động nhỏ nhạc nền khi có tiếng)"
            )

            Text(text = progressMsg, modifier = Modifier.fillMaxWidth().semantics { liveRegion = LiveRegionMode.Polite }, textAlign = TextAlign.Center, fontWeight = FontWeight.Bold)
            if (isProcessing) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            OutlinedTextField(
                value = previewStartText,
                onValueChange = { previewStartText = it },
                enabled = !isPreviewing && !isProcessing,
                label = { Text("Mốc nghe thử (ms)") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                modifier = Modifier.fillMaxWidth(),
            )
            if (isPreviewing) Text("Vị trí nghe thử: $previewPositionMs ms")
            Text("Nghe thử đồng bộ từ cùng bộ lọc xuất tệp. Thay đổi cấu hình sẽ dừng bản nghe thử cũ.",
                style = MaterialTheme.typography.bodySmall)
            Button(
                onClick = { togglePreviewMix() },
                enabled = !isProcessing,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.tertiary)
            ) {
                Text(if (isPreviewing) "⏹ DỪNG NGHE THỬ" else "▶ NGHE THỬ ĐỒNG BỘ (Tất cả)")
            }

            Button(
                onClick = { startProcessing() },
                enabled = !isProcessing && !isPreviewing,
                modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.errorContainer, contentColor = MaterialTheme.colorScheme.onErrorContainer)
            ) {
                Text("BẮT ĐẦU GHÉP NHẠC", fontWeight = FontWeight.Bold, fontSize = 16.sp)
            }
            
            if (hasOutput) {
                Card(
                    modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.secondaryContainer)
                ) {
                    Column(modifier = Modifier.padding(16.dp)) {
                        ResultFileActions(file = File(outputPath))
                        OutlinedButton(onClick = { navController.navigate(Route.AudioAnalyzer.forSources(Uri.fromFile(File(outputPath)))) },
                            modifier = Modifier.fillMaxWidth()) { Text("Phân tích bản mix") }
                        Spacer(modifier = Modifier.height(16.dp))
                        Text(if (isMixModeVideo) "▶ Xem video hoặc Nghe file kết quả:" else "▶ Nghe file kết quả:", fontWeight = FontWeight.Bold, modifier = Modifier.padding(bottom = 8.dp))
                        com.aistudio.mediatool.ui.components.VideoPlayer(uri = Uri.fromFile(File(outputPath)))
                    }
                }
            }
            
            OutlinedButton(onClick = { 
                baseUriText = null; baseName = "Chưa chọn"; bgAudios.clear(); hasOutput = false
                basePlayer?.release()
                basePlayer = null
                isBasePlaying = false
            }, modifier = Modifier.fillMaxWidth()) {
                Text("Xóa cấu hình")
            }
            
            
            if (showAdvPanDialog) {
                AdvancedPanDialog(
                    bgAudios = bgAudios,
                    basePansStr = basePansStr,
                    onDismissRequest = { showAdvPanDialog = false },
                    onApply = { enabled, basePans, updatedBgs ->
                        advPanEnabled = enabled
                        basePansStr = basePans
                        bgAudios.clear()
                        bgAudios.addAll(updatedBgs)
                        showAdvPanDialog = false
                    },
                    advPanEnabled = advPanEnabled
                )
            }
        }
    }
}

@Composable
fun AdvancedPanDialog(
    bgAudios: List<BgAudioItem>,
    basePansStr: String,
    onDismissRequest: () -> Unit,
    onApply: (advPanEnabled: Boolean, basePans: String, updateBgs: List<BgAudioItem>) -> Unit,
    advPanEnabled: Boolean
) {
    var enabled by remember { mutableStateOf(advPanEnabled) }
    var localBasePans by remember { mutableStateOf(basePansStr) }
    val localBgPans = remember { mutableStateListOf<String>().apply { addAll(bgAudios.map { it.pansStr }) } }

    AlertDialog(
        onDismissRequest = onDismissRequest,
        confirmButton = {
            Button(onClick = {
                val updatedBgs = bgAudios.mapIndexed { i, bg -> bg.copy(pansStr = localBgPans[i]) }
                onApply(enabled, localBasePans, updatedBgs)
            }) {
                Text("LƯU & THOÁT")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismissRequest) { Text("Hủy") }
        },
        title = { Text("Pan (Trái/Phải) Nâng Cao") },
        text = {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .verticalScroll(rememberScrollState())
            ) {
                AccessibleCheckboxRow(
                    checked = enabled,
                    onCheckedChange = { enabled = it },
                    text = "Cân bằng kênh theo đoạn"
                )
                
                Text("ĐOẠN GỐC", color = MaterialTheme.colorScheme.error, modifier = Modifier.padding(top = 8.dp, bottom = 4.dp))
                OutlinedTextField(
                    value = localBasePans,
                    onValueChange = { localBasePans = it },
                    label = { Text("Cân bằng kênh gốc") },
                    modifier = Modifier.fillMaxWidth()
                )
                
                bgAudios.forEachIndexed { index, audio ->
                    Text("NHẠC NỀN ${index + 1}", color = MaterialTheme.colorScheme.primary, modifier = Modifier.padding(top = 8.dp, bottom = 4.dp))
                    OutlinedTextField(
                        value = localBgPans[index],
                        onValueChange = { localBgPans[index] = it },
                        label = { Text("Cân bằng kênh nhạc nền ${index+1}") },
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        }
    )
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LiveConsoleDialog(
    context: Context,
    baseUri: Uri?,
    baseName: String,
    bgAudios: List<BgAudioItem>,
    muteBaseVideo: Boolean,
    baseVolume: Float,
    basePan: Int,
    onDismissRequest: () -> Unit,
    onApply: (baseStart: String, baseEnd: String, bgStarts: List<String>, bgEnds: List<String>) -> Unit
) {
    var isRecording by remember { mutableStateOf(false) }
    var basePlaying by remember { mutableStateOf(false) }
    val bgPlaying = remember { mutableStateListOf<Boolean>().apply { 
        repeat(bgAudios.size) { add(false) } 
    } }
    
    var startTime by remember { mutableStateOf(0L) }
    var currentTime by remember { mutableStateOf(0L) }
    
    val baseStartsList = remember { mutableStateListOf<Long>() }
    val baseEndsList = remember { mutableStateListOf<Long>() }
    val bgStartsList = remember { mutableStateListOf<MutableList<Long>>().apply { 
        repeat(bgAudios.size) { add(mutableListOf()) } 
    } }
    val bgEndsList = remember { mutableStateListOf<MutableList<Long>>().apply { 
        repeat(bgAudios.size) { add(mutableListOf()) } 
    } }
    
    val basePlayerRef = remember { mutableStateOf<ExoPlayer?>(null) }
    val bgPlayersRef = remember { mutableStateListOf<ExoPlayer>() }
    
    LaunchedEffect(isRecording) {
        while(isRecording) {
            currentTime = System.currentTimeMillis() - startTime
            delay(50)
        }
    }
    
    DisposableEffect(Unit) {
        onDispose {
            basePlayerRef.value?.release()
            bgPlayersRef.forEach { it.release() }
        }
    }
    
    androidx.compose.ui.window.Dialog(
        onDismissRequest = onDismissRequest,
        properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = Color(0xFF1A1A1D)) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(16.dp)
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                    Text("TRẠM TRỘN DJ (DJ MIXER)", fontSize = 20.sp, color = Color(0xFFFF8800), fontWeight = FontWeight.Bold)
                    
                    val minutes = (currentTime / 1000) / 60
                    val seconds = (currentTime / 1000) % 60
                    val millis = currentTime % 1000
                    Text(
                        text = String.format("%02d:%02d.%03d", minutes, seconds, millis),
                        fontSize = 36.sp,
                        color = Color.White,
                        fontWeight = FontWeight.Bold,
                    )
                }
                
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(16.dp)
                ) {
                    MixerChannelStrip(
                        name = "Tệp gốc: $baseName",
                        isPlaying = basePlaying,
                        onTogglePlay = {
                            if (isRecording) {
                                if (basePlaying) {
                                    basePlayerRef.value?.pause()
                                    baseEndsList.add(currentTime)
                                    basePlaying = false
                                } else {
                                    basePlayerRef.value?.play()
                                    baseStartsList.add(currentTime)
                                    basePlaying = true
                                }
                            } else {
                                Toast.makeText(context, "Hãy bấm BẮT ĐẦU GHI ở dưới trước!", Toast.LENGTH_SHORT).show()
                            }
                        },
                        isRecording = isRecording,
                        isMuted = muteBaseVideo
                    )
                    
                    bgAudios.forEachIndexed { i, bg ->
                        MixerChannelStrip(
                            name = "Nhạc nền ${i+1}: ${bg.name}",
                            isPlaying = bgPlaying[i],
                            onTogglePlay = {
                                if (isRecording) {
                                    if (bgPlaying[i]) {
                                        bgPlayersRef[i].pause()
                                        bgEndsList[i].add(currentTime)
                                        bgPlaying[i] = false
                                    } else {
                                        bgPlayersRef[i].play()
                                        bgStartsList[i].add(currentTime)
                                        bgPlaying[i] = true
                                    }
                                } else {
                                    Toast.makeText(context, "Hãy bấm BẮT ĐẦU GHI ở dưới trước!", Toast.LENGTH_SHORT).show()
                                }
                            },
                            isRecording = isRecording,
                            isMuted = false
                        )
                    }
                }
                
                Column(modifier = Modifier.fillMaxWidth().padding(top = 16.dp)) {
                    Button(
                        onClick = {
                            if (!isRecording) {
                                if (baseUri == null) {
                                    Toast.makeText(context, "Chưa chọn file gốc", Toast.LENGTH_SHORT).show()
                                    return@Button
                                }
                                
                                basePlayerRef.value?.release()
                                bgPlayersRef.forEach { it.release() }
                                bgPlayersRef.clear()
                                
                                val bPlayer = ExoPlayer.Builder(context).build().apply {
                                    setMediaItem(MediaItem.fromUri(baseUri))
                                    volume = if (muteBaseVideo) 0f else baseVolume
                                    prepare()
                                    playWhenReady = true
                                }
                                basePlayerRef.value = bPlayer
                                
                                bgAudios.forEachIndexed { index, aud ->
                                    val bgP = ExoPlayer.Builder(context).build().apply {
                                        setMediaItem(MediaItem.fromUri(aud.uri))
                                        volume = aud.volume
                                        prepare()
                                        playWhenReady = false
                                    }
                                    bgPlayersRef.add(bgP)
                                }
                                
                                baseStartsList.clear()
                                baseEndsList.clear()
                                bgStartsList.clear()
                                bgEndsList.clear()
                                repeat(bgAudios.size) { 
                                    bgStartsList.add(mutableListOf())
                                    bgEndsList.add(mutableListOf())
                                }
                                
                                basePlaying = true
                                baseStartsList.add(0L)
                                for (i in bgPlaying.indices) bgPlaying[i] = false
                                
                                startTime = System.currentTimeMillis()
                                isRecording = true
                            }
                        },
                        modifier = Modifier.fillMaxWidth().height(56.dp),
                        colors = ButtonDefaults.buttonColors(containerColor = MaterialTheme.colorScheme.error)
                    ) {
                        Text(if (isRecording) "ĐANG GHI..." else "BẮT ĐẦU GHI (REC)", fontWeight = FontWeight.Bold, fontSize = 18.sp)
                    }
                    
                    Button(
                        onClick = {
                            val bStart = baseStartsList.joinToString(", ")
                            val bEnd = baseEndsList.joinToString(", ")
                            val bgS = bgStartsList.map { it.joinToString(", ") }
                            val bgE = bgEndsList.map { it.joinToString(", ") }
                            
                            if (isRecording) {
                                if (basePlaying) {
                                    baseEndsList.add(currentTime)
                                }
                                bgPlaying.forEachIndexed { i, playing ->
                                    if (playing) bgEndsList[i].add(currentTime)
                                }
                                isRecording = false
                                basePlayerRef.value?.release()
                                basePlayerRef.value = null
                                bgPlayersRef.forEach { it.release() }
                                bgPlayersRef.clear()
                                
                                val finalBEnd = baseEndsList.joinToString(", ")
                                val finalBgE = bgEndsList.map { it.joinToString(", ") }
                                
                                onApply(bStart, finalBEnd, bgS, finalBgE)
                            } else {
                                onApply(bStart, bEnd, bgS, bgE)
                            }
                        },
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp)
                    ) {
                        Text("KẾT THÚC & ÁP DỤNG", fontWeight = FontWeight.Bold)
                    }
                    
                    OutlinedButton(
                        onClick = onDismissRequest,
                        modifier = Modifier.fillMaxWidth().padding(top = 8.dp),
                        colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White)
                    ) {
                        Text("HỦY & ĐÓNG")
                    }
                }
            }
        }
    }
}

@Composable
fun MixerChannelStrip(
    name: String,
    isPlaying: Boolean,
    onTogglePlay: () -> Unit,
    isRecording: Boolean,
    isMuted: Boolean
) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(containerColor = Color(0xFF2A2A2E))
    ) {
        Column(modifier = Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    name, 
                    fontWeight = FontWeight.Bold, 
                    color = Color.White,
                    modifier = Modifier.weight(1f)
                )
                Button(
                    onClick = onTogglePlay,
                    enabled = isRecording,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = if (isPlaying) Color(0xFF00C853) else Color.DarkGray
                    ),
                    modifier = Modifier.semantics {
                        contentDescription = "Nút phát kênh $name"
                        stateDescription = if (isPlaying) "Đang phát" else "Đang dừng"
                    }
                ) {
                    Text(if (isPlaying) "TẠM DỪNG" else "PHÁT CUE", color = Color.White, fontWeight = FontWeight.Bold)
                }
            }
            
            if (isMuted) {
                Text("Kênh đang tắt tiếng.", color = MaterialTheme.colorScheme.error, fontSize = 12.sp, modifier = Modifier.padding(top = 8.dp))
            }
        }
    }
}

// Kiểm tra mốc trên timeline bằng parser thuần đã có unit test.
fun parseSegmentsStrict(startsStr: String, endsStr: String): Pair<List<Pair<Double, Double>>?, String?> {
    val result = TimelineSegments.parse(startsStr, endsStr)
    val segments = result.segments?.map { segment ->
        segment.startMs / 1000.0 to (segment.endMs?.div(1000.0) ?: -1.0)
    }
    return segments to result.error
}
