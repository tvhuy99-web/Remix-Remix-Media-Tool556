package com.aistudio.mediatool.ui.screens

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.annotation.OptIn
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ExpandLess
import androidx.compose.material.icons.filled.ExpandMore
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.media3.common.MediaItem
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import com.aistudio.mediatool.core.DocumentUtils
import com.aistudio.mediatool.core.GetContentWithMimeTypes
import com.aistudio.mediatool.core.media.MediaEngine
import com.aistudio.mediatool.core.spatial.AcousticRoomPreset
import com.aistudio.mediatool.core.spatial.BundledBrirPreset
import com.aistudio.mediatool.core.spatial.HoaOrder
import com.aistudio.mediatool.core.spatial.SoundstageConfig
import com.aistudio.mediatool.core.spatial.SoundstageExporter
import com.aistudio.mediatool.core.spatial.SoundstagePreferences
import com.aistudio.mediatool.core.spatial.SpatialAudioProcessor
import com.aistudio.mediatool.ui.components.AccessibleSliderColumn
import com.aistudio.mediatool.ui.components.AccessibleSwitchRow
import com.aistudio.mediatool.ui.components.CompactDropdown
import com.aistudio.mediatool.ui.components.MediaInputCard
import com.aistudio.mediatool.ui.components.ResultFileActions
import com.aistudio.mediatool.ui.components.StickyProcessBar
import com.aistudio.mediatool.ui.components.ToolScaffold
import com.aistudio.mediatool.ui.components.ToolSectionCard
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(UnstableApi::class)
@Composable
fun SpatialSoundstageScreen(onNavigateBack: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val mediaEngine = remember { MediaEngine(context) }
    val exporter = remember { SoundstageExporter(context, mediaEngine) }

    var config by remember { mutableStateOf(SoundstagePreferences.load(context)) }
    val spatialProcessor = remember { SpatialAudioProcessor(context, config) }

    var sourceUriText by rememberSaveable { mutableStateOf<String?>(null) }
    var sourceName by rememberSaveable { mutableStateOf<String?>(null) }
    var sourceHasVideo by rememberSaveable { mutableStateOf(false) }
    var exportedPath by rememberSaveable { mutableStateOf<String?>(null) }
    val exportedFile = exportedPath?.let(::File)?.takeIf { it.isFile && it.length() > 0L }

    var isPlaying by remember { mutableStateOf(false) }
    var positionMs by remember { mutableLongStateOf(0L) }
    var durationMs by remember { mutableLongStateOf(0L) }
    var showAdvanced by rememberSaveable { mutableStateOf(false) }

    var isExporting by remember { mutableStateOf(false) }
    var exportProgress by remember { mutableFloatStateOf(0f) }
    var exportJob by remember { mutableStateOf<Job?>(null) }

    val sourceUri = sourceUriText?.let(Uri::parse)

    fun updateConfig(next: SoundstageConfig) {
        val normalized = next.normalized()
        config = normalized
        spatialProcessor.updateConfig(normalized)
        SoundstagePreferences.save(context, normalized)
    }

    val player = remember {
        val renderersFactory = object : DefaultRenderersFactory(context) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink = DefaultAudioSink.Builder(context)
                .setEnableFloatOutput(true)
                .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                .setAudioProcessors(arrayOf(spatialProcessor))
                .build()
        }
        ExoPlayer.Builder(context, renderersFactory).build().apply {
            addListener(object : Player.Listener {
                override fun onIsPlayingChanged(playing: Boolean) {
                    isPlaying = playing
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY) {
                        durationMs = duration.coerceAtLeast(0L)
                    } else if (playbackState == Player.STATE_ENDED) {
                        isPlaying = false
                        seekTo(0L)
                        pause()
                    }
                }
            })
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            exportJob?.cancel()
            exporter.cancel()
            player.release()
        }
    }

    LaunchedEffect(sourceUriText) {
        val uri = sourceUri ?: return@LaunchedEffect
        player.setMediaItem(MediaItem.fromUri(uri))
        player.prepare()
        positionMs = 0L
        durationMs = 0L
        sourceHasVideo = withContext(Dispatchers.IO) {
            runCatching {
                val retriever = MediaMetadataRetriever()
                try {
                    retriever.setDataSource(context, uri)
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO)
                        .equals("yes", ignoreCase = true)
                } finally {
                    retriever.release()
                }
            }.getOrDefault(false)
        }
    }

    LaunchedEffect(isPlaying) {
        while (isPlaying) {
            positionMs = player.currentPosition.coerceAtLeast(0L)
            durationMs = player.duration.coerceAtLeast(0L)
            delay(200L)
        }
    }

    val mediaPicker = rememberLauncherForActivityResult(GetContentWithMimeTypes()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        DocumentUtils.persistReadPermission(context, uri)
        sourceUriText = uri.toString()
        sourceName = DocumentUtils.displayName(context, uri)
        exportedPath = null
    }

    val brirPicker = rememberLauncherForActivityResult(GetContentWithMimeTypes()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch(Dispatchers.IO) {
            runCatching {
                val dir = File(context.filesDir, "brir_custom").apply { mkdirs() }
                val target = File(dir, "custom_${System.currentTimeMillis()}.wav")
                context.contentResolver.openInputStream(uri).use { input ->
                    requireNotNull(input) { "Không thể mở tệp BRIR" }
                    target.outputStream().use(input::copyTo)
                }
                require(target.length() >= 44L) { "Tệp BRIR không hợp lệ" }
                withContext(Dispatchers.Main) {
                    config.customBrirPath?.let(::File)?.delete()
                    updateConfig(
                        config.copy(
                            brirPreset = BundledBrirPreset.CUSTOM,
                            customBrirPath = target.absolutePath,
                        ),
                    )
                }
            }.onFailure { err ->
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, err.message ?: "Tệp BRIR không hợp lệ", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    val sofaPicker = rememberLauncherForActivityResult(GetContentWithMimeTypes()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch(Dispatchers.IO) {
            runCatching {
                val dir = File(context.filesDir, "hrtf").apply { mkdirs() }
                val target = File(dir, "soundstage_${System.currentTimeMillis()}.sofa")
                context.contentResolver.openInputStream(uri).use { input ->
                    requireNotNull(input) { "Không thể mở tệp SOFA" }
                    target.outputStream().use(input::copyTo)
                }
                require(target.length() > 0L) { "Tệp SOFA rỗng" }
                withContext(Dispatchers.Main) {
                    config.customSofaPath?.let(::File)?.delete()
                    updateConfig(config.copy(customSofaPath = target.absolutePath))
                }
            }.onFailure { err ->
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, err.message ?: "Tệp SOFA không hợp lệ", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    fun startExport() {
        val uri = sourceUri ?: return
        if (isExporting) return
        player.pause()
        exportedPath = null
        isExporting = true
        exportProgress = 0f
        exportJob = scope.launch {
            try {
                exporter.export(uri, config, sourceHasVideo).collect { state ->
                    when (state) {
                        is SoundstageExporter.ExportState.Progress -> {
                            exportProgress = state.fraction.coerceIn(0f, 1f)
                        }
                        is SoundstageExporter.ExportState.Success -> {
                            exportedPath = state.outputFile.absolutePath
                            exportProgress = 1f
                            isExporting = false
                        }
                    }
                }
            } catch (_: CancellationException) {
                isExporting = false
                exportProgress = 0f
            } catch (error: Exception) {
                isExporting = false
                exportProgress = 0f
                Toast.makeText(
                    context,
                    error.message ?: "Không thể xuất tệp",
                    Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    ToolScaffold(
        title = "Không gian 3D",
        onNavigateBack = onNavigateBack,
        bottomBar = {
            StickyProcessBar(
                label = "Xuất tệp",
                enabled = sourceUri != null,
                processing = isExporting,
                progress = exportProgress,
                phase = "Đang xuất",
                onClick = ::startExport,
                onCancel = {
                    exporter.cancel()
                    exportJob?.cancel()
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 1. Nguồn & Nghe trực tiếp
            MediaInputCard(
                fileName = sourceName,
                onChoose = { mediaPicker.launch(arrayOf("audio/*", "video/*")) },
            )

            if (sourceUri != null) {
                ToolSectionCard(title = "Nghe trực tiếp") {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            IconButton(
                                onClick = {
                                    if (player.isPlaying) player.pause() else player.play()
                                },
                            ) {
                                Icon(
                                    imageVector = if (isPlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                                    contentDescription = if (isPlaying) "Tạm dừng" else "Phát",
                                )
                            }
                            Text(
                                text = "${formatTimeMs(positionMs)} / ${formatTimeMs(durationMs)}",
                                style = MaterialTheme.typography.bodyMedium,
                            )
                        }
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text("3D", fontWeight = FontWeight.SemiBold)
                            Switch(
                                checked = config.enabled,
                                onCheckedChange = { updateConfig(config.copy(enabled = it)) },
                                modifier = Modifier.semantics {
                                    contentDescription = "Bật hoặc tắt Không gian 3D"
                                },
                            )
                        }
                    }
                    Slider(
                        value = if (durationMs > 0L) positionMs.toFloat() else 0f,
                        onValueChange = { target ->
                            positionMs = target.toLong()
                            player.seekTo(positionMs)
                        },
                        valueRange = 0f..(durationMs.coerceAtLeast(1L).toFloat()),
                        modifier = Modifier.fillMaxWidth().semantics {
                            contentDescription = "Vị trí phát"
                        },
                    )
                }
            }

            // 2. Sân khấu
            ToolSectionCard(title = "Sân khấu") {
                AccessibleSliderColumn(
                    label = "Độ rộng: ${config.widthPercent.roundToInt()}%",
                    value = config.widthPercent,
                    onValueChange = { updateConfig(config.copy(widthPercent = it)) },
                    valueRange = 0f..150f,
                )
                AccessibleSliderColumn(
                    label = "Chiều cao: ${formatSignedDeg(config.elevationDeg)}",
                    value = config.elevationDeg,
                    onValueChange = { updateConfig(config.copy(elevationDeg = it)) },
                    valueRange = -45f..45f,
                )
                AccessibleSliderColumn(
                    label = "Trái / Phải: ${formatSignedDeg(config.azimuthDeg)}",
                    value = config.azimuthDeg,
                    onValueChange = { updateConfig(config.copy(azimuthDeg = it)) },
                    valueRange = -90f..90f,
                )
                AccessibleSliderColumn(
                    label = "Khoảng cách: ${String.format(Locale.US, "%.1f", config.distanceM)} m",
                    value = config.distanceM,
                    onValueChange = { updateConfig(config.copy(distanceM = it)) },
                    valueRange = 0.8f..5.0f,
                )
            }

            // 3. Phòng nghe
            ToolSectionCard(title = "Phòng nghe") {
                CompactDropdown(
                    label = "Không gian",
                    values = AcousticRoomPreset.entries.map { it.label },
                    selectedIndex = config.roomPreset.ordinal,
                    onSelected = { idx ->
                        updateConfig(config.copy(roomPreset = AcousticRoomPreset.entries[idx]))
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (config.roomPreset != AcousticRoomPreset.OFF) {
                    AccessibleSliderColumn(
                        label = "Độ vang: ${(config.roomWet * 100f).roundToInt()}%",
                        value = config.roomWet,
                        onValueChange = { updateConfig(config.copy(roomWet = it)) },
                        valueRange = 0f..1f,
                    )
                }
                AccessibleSwitchRow(
                    checked = config.preserveBass,
                    onCheckedChange = { updateConfig(config.copy(preserveBass = it)) },
                    text = "Giữ Bass gốc",
                )
            }

            // 4. Nâng cao (thu gọn mặc định)
            ToolSectionCard(title = "") {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { showAdvanced = !showAdvanced }
                        .padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Nâng cao",
                        style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold,
                    )
                    Icon(
                        imageVector = if (showAdvanced) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = if (showAdvanced) "Thu gọn Nâng cao" else "Mở Nâng cao",
                    )
                }
                if (showAdvanced) {
                    CompactDropdown(
                        label = "BRIR phòng thật",
                        values = BundledBrirPreset.entries.map { it.label },
                        selectedIndex = config.brirPreset.ordinal,
                        onSelected = { idx ->
                            val selected = BundledBrirPreset.entries[idx]
                            updateConfig(config.copy(brirPreset = selected))
                            if (selected == BundledBrirPreset.CUSTOM && config.customBrirPath == null) {
                                brirPicker.launch(arrayOf("audio/*", "*/*"))
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (config.brirPreset == BundledBrirPreset.CUSTOM) {
                        OutlinedButton(
                            onClick = { brirPicker.launch(arrayOf("audio/*", "*/*")) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(if (config.customBrirPath == null) "Chọn tệp BRIR (.wav/.irs)" else "Đổi tệp BRIR (.wav/.irs)")
                        }
                    }
                    CompactDropdown(
                        label = "Độ chính xác phòng",
                        values = HoaOrder.entries.map { it.label },
                        selectedIndex = HoaOrder.entries.indexOf(config.hoaOrder).coerceAtLeast(0),
                        onSelected = { idx ->
                            updateConfig(config.copy(hoaOrder = HoaOrder.entries[idx]))
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(
                            onClick = { sofaPicker.launch(arrayOf("*/*")) },
                            modifier = Modifier.weight(1f),
                        ) {
                            Text(if (config.customSofaPath == null) "Chọn HRTF (.sofa)" else "Đổi HRTF (.sofa)")
                        }
                        if (config.customSofaPath != null) {
                            TextButton(
                                onClick = {
                                    config.customSofaPath?.let(::File)?.delete()
                                    updateConfig(config.copy(customSofaPath = null))
                                },
                            ) {
                                Text("Mặc định")
                            }
                        }
                    }
                    OutlinedButton(
                        onClick = {
                            val keepSofa = config.customSofaPath
                            val keepBrir = config.customBrirPath
                            updateConfig(SoundstageConfig(customSofaPath = keepSofa, customBrirPath = keepBrir))
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Đặt lại mặc định")
                    }
                }
            }

            if (exportedFile != null) {
                ToolSectionCard(title = "Kết quả") {
                    ResultFileActions(file = exportedFile)
                }
            }
        }
    }
}

private fun formatSignedDeg(deg: Float): String {
    val rounded = deg.roundToInt()
    return when {
        rounded > 0 -> "+${rounded}°"
        else -> "${rounded}°"
    }
}

private fun formatTimeMs(ms: Long): String {
    val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return String.format(Locale.US, "%02d:%02d", minutes, seconds)
}
