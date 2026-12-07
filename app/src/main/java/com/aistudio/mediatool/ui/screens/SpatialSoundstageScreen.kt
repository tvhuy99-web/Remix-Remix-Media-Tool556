package com.aistudio.mediatool.ui.screens

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.annotation.OptIn as AndroidxOptIn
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
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.combinedClickable
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.TextButton
import com.aistudio.mediatool.core.spatial.SavedSoundstagePreset
import com.aistudio.mediatool.core.spatial.SoundstagePresetStore
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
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
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import com.aistudio.mediatool.core.RecentMediaBuffer
import com.aistudio.mediatool.navigation.Route
import com.aistudio.mediatool.core.DocumentUtils
import com.aistudio.mediatool.core.GetContentWithMimeTypes
import com.aistudio.mediatool.core.media.MediaEngine
import com.aistudio.mediatool.core.media.MediaProcessingForegroundController
import com.aistudio.mediatool.core.ml.ModelDownloader
import com.aistudio.mediatool.core.ml.SeparationState
import com.aistudio.mediatool.core.ml.StemEngineRouter
import com.aistudio.mediatool.core.ml.StemModelRegistry
import com.aistudio.mediatool.core.ml.StemService
import com.aistudio.mediatool.core.spatial.AcousticRoomPreset
import com.aistudio.mediatool.core.spatial.BrirRoomStore
import com.aistudio.mediatool.core.spatial.BundledBrirPreset
import com.aistudio.mediatool.core.spatial.SavedBrirRoom
import com.aistudio.mediatool.core.spatial.HeadTrackingController
import com.aistudio.mediatool.core.spatial.HeadphoneEqParser
import com.aistudio.mediatool.core.spatial.HeadphoneEqPreset
import com.aistudio.mediatool.core.spatial.HrtfLibrary
import com.aistudio.mediatool.core.spatial.HrtfProfileStore
import com.aistudio.mediatool.core.spatial.HrtfSelection
import com.aistudio.mediatool.core.spatial.MultiLayerAudioPlayer
import com.aistudio.mediatool.core.spatial.SoundstageConfig
import com.aistudio.mediatool.core.spatial.SoundstageExportFormat
import com.aistudio.mediatool.core.spatial.SoundstageExporter
import com.aistudio.mediatool.core.spatial.SoundstageLayer
import com.aistudio.mediatool.core.spatial.SoundstageMode
import com.aistudio.mediatool.core.spatial.environment.SavedEnvironmentPreset
import com.aistudio.mediatool.core.spatial.SoundstagePreferences
import com.aistudio.mediatool.core.spatial.SoundstageSpeakerSlot
import com.aistudio.mediatool.core.spatial.SpeakerPositionPreset
import com.aistudio.mediatool.core.spatial.SpatialAuxEffect
import com.aistudio.mediatool.core.spatial.SpatialAudioProcessor
import com.aistudio.mediatool.core.spatial.SoundstageMotionMode
import com.aistudio.mediatool.ui.components.AccessibleValueSlider
import com.aistudio.mediatool.ui.components.AccessibleSwitchRow
import com.aistudio.mediatool.ui.components.CompactDropdown
import com.aistudio.mediatool.ui.components.MediaInputCard
import com.aistudio.mediatool.ui.components.RecentMediaQuickButton
import com.aistudio.mediatool.ui.components.ResultFileActions
import com.aistudio.mediatool.ui.components.StickyProcessBar
import com.aistudio.mediatool.ui.components.ToolScaffold
import com.aistudio.mediatool.ui.components.ToolSectionCard
import java.io.File
import java.util.Locale
import java.util.UUID
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@AndroidxOptIn(UnstableApi::class)
@kotlin.OptIn(ExperimentalFoundationApi::class)
@Composable
fun SpatialSoundstageScreen(
    onNavigateBack: () -> Unit,
    vm: SpatialSoundstageViewModel = viewModel(),
    onAnalyze: ((Uri) -> Unit)? = null,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val mediaEngine = vm.mediaEngine
    val exporter = vm.exporter
    val multiPlayer = vm.multiPlayer
    val headTracker = vm.headTracker
    val player = vm.player

    val config by vm.config.collectAsStateWithLifecycle()
    val multiPlaying by multiPlayer.isPlaying.collectAsStateWithLifecycle()
    val singleHrtfStatus by vm.spatialProcessor.hrtfStatus.collectAsStateWithLifecycle()
    val sourceChannelMask by vm.spatialProcessor.sourceChannelMask.collectAsStateWithLifecycle()
    val multiHrtfStatus by multiPlayer.hrtfStatus.collectAsStateWithLifecycle()
    val multiDurMs by multiPlayer.durationMs.collectAsStateWithLifecycle()
    val exoPlaying by vm.exoPlaying.collectAsStateWithLifecycle()
    val exoDurMs by vm.exoDurMs.collectAsStateWithLifecycle()
    val presets by vm.presets.collectAsStateWithLifecycle()
    val brirRooms by vm.brirRooms.collectAsStateWithLifecycle()
    val latestStemServiceState by StemService.separationState.collectAsStateWithLifecycle()

    val loadedLayers by vm.loadedLayers.collectAsStateWithLifecycle()
    val stemQuality by multiPlayer.stemQuality.collectAsStateWithLifecycle()
    val loadedStemSource by vm.loadedStemSource.collectAsStateWithLifecycle()
    val selectedLayer by vm.selectedLayer.collectAsStateWithLifecycle()
    val speakerSlots by vm.speakerSlots.collectAsStateWithLifecycle()
    val selectedSpeakerIndex by vm.selectedSpeakerIndex.collectAsStateWithLifecycle()
    val isLoadingSpeakers by vm.isLoadingSpeakers.collectAsStateWithLifecycle()
    val isSeparating by vm.isSeparating.collectAsStateWithLifecycle()
    val separationProgress by vm.separationProgress.collectAsStateWithLifecycle()
    val isExporting by vm.isExporting.collectAsStateWithLifecycle()
    val exportProgress by vm.exportProgress.collectAsStateWithLifecycle()

    var sourceUriText by rememberSaveable { mutableStateOf<String?>(null) }
    var sourceName by rememberSaveable { mutableStateOf<String?>(null) }
    var sourceHasVideo by rememberSaveable { mutableStateOf(false) }
    var exportedPath by rememberSaveable { mutableStateOf<String?>(null) }
    val exportedFile = remember(exportedPath) {
        exportedPath?.let(::File)?.takeIf { it.isFile && it.length() > 0L }
    }

    var showAdvanced by rememberSaveable { mutableStateOf(false) }
    var selectedPresetId by rememberSaveable { mutableStateOf<String?>(null) }
    var showPresetPickerDialog by remember { mutableStateOf(false) }
    var showAddPresetDialog by remember { mutableStateOf(false) }
    var newPresetNameInput by remember { mutableStateOf("") }
    var actionTargetPreset by remember { mutableStateOf<SavedSoundstagePreset?>(null) }
    var confirmDeletePreset by remember { mutableStateOf<SavedSoundstagePreset?>(null) }
    var renameTargetPreset by remember { mutableStateOf<SavedSoundstagePreset?>(null) }
    var renamePresetInput by remember { mutableStateOf("") }
    var pendingExportPreset by remember { mutableStateOf<SavedSoundstagePreset?>(null) }

    var showBrirPickerDialog by remember { mutableStateOf(false) }
    var showAddBrirDialog by remember { mutableStateOf(false) }
    var newBrirNameInput by remember { mutableStateOf("") }
    var pendingAddBrirTempFile by remember { mutableStateOf<File?>(null) }
    var pendingAddBrirExt by remember { mutableStateOf("wav") }
    var actionTargetBrir by remember { mutableStateOf<SavedBrirRoom?>(null) }
    var confirmDeleteBrir by remember { mutableStateOf<SavedBrirRoom?>(null) }
    var renameTargetBrir by remember { mutableStateOf<SavedBrirRoom?>(null) }
    var renameBrirInput by remember { mutableStateOf("") }
    var pendingExportBrir by remember { mutableStateOf<SavedBrirRoom?>(null) }
    var speakerPickerReplaceIndex by remember { mutableStateOf<Int?>(null) }

    val sourceUri = sourceUriText?.let(Uri::parse)
    val isMultiMode = config.mode == SoundstageMode.MULTI_LAYER
    val isSpeakerRoomMode = config.mode == SoundstageMode.MULTI_SPEAKER
    val isMultiReady = isMultiMode && loadedLayers.isNotEmpty() && !isSeparating && !isLoadingSpeakers
    val isSpeakerReady = isSpeakerRoomMode && speakerSlots.isNotEmpty() && !isLoadingSpeakers && !isSeparating
    val useMultiPlayer = isMultiReady || isSpeakerReady
    val isBrirActive = config.mode == SoundstageMode.BRIR_ROOM
    val discreteSurround = config.mode == SoundstageMode.FULL_MIX && sourceUri != null && sourceChannelMask != 0
    val isEnvironmentMode = config.mode == SoundstageMode.ENVIRONMENT_3D
    var activeEnvironmentPreset by remember { mutableStateOf<SavedEnvironmentPreset?>(null) }

    fun updateConfig(next: SoundstageConfig, preservePreset: Boolean = false) {
        if (!preservePreset) {
            selectedPresetId = null
        }
        vm.updateConfig(next)
    }

    LaunchedEffect(vm) {
        vm.toastMessages.collect { msg ->
            Toast.makeText(context, msg, Toast.LENGTH_LONG).show()
        }
    }

    DisposableEffect(config.motionMode, isBrirActive, isEnvironmentMode, lifecycleOwner) {
        val wantHeadTracking = !isBrirActive && !isEnvironmentMode && config.motionMode == SoundstageMotionMode.HEAD_TRACKING
        if (wantHeadTracking) {
            headTracker.start()
        } else {
            headTracker.stop()
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> headTracker.stop()
                Lifecycle.Event.ON_RESUME -> if (wantHeadTracking) headTracker.start()
                Lifecycle.Event.ON_STOP -> {
                    player.pause()
                    multiPlayer.pause()
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            headTracker.stop()
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            pendingAddBrirTempFile?.delete()
            pendingAddBrirTempFile = null
        }
    }

    LaunchedEffect(sourceUriText) {
        val uri = sourceUri ?: return@LaunchedEffect
        if (vm.lastPreparedUriText != sourceUriText) {
            val layout = withContext(Dispatchers.IO) {
                runCatching {
                    val extractor = android.media.MediaExtractor()
                    val masks = mutableSetOf<Int>()
                    try {
                        extractor.setDataSource(context, uri, null)
                        for (index in 0 until extractor.trackCount) {
                            val format = extractor.getTrackFormat(index)
                            if (format.getString(android.media.MediaFormat.KEY_MIME).orEmpty().startsWith("audio/")) {
                                val channels = format.getInteger(android.media.MediaFormat.KEY_CHANNEL_COUNT)
                                val mask = if (format.containsKey(android.media.MediaFormat.KEY_CHANNEL_MASK))
                                    format.getInteger(android.media.MediaFormat.KEY_CHANNEL_MASK) else null
                                com.aistudio.mediatool.core.spatial.SpatialInputFormat.requireKnownLayout(channels, mask)
                                masks.add(if (channels > 2) checkNotNull(mask) else 0)
                            }
                        }
                        require(masks.isNotEmpty()) { "Không tìm thấy luồng âm thanh." }
                        require(masks.size == 1) { "Các luồng âm thanh có sơ đồ kênh khác nhau. Hãy chọn tệp chỉ có một sơ đồ kênh." }
                        masks.single()
                    } finally { extractor.release() }
                }
            }
            val layoutError = layout.exceptionOrNull()
            if (layoutError != null) {
                player.stop()
                player.clearMediaItems()
                vm.spatialProcessor.setSourceChannelMask(0)
                vm.lastPreparedUriText = null
                Toast.makeText(context, layoutError.message ?: "Không xác minh được sơ đồ kênh âm thanh.", Toast.LENGTH_LONG).show()
                return@LaunchedEffect
            }
            vm.spatialProcessor.setSourceChannelMask(layout.getOrThrow())
            vm.lastPreparedUriText = sourceUriText
            player.setMediaItem(MediaItem.fromUri(uri))
            player.prepare()
            player.playWhenReady = config.autoPlayOnSelect
        }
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

    LaunchedEffect(config.playbackSpeed, config.pitchSemitones) {
        try {
            player.setPlaybackParameters(PlaybackParameters(config.playbackSpeed, config.pitchFactor()))
        } catch (error: Exception) {
            player.pause()
            Toast.makeText(context, "Thiết bị không áp dụng được tốc độ hoặc cao độ đã chọn.", Toast.LENGTH_LONG).show()
        }
    }

    suspend fun loadStemSuccess(success: SeparationState.Success, source: SpatialSoundstageViewModel.LoadedStemSource, referenceUri: Uri? = null) {
        val pairs = buildList {
            add(SoundstageLayer.VOCALS to success.vocalsFile)
            val hasFour = success.drumsFile != null && success.bassFile != null && success.otherFile != null
            if (hasFour) {
                add(SoundstageLayer.DRUMS to success.drumsFile!!)
                add(SoundstageLayer.BASS to success.bassFile!!)
                add(SoundstageLayer.OTHER to success.otherFile!!)
            } else {
                add(SoundstageLayer.MUSIC to success.musicFile)
            }
        }
        player.pause()
        vm.separationProgress.value = 0.9f
        val previous = multiPlayer.currentTracks()
        try {
            val ok = multiPlayer.loadStems(pairs, referenceUri)
            if (!ok) Toast.makeText(context, "Không thể nạp lớp mới; giữ nguyên dữ liệu đang dùng.", Toast.LENGTH_LONG).show()
        } finally {
            // A cancellation at withContext's return boundary can occur after the
            // player committed. Reconcile identity with the actual PCM snapshot.
            val current = multiPlayer.currentTracks()
            if (current !== previous && current.isNotEmpty() && current.all { it.speakerId == null }) {
                val nextLayers = current.map { it.layer }
                vm.loadedStemSource.value = source
                vm.loadedLayers.value = nextLayers
                vm.speakerSlots.value = emptyList()
                vm.selectedSpeakerIndex.value = 0
                vm.selectedLayer.value = nextLayers.first()
                exportedPath = null
            } else if (current.isEmpty()) {
                vm.loadedStemSource.value = null
                vm.loadedLayers.value = emptyList()
                vm.speakerSlots.value = emptyList()
            }
        }
    }

    fun startStemLoad(success: SeparationState.Success) {
        if (vm.isSeparating.value || vm.isLoadingSpeakers.value || vm.isExporting.value) return
        vm.isSeparating.value = true
        vm.stemLoadJob = scope.launch {
            try {
                // The service result does not prove identity with the current picker.
                // Export as audio unless the exact source is known.
                loadStemSuccess(success, SpatialSoundstageViewModel.LoadedStemSource("Kết quả vừa tách"))
            } finally {
                vm.isSeparating.value = false
                vm.separationProgress.value = 0f
            }
        }
    }

    fun startAutoSeparate() {
        val uri = sourceUri ?: return
        val stemSourceName = sourceName ?: "Tệp đã chọn"
        if (vm.isSeparating.value || vm.isLoadingSpeakers.value || vm.isExporting.value) return
        player.pause()
        multiPlayer.pause()
        vm.isSeparating.value = true
        vm.separationProgress.value = 0.02f
        vm.separationJob = scope.launch(Dispatchers.IO) {
            val sepTaskId = "soundstage_sep_${UUID.randomUUID().toString().take(8)}"
            MediaProcessingForegroundController.acquire(context, sepTaskId, "Đang tách lớp cho Không gian 3D")
            try {
                // Probe the captured URI, not asynchronous metadata belonging to the previous picker item.
                val hasVideo = runCatching {
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(context, uri)
                        retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_HAS_VIDEO).equals("yes", ignoreCase = true)
                    } finally { retriever.release() }
                }.getOrDefault(false)
                val stemSource = SpatialSoundstageViewModel.LoadedStemSource(stemSourceName, if (hasVideo) uri.toString() else null)
                multiPlayer.releaseIdleEngineForHeavyWork()
                val downloader = ModelDownloader(context)
                val chosenModel = config.preferredStemModelId?.let(StemModelRegistry::find)
                val readyModel = if (chosenModel != null) {
                    if (downloader.isModelDownloaded(chosenModel.modelSpec)) {
                        chosenModel
                    } else {
                        error("Mô hình ${chosenModel.displayName} chưa được tải. Hãy tải trong mục Tách nhạc hoặc chọn Tự động.")
                    }
                } else {
                    val preferredOrder = listOf(
                        StemModelRegistry.scnetSmallFourStem,
                        StemModelRegistry.demucsFourStem,
                        StemModelRegistry.melBandRoFormerInt8,
                        StemModelRegistry.uvrMdxVocFtLiteRt,
                        StemModelRegistry.demucsTwoStemLite,
                    )
                    preferredOrder.firstOrNull { downloader.isModelDownloaded(it.modelSpec) }
                        ?: error("Hãy tải trước một mô hình trong mục Tách nhạc")
                }
                val modelFile = downloader.modelFile(readyModel.modelSpec)
                val router = StemEngineRouter(context, modelFile, readyModel, UUID.randomUUID().toString())
                vm.activeSeparator = router
                router.separate(uri).collect { state ->
                    when (state) {
                        is SeparationState.Progress -> {
                            val pct = (state.value * 100f).roundToInt().coerceIn(0, 100)
                            MediaProcessingForegroundController.update(context, sepTaskId, "Đang tách lớp 3D ($pct%)")
                            withContext(Dispatchers.Main) {
                                vm.separationProgress.value = (state.value * 0.9f).coerceIn(0.02f, 0.9f)
                            }
                        }
                        is SeparationState.Success -> withContext(Dispatchers.Main) {
                            vm.activeSeparator = null
                            loadStemSuccess(state, stemSource, uri)
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, error.message ?: "Không thể tách lớp", Toast.LENGTH_LONG).show()
                }
            } finally {
                MediaProcessingForegroundController.release(context, sepTaskId, "separation_finished")
                withContext(kotlinx.coroutines.NonCancellable + Dispatchers.Main) {
                    vm.activeSeparator = null
                    vm.isSeparating.value = false
                    vm.separationProgress.value = 0f
                }
            }
        }
    }

    fun applySourceMedia(uri: Uri, name: String) {
        if (vm.isSeparating.value || vm.isLoadingSpeakers.value || vm.isExporting.value) {
            Toast.makeText(context, "Hãy hoàn tất tác vụ đang chạy trước khi đổi nguồn.", Toast.LENGTH_SHORT).show()
            return
        }
        sourceUriText = uri.toString()
        sourceName = name
        exportedPath = null
        multiPlayer.pause()
        // Keep the old decoded stems and their own source identity until replacement commits.
    }

    LaunchedEffect(Unit) {
        RecentMediaBuffer.consumePendingHandoff(Route.SpatialSoundstage.path)?.let { entry ->
            runCatching { entry.contentUri(context) }.onSuccess { uri ->
                applySourceMedia(uri, entry.displayName)
            }
        }
    }

    val mediaPicker = rememberLauncherForActivityResult(GetContentWithMimeTypes()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        DocumentUtils.persistReadPermission(context, uri)
        applySourceMedia(uri, DocumentUtils.displayName(context, uri))
    }
    fun reloadSpeakersIntoPlayer(nextSlots: List<SoundstageSpeakerSlot>, selectIndex: Int) {
        if (vm.isLoadingSpeakers.value || vm.isSeparating.value || vm.isExporting.value) return
        player.pause()
        multiPlayer.pause()
        vm.isLoadingSpeakers.value = true
        vm.speakerLoadJob = scope.launch {
            val previous = multiPlayer.currentTracks()
            var success = false
            try {
                success = multiPlayer.loadSpeakers(nextSlots, mediaEngine)
                if (!success) Toast.makeText(context, "Không thể nạp tệp cho loa mới", Toast.LENGTH_LONG).show()
            } finally {
                // withContext may be cancelled after committing PCM but before
                // returning. Reconcile from the actual published track identity.
                val current = multiPlayer.currentTracks()
                if (success || (current !== previous && current.isNotEmpty() &&
                        current.map { it.speakerId } == nextSlots.take(current.size).map { it.id })) {
                    vm.speakerSlots.value = nextSlots.take(current.size)
                    vm.selectedSpeakerIndex.value = selectIndex.coerceIn(0, (current.size - 1).coerceAtLeast(0))
                    vm.loadedLayers.value = emptyList()
                    vm.loadedStemSource.value = null
                    exportedPath = null
                } else if (current.isEmpty()) {
                    vm.speakerSlots.value = emptyList()
                    vm.loadedLayers.value = emptyList()
                    vm.loadedStemSource.value = null
                    exportedPath = null
                }
                vm.isLoadingSpeakers.value = false
            }
        }
    }

    fun addOrReplaceSpeaker(uri: Uri, name: String, replaceIndex: Int?) {
        val current = speakerSlots.toMutableList()
        if (replaceIndex != null && replaceIndex in current.indices) {
            val prev = current[replaceIndex]
            current[replaceIndex] = prev.copy(displayName = name, sourceUriText = uri.toString())
            reloadSpeakersIntoPlayer(current, replaceIndex)
        } else if (current.size < 6) {
            val preset = SpeakerPositionPreset.defaultForIndex(current.size)
            current += SoundstageSpeakerSlot(
                id = UUID.randomUUID().toString().take(8),
                displayName = name,
                sourceUriText = uri.toString(),
                positionPreset = preset,
                pose = preset.toPose(),
            )
            reloadSpeakersIntoPlayer(current, current.lastIndex)
        }
    }

    fun updateSelectedSpeaker(transform: (SoundstageSpeakerSlot) -> SoundstageSpeakerSlot) {
        if (vm.isLoadingSpeakers.value || vm.isSeparating.value || vm.isExporting.value) return
        val idx = selectedSpeakerIndex
        if (idx !in speakerSlots.indices) return
        val updated = speakerSlots.toMutableList()
        updated[idx] = transform(updated[idx]).let { it.copy(pose = it.pose.normalized()) }
        vm.speakerSlots.value = updated
        multiPlayer.updateSpeakerPoses(updated.map { it.pose })
    }

    val speakerPicker = rememberLauncherForActivityResult(GetContentWithMimeTypes()) { uri ->
        val replaceIdx = speakerPickerReplaceIndex
        speakerPickerReplaceIndex = null
        uri ?: return@rememberLauncherForActivityResult
        DocumentUtils.persistReadPermission(context, uri)
        addOrReplaceSpeaker(uri, DocumentUtils.displayName(context, uri), replaceIdx)
    }


    val addBrirFilePicker = rememberLauncherForActivityResult(GetContentWithMimeTypes()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch(Dispatchers.IO) {
            runCatching {
                val displayName = DocumentUtils.displayName(context, uri)
                val ext = displayName.substringAfterLast('.', "wav").lowercase().takeIf { it == "wav" || it == "irs" } ?: "wav"
                val baseName = displayName.substringBeforeLast('.').trim().take(60)
                val tmpDir = File(context.cacheDir, "brir_staging").apply { mkdirs() }
                val temp = File(tmpDir, "stage_${System.currentTimeMillis()}.$ext")
                context.contentResolver.openInputStream(uri).use { input ->
                    requireNotNull(input) { "Không thể mở tệp BRIR" }
                    temp.outputStream().use(input::copyTo)
                }
                require(temp.length() >= 44L) { "Tệp BRIR không hợp lệ" }
                withContext(Dispatchers.Main) {
                    pendingAddBrirTempFile?.delete()
                    pendingAddBrirTempFile = temp
                    pendingAddBrirExt = ext
                    if (newBrirNameInput.isBlank() && baseName.isNotEmpty()) {
                        newBrirNameInput = baseName
                    }
                    showAddBrirDialog = true
                }
            }.onFailure { err ->
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, err.message ?: "Tệp BRIR không hợp lệ", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    val importBrirLauncher = rememberLauncherForActivityResult(GetContentWithMimeTypes()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch(Dispatchers.IO) {
            runCatching {
                val displayName = DocumentUtils.displayName(context, uri)
                val ext = displayName.substringAfterLast('.', "wav").lowercase().takeIf { it == "wav" || it == "irs" } ?: "wav"
                val baseName = displayName.substringBeforeLast('.').trim().take(60).ifBlank { "Phòng BRIR mới" }
                val tmpDir = File(context.cacheDir, "brir_staging").apply { mkdirs() }
                val temp = File(tmpDir, "import_${System.currentTimeMillis()}.$ext")
                context.contentResolver.openInputStream(uri).use { input ->
                    requireNotNull(input) { "Không thể mở tệp BRIR" }
                    temp.outputStream().use(input::copyTo)
                }
                try {
                    BrirRoomStore.addRoom(context, baseName, temp, ext)
                } finally {
                    temp.delete()
                }
            }.onSuccess { (created, updatedList) ->
                withContext(Dispatchers.Main) {
                    vm.setBrirRooms(updatedList)
                    updateConfig(
                        config.copy(
                            mode = SoundstageMode.BRIR_ROOM,
                            selectedBrirRoomId = created.id,
                        ),
                    )
                    Toast.makeText(context, "Đã nhập phòng ${created.name}", Toast.LENGTH_SHORT).show()
                }
            }.onFailure { err ->
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, err.message ?: "Tệp BRIR không hợp lệ", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    val exportBrirLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("audio/wav"),
    ) { uri ->
        val room = pendingExportBrir
        pendingExportBrir = null
        if (uri == null || room == null) return@rememberLauncherForActivityResult
        scope.launch(Dispatchers.IO) {
            runCatching {
                val src = BrirRoomStore.resolveFile(context, room)
                    ?: error("Không tìm thấy tệp phòng BRIR")
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    src.inputStream().use { input -> input.copyTo(out) }
                } ?: error("Không thể ghi tệp BRIR")
            }.onSuccess {
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, "Đã xuất ${room.name}", Toast.LENGTH_SHORT).show()
                }
            }.onFailure { err ->
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, err.message ?: "Không thể xuất phòng BRIR", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    val eqPicker = rememberLauncherForActivityResult(GetContentWithMimeTypes()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch(Dispatchers.IO) {
            runCatching {
                val dir = File(context.filesDir, "autoeq").apply { mkdirs() }
                val target = File(dir, "autoeq_${System.currentTimeMillis()}.txt")
                context.contentResolver.openInputStream(uri).use { input ->
                    requireNotNull(input) { "Không thể mở tệp AutoEQ" }
                    target.outputStream().use(input::copyTo)
                }
                require(target.length() in 1L..262_144L) { "Tệp AutoEQ không hợp lệ" }
                withContext(Dispatchers.Main) {
                    config.customEqPath?.let(::File)?.delete()
                    updateConfig(
                        config.copy(
                            headphoneEqPreset = HeadphoneEqPreset.CUSTOM_AUTOEQ,
                            customEqPath = target.absolutePath,
                        ),
                    )
                }
            }.onFailure { err ->
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, err.message ?: "Tệp AutoEQ không hợp lệ", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    var showHrtfLibrary by remember { mutableStateOf(false) }
    var showStemQualityDialog by remember { mutableStateOf(false) }
    val hrtfStatus = if (isMultiMode || isSpeakerRoomMode) multiHrtfStatus else singleHrtfStatus
    var selectedHrtfLabel by remember { mutableStateOf("Mặc định") }
    var loadedHrtfLabel by remember { mutableStateOf("Mặc định") }
    LaunchedEffect(config.customSofaPath, hrtfStatus.activePath, showHrtfLibrary) {
        suspend fun label(currentPath: String?): String = when {
            currentPath == null -> "Mặc định"
            currentPath == HrtfSelection.STEAM_DEFAULT -> {
                val snap = runCatching { HrtfProfileStore(context).load() }.getOrNull()
                val selectedProfile = snap?.profiles?.firstOrNull { it.id == snap.selectedId && it.sofaId == null }
                selectedProfile?.name ?: "Steam Audio Default"
            }
            else -> {
                val entries = runCatching { HrtfLibrary(context).list() }.getOrDefault(emptyList())
                val entry = entries.firstOrNull { it.path == currentPath }
                val snap = runCatching { HrtfProfileStore(context).load() }.getOrNull()
                val selectedProfile = snap?.profiles?.firstOrNull { it.id == snap.selectedId && entry != null && it.sofaId == entry.id }
                selectedProfile?.name ?: entry?.name ?: File(currentPath).nameWithoutExtension.ifBlank { "SOFA" }
            }
        }
        selectedHrtfLabel = label(config.customSofaPath)
        loadedHrtfLabel = label(hrtfStatus.activePath)
    }
    val exportPresetLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.CreateDocument("application/json"),
    ) { uri ->
        val preset = pendingExportPreset
        pendingExportPreset = null
        if (uri == null || preset == null) return@rememberLauncherForActivityResult
        scope.launch(Dispatchers.IO) {
            runCatching {
                val json = SoundstagePresetStore.exportToJson(preset)
                context.contentResolver.openOutputStream(uri)?.use { out ->
                    out.write(json.toByteArray(Charsets.UTF_8))
                } ?: error("Không thể ghi tệp preset")
            }.onSuccess {
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, "Đã xuất preset ${preset.name}", Toast.LENGTH_SHORT).show()
                }
            }.onFailure { err ->
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, err.message ?: "Không thể xuất preset", Toast.LENGTH_LONG).show()
                }
            }
        }
    }

    val importPresetLauncher = rememberLauncherForActivityResult(GetContentWithMimeTypes()) { uri ->
        uri ?: return@rememberLauncherForActivityResult
        scope.launch(Dispatchers.IO) {
            runCatching {
                val raw = context.contentResolver.openInputStream(uri)?.bufferedReader()?.use { it.readText() }
                    ?: error("Không thể đọc tệp preset")
                SoundstagePresetStore.importPreset(context, raw)
            }.onSuccess { (imported, updatedList) ->
                withContext(Dispatchers.Main) {
                    vm.setPresets(updatedList)
                    selectedPresetId = imported.id
                    updateConfig(imported.applyTo(config), preservePreset = true)
                    Toast.makeText(context, "Đã nhập preset ${imported.name}", Toast.LENGTH_SHORT).show()
                }
            }.onFailure { err ->
                withContext(Dispatchers.Main) {
                    Toast.makeText(context, err.message ?: "Tệp preset không hợp lệ", Toast.LENGTH_LONG).show()
                }
            }
        }
    }


    fun startExport() {
        if (vm.isExporting.value || vm.isSeparating.value || vm.isLoadingSpeakers.value) return
        if ((isMultiMode && !isMultiReady) || (isSpeakerRoomMode && !isSpeakerReady) || isEnvironmentMode) return
        if (!isMultiMode && !isSpeakerRoomMode && sourceUri == null) return
        player.pause()
        multiPlayer.pause()
        exportedPath = null
        vm.isExporting.value = true
        vm.exportProgress.value = 0f
        vm.exportJob = scope.launch {
            try {
                val flow = when {
                    isSpeakerReady -> exporter.exportMultiSpeakers(
                        tracks = multiPlayer.currentTracks(),
                        poses = speakerSlots.map { it.pose },
                        config = config,
                    )
                    isMultiReady -> exporter.exportMultiLayer(
                        tracks = multiPlayer.currentTracks(),
                        config = config,
                        sourceVideoUri = vm.loadedStemSource.value?.videoUriText?.let(Uri::parse),
                    )
                    else -> {
                        val uri = sourceUri ?: return@launch
                        exporter.export(uri, config, sourceHasVideo)
                    }
                }
                flow.collect { state ->
                    when (state) {
                        is SoundstageExporter.ExportState.Progress -> {
                            vm.exportProgress.value = state.fraction.coerceIn(0f, 1f)
                        }
                        is SoundstageExporter.ExportState.Success -> {
                            exportedPath = state.outputFile.absolutePath
                            vm.exportProgress.value = 1f
                        }
                    }
                }
            } catch (_: CancellationException) {
                vm.isExporting.value = false
                vm.exportProgress.value = 0f
            } catch (error: Exception) {
                vm.isExporting.value = false
                vm.exportProgress.value = 0f
                Toast.makeText(context, error.message ?: "Không thể xuất tệp", Toast.LENGTH_LONG).show()
            } finally {
                vm.isExporting.value = false
            }
        }
    }

    val activePlaying = if (useMultiPlayer) multiPlaying else exoPlaying
    val activeDurMs = if (useMultiPlayer) multiDurMs else exoDurMs
    val canPlay = when {
        isSpeakerRoomMode -> isSpeakerReady
        isMultiMode -> isMultiReady
        else -> sourceUri != null
    }
    val canExport = canPlay

    if (showHrtfLibrary) {
        HrtfProfilesDialog(
            currentPath = config.customSofaPath,
            onSelect = { path ->
                check(vm.config.value.mode != SoundstageMode.BRIR_ROOM) { "BRIR đã có HRTF đo trong phòng." }
                player.pause()
                multiPlayer.pause()
                // Release the paused multi engine (preserves PCM/positions).
                // Flush Media3 at the same position so queued old-HRTF PCM
                // cannot be heard after resuming the newly selected profile.
                multiPlayer.releaseIdleEngineForHeavyWork()
                val latest = vm.config.value
                updateConfig(latest.copy(customSofaPath = path), preservePreset = true)
                if (player.currentMediaItem != null) player.seekTo(player.currentPosition)
                showHrtfLibrary = false
            },
            onPreviewStart = {
                player.pause()
                multiPlayer.pause()
            },
            onDismiss = { showHrtfLibrary = false },
        )
    }

    ToolScaffold(
        title = "Không gian 3D",
        onNavigateBack = onNavigateBack,
        bottomBar = {
            if (!isEnvironmentMode) {
                StickyProcessBar(
                    label = "Xuất tệp",
                    enabled = canExport && !isSeparating && !isLoadingSpeakers,
                    processing = isExporting,
                    progress = exportProgress,
                    phase = "Đang xuất",
                    onClick = ::startExport,
                    onCancel = {
                        exporter.cancel()
                        vm.exportJob?.cancel()
                    },
                )
            }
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
            // 0. Cấu hình nâng cao (đưa lên đầu, thu gọn mặc định, không chứa thanh trượt)
            ToolSectionCard(
                title = "Cấu hình nâng cao",
                onHeaderClick = { showAdvanced = !showAdvanced },
                headerStateDescription = if (showAdvanced) "Đang mở" else "Đang thu gọn",
                trailing = {
                    Icon(
                        imageVector = if (showAdvanced) Icons.Default.ExpandLess else Icons.Default.ExpandMore,
                        contentDescription = null,
                    )
                },
            ) {
                if (showAdvanced) {
                    CompactDropdown(
                        label = "Bù tai nghe (EQ)",
                        values = HeadphoneEqPreset.entries.map { it.label },
                        selectedIndex = config.headphoneEqPreset.ordinal,
                        onSelected = { idx ->
                            val selected = HeadphoneEqPreset.entries[idx]
                            updateConfig(config.copy(headphoneEqPreset = selected), preservePreset = true)
                            if (selected == HeadphoneEqPreset.CUSTOM_AUTOEQ && config.customEqPath == null) {
                                eqPicker.launch(arrayOf("text/*", "*/*"))
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (config.headphoneEqPreset == HeadphoneEqPreset.CUSTOM_AUTOEQ) {
                        OutlinedButton(
                            onClick = { eqPicker.launch(arrayOf("text/*", "*/*")) },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(if (config.customEqPath == null) "Chọn tệp AutoEQ (.txt)" else "Đổi tệp AutoEQ (.txt)")
                        }
                    }

                    if (!isBrirActive) {
                        val hrtfButtonLabel = if (isEnvironmentMode) {
                            "HRTF: $selectedHrtfLabel"
                        } else when {
                            hrtfStatus.failed && hrtfStatus.requestedPath == config.customSofaPath ->
                                if (hrtfStatus.loaded) "HRTF: $selectedHrtfLabel (Lỗi nạp · Đang giữ $loadedHrtfLabel)" else "HRTF: $selectedHrtfLabel (Lỗi nạp)"
                            hrtfStatus.pending -> "HRTF: $selectedHrtfLabel (Đang nạp)"
                            hrtfStatus.loaded && hrtfStatus.activePath != config.customSofaPath ->
                                "HRTF: $selectedHrtfLabel (Đang dùng $loadedHrtfLabel)"
                            else -> "HRTF: $selectedHrtfLabel"
                        }
                        OutlinedButton(
                            onClick = { showHrtfLibrary = true },
                            enabled = !isSeparating && !isExporting && !isLoadingSpeakers,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text(hrtfButtonLabel)
                        }
                    }

                    if (isMultiMode) {
                        val stemModelOptions = remember {
                            listOf<Pair<String?, String>>(null to "Tự động (ưu tiên đã tải)") +
                                StemModelRegistry.all.map { m ->
                                    m.id to "${m.displayName} (${m.mode.stemCount} lớp)"
                                }
                        }
                        val selectedStemIdx = stemModelOptions
                            .indexOfFirst { it.first == config.preferredStemModelId }
                            .coerceAtLeast(0)
                        CompactDropdown(
                            label = "Mô hình tách nhạc (Đa lớp)",
                            values = stemModelOptions.map { it.second },
                            selectedIndex = selectedStemIdx,
                            onSelected = { idx ->
                                updateConfig(config.copy(preferredStemModelId = stemModelOptions[idx].first), preservePreset = true)
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    if (!isBrirActive && !isEnvironmentMode) {
                        CompactDropdown(
                            label = "Chế độ vận động 3D (8D)",
                            values = SoundstageMotionMode.entries.map { it.label },
                            selectedIndex = config.motionMode.ordinal,
                            onSelected = { idx ->
                                val nextMotion = SoundstageMotionMode.entries[idx]
                                if (nextMotion == SoundstageMotionMode.HEAD_TRACKING && !headTracker.isAvailable) {
                                    Toast.makeText(context, "Thiết bị không có cảm biến xoay", Toast.LENGTH_SHORT).show()
                                    return@CompactDropdown
                                }
                                updateConfig(config.copy(motionMode = nextMotion))
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        CompactDropdown(
                            label = "Hiệu ứng phụ EFX",
                            values = SpatialAuxEffect.entries.map { it.label },
                            selectedIndex = config.auxEffect.ordinal,
                            onSelected = { idx ->
                                updateConfig(config.copy(auxEffect = SpatialAuxEffect.entries[idx]))
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    CompactDropdown(
                        label = "Định dạng xuất âm thanh",
                        values = SoundstageExportFormat.entries.map { it.label },
                        selectedIndex = config.exportFormat.ordinal,
                        onSelected = { idx ->
                            updateConfig(config.copy(exportFormat = SoundstageExportFormat.entries[idx]), preservePreset = true)
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )

                    if (!isEnvironmentMode) {
                        if (!isBrirActive) AccessibleSwitchRow(
                            checked = if (discreteSurround) config.surroundPreserveBass else config.preserveBass,
                            onCheckedChange = {
                                updateConfig(if (discreteSurround) config.copy(surroundPreserveBass = it)
                                    else config.copy(preserveBass = it))
                            },
                            label = if (discreteSurround) "Giữ bass gốc (đa kênh)" else "Giữ Bass gốc",
                        )

                        if (!isSpeakerRoomMode) {
                            AccessibleSwitchRow(
                                checked = config.autoPlayOnSelect,
                                onCheckedChange = { updateConfig(config.copy(autoPlayOnSelect = it), preservePreset = true) },
                                label = "Tự động phát khi chọn tệp",
                            )
                        }

                        OutlinedButton(
                            onClick = {
                                selectedPresetId = null
                                updateConfig(
                                    SoundstageConfig(
                                        mode = config.mode,
                                        customBrirPath = config.customBrirPath,
                                        selectedBrirRoomId = config.selectedBrirRoomId,
                                        selectedEnvironmentPresetId = config.selectedEnvironmentPresetId,
                                        preferredStemModelId = config.preferredStemModelId,
                                        exportFormat = config.exportFormat,
                                        autoPlayOnSelect = config.autoPlayOnSelect,
                                        customEqPath = config.customEqPath,
                                        customSofaPath = config.customSofaPath,
                                    ),
                                )
                                if (speakerSlots.isNotEmpty()) {
                                    val resetSlots = speakerSlots.mapIndexed { idx, slot ->
                                        val defPreset = SpeakerPositionPreset.defaultForIndex(idx)
                                        slot.copy(positionPreset = defPreset, pose = defPreset.toPose())
                                    }
                                    vm.speakerSlots.value = resetSlots
                                    multiPlayer.updateSpeakerPoses(resetSlots.map { it.pose })
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Đặt lại mặc định")
                        }
                    }
                }
            }

            // 1. Nguồn & Nghe trực tiếp
            if (!isSpeakerRoomMode && !isEnvironmentMode) {
                MediaInputCard(
                    fileName = sourceName,
                    onUseRecent = { uri, name -> applySourceMedia(uri, name) },
                    onChoose = { mediaPicker.launch(arrayOf("audio/*", "video/*")) },
                )
            }

            if (canPlay && !isEnvironmentMode) {
                SpatialPlaybackCard(
                    useMultiPlayer = useMultiPlayer,
                    activePlaying = activePlaying,
                    activeDurMs = activeDurMs,
                    enabled3d = config.enabled,
                    player = player,
                    multiPlayer = multiPlayer,
                    onTogglePlay = {
                        if (vm.isSeparating.value || vm.isLoadingSpeakers.value || vm.isExporting.value) {
                            Toast.makeText(context, "Đang xử lý âm thanh.", Toast.LENGTH_SHORT).show()
                        } else if (useMultiPlayer) {
                            if (multiPlaying) multiPlayer.pause() else multiPlayer.play()
                        } else {
                            if (player.isPlaying) player.pause() else player.play()
                        }
                    },
                    onToggle3d = { updateConfig(config.copy(enabled = it), preservePreset = true) },
                )
            }

            // 2. Sân khấu / Môi trường 3D
            ToolSectionCard(title = if (isEnvironmentMode) "Môi trường 3D" else "Sân khấu") {
                CompactDropdown(
                    label = "Chế độ",
                    values = SoundstageMode.entries.map { it.label },
                    selectedIndex = config.mode.ordinal,
                    onSelected = { idx ->
                        val nextMode = SoundstageMode.entries[idx]
                        if (nextMode != config.mode) {
                            if (vm.isSeparating.value || vm.isLoadingSpeakers.value || vm.isExporting.value) {
                                Toast.makeText(context, "Hãy hoàn tất tác vụ đang chạy trước khi đổi chế độ.", Toast.LENGTH_SHORT).show()
                                return@CompactDropdown
                            }
                            player.pause()
                            multiPlayer.pause()
                            val nextRoomId = if (nextMode == SoundstageMode.BRIR_ROOM) {
                                config.selectedBrirRoomId
                                    ?: if (config.brirPreset == BundledBrirPreset.NONE) brirRooms.firstOrNull()?.id else null
                            } else {
                                config.selectedBrirRoomId
                            }
                            updateConfig(
                                config.copy(
                                    mode = nextMode,
                                    selectedBrirRoomId = nextRoomId,
                                ),
                                preservePreset = true,
                            )
                        }
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (isEnvironmentMode) {
                    EnvironmentModeSection(
                        selectedPresetId = config.selectedEnvironmentPresetId,
                        onSelectedPresetIdChange = { nextId ->
                            updateConfig(
                                config.copy(selectedEnvironmentPresetId = nextId),
                                preservePreset = true,
                            )
                        },
                        onEnterEnvironment = { preset ->
                            player.pause()
                            multiPlayer.pause()
                            activeEnvironmentPreset = preset
                        },
                    )
                } else if (isBrirActive) {
                    val activeBrirRoom = if (config.selectedBrirRoomId != null)
                        brirRooms.firstOrNull { it.id == config.selectedBrirRoomId }
                    else if (config.brirPreset == BundledBrirPreset.NONE) brirRooms.firstOrNull() else null
                    val activeBrirLabel = activeBrirRoom?.name
                        ?: if (config.selectedBrirRoomId != null) "Phòng đã chọn không còn khả dụng"
                        else if (config.brirPreset != BundledBrirPreset.NONE) config.brirPreset.label
                        else "Chưa có phòng BRIR"
                    OutlinedButton(
                        onClick = { showBrirPickerDialog = true },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Phòng đo thật (BRIR): $activeBrirLabel")
                    }
                    CompactDropdown(
                        label = "Cách tái tạo âm phòng",
                        values = listOf("BRIR nguyên bản (toàn dải)", "BRIR giữ bass gốc"),
                        selectedIndex = if (config.effectivePreserveBass()) 1 else 0,
                        onSelected = { idx -> updateConfig(config.copy(brirPreserveBass = idx == 1)) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    val selectedBrirChannels = remember(activeBrirRoom?.id, activeBrirRoom?.filePath) {
                        BrirRoomStore.getChannelCount(context, activeBrirRoom)
                    }
                    if (selectedBrirChannels >= 14) {
                        AccessibleSwitchRow(
                            label = "Mở rộng vòm 7.1 (14 kênh cho nhạc Stereo)",
                            checked = config.brirSurroundUpmix,
                            onCheckedChange = { updateConfig(config.copy(brirSurroundUpmix = it)) },
                        )
                    }
                    AccessibleValueSlider(
                        label = "Mức độ phòng (Wet/Dry)",
                        valueDescription = "${(config.brirWet * 100f).roundToInt()}%",
                        value = config.brirWet,
                        onValueChange = { updateConfig(config.copy(brirWet = it)) },
                        valueRange = 0f..1f,
                    )
                } else {
                    val activePresetLabel = presets.firstOrNull { it.id == selectedPresetId }?.name ?: "Tùy chỉnh"
                    OutlinedButton(
                        onClick = { showPresetPickerDialog = true },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Cấu hình nhanh (Preset): $activePresetLabel")
                    }
                }

                if (isSpeakerRoomMode) {
                    Button(
                        onClick = {
                            speakerPickerReplaceIndex = null
                            speakerPicker.launch(arrayOf("audio/*", "video/*"))
                        },
                        enabled = !isLoadingSpeakers && speakerSlots.size < 6,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(if (isLoadingSpeakers) "Đang nạp loa…" else "+ Thêm loa mới (${speakerSlots.size}/6 loa)")
                    }
                    if (speakerSlots.size < 6) {
                        RecentMediaQuickButton(
                            actionLabelPrefix = "+ Thêm bài vừa làm vào loa mới",
                            enabled = !isLoadingSpeakers,
                            onSelect = { uri, name -> addOrReplaceSpeaker(uri, name, null) },
                        )
                    }
                    if (speakerSlots.isNotEmpty()) {
                        val spkIdx = selectedSpeakerIndex.coerceIn(0, speakerSlots.lastIndex)
                        val activeSpeaker = speakerSlots[spkIdx]
                        val pose = activeSpeaker.pose

                        CompactDropdown(
                            label = "Loa đang chỉnh",
                            values = speakerSlots.mapIndexed { idx, slot ->
                                "Loa ${idx + 1} · ${slot.positionPreset.label.substringBefore(" (")} · ${slot.displayName}"
                            },
                            selectedIndex = spkIdx,
                            onSelected = { idx -> vm.selectedSpeakerIndex.value = idx },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        CompactDropdown(
                            label = "Đặt vị trí nhanh",
                            values = SpeakerPositionPreset.entries.map { it.label },
                            selectedIndex = activeSpeaker.positionPreset.ordinal,
                            onSelected = { idx ->
                                val preset = SpeakerPositionPreset.entries[idx]
                                updateSelectedSpeaker { slot ->
                                    slot.copy(positionPreset = preset, pose = preset.toPose(slot.pose))
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        AccessibleValueSlider(
                            label = "Trái / Phải",
                            valueDescription = "${formatSignedDeg(pose.azimuthDeg)}",
                            value = pose.azimuthDeg,
                            onValueChange = { v -> updateSelectedSpeaker { it.copy(pose = it.pose.copy(azimuthDeg = v)) } },
                            valueRange = -180f..180f,
                        )
                        AccessibleValueSlider(
                            label = "Chiều cao",
                            valueDescription = "${formatSignedDeg(pose.elevationDeg)}",
                            value = pose.elevationDeg,
                            onValueChange = { v -> updateSelectedSpeaker { it.copy(pose = it.pose.copy(elevationDeg = v)) } },
                            valueRange = -60f..90f,
                        )
                        AccessibleValueSlider(
                            label = "Khoảng cách",
                            valueDescription = "${String.format(Locale.US, "%.1f", pose.distanceM)} m",
                            value = pose.distanceM,
                            onValueChange = { v -> updateSelectedSpeaker { it.copy(pose = it.pose.copy(distanceM = v)) } },
                            valueRange = 0.8f..5.0f,
                        )
                        AccessibleValueSlider(
                            label = "Độ rộng loa",
                            valueDescription = "${pose.widthPercent.roundToInt()}%",
                            value = pose.widthPercent,
                            onValueChange = { v -> updateSelectedSpeaker { it.copy(pose = it.pose.copy(widthPercent = v)) } },
                            valueRange = 0f..150f,
                        )
                        AccessibleValueSlider(
                            label = "Âm lượng",
                            valueDescription = "${formatSignedDb(pose.gainDb)}",
                            value = pose.gainDb,
                            onValueChange = { v -> updateSelectedSpeaker { it.copy(pose = it.pose.copy(gainDb = v)) } },
                            valueRange = -12f..6f,
                        )
                        if (config.roomPreset != AcousticRoomPreset.OFF) {
                            AccessibleValueSlider(
                                label = "Độ vang loa",
                                valueDescription = "${(pose.reverbSend * 100f).roundToInt()}%",
                                value = pose.reverbSend,
                                onValueChange = { v -> updateSelectedSpeaker { it.copy(pose = it.pose.copy(reverbSend = v)) } },
                                valueRange = 0f..1f,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            AccessibleSwitchRow(
                                checked = pose.muted,
                                onCheckedChange = { v -> updateSelectedSpeaker { it.copy(pose = it.pose.copy(muted = v)) } },
                                label = "Tắt tiếng",
                                modifier = Modifier.weight(1f),
                            )
                            AccessibleSwitchRow(
                                checked = pose.solo,
                                onCheckedChange = { v -> updateSelectedSpeaker { it.copy(pose = it.pose.copy(solo = v)) } },
                                label = "Nghe riêng",
                                modifier = Modifier.weight(1f),
                            )
                        }
                        AccessibleSwitchRow(
                            checked = pose.loop,
                            onCheckedChange = { v -> updateSelectedSpeaker { it.copy(pose = it.pose.copy(loop = v)) } },
                            label = "Lặp lại đến hết bài",
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            OutlinedButton(
                                onClick = {
                                    speakerPickerReplaceIndex = spkIdx
                                    speakerPicker.launch(arrayOf("audio/*", "video/*"))
                                },
                                enabled = !isLoadingSpeakers,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Đổi tệp loa")
                            }
                            OutlinedButton(
                                onClick = {
                                    val next = speakerSlots.toMutableList().apply { removeAt(spkIdx) }
                                    reloadSpeakersIntoPlayer(next, (spkIdx - 1).coerceAtLeast(0))
                                },
                                enabled = !isLoadingSpeakers,
                                modifier = Modifier.weight(1f),
                            ) {
                                Text("Xóa loa này")
                            }
                        }
                    }
                } else if (isMultiMode) {
                    if (isSeparating) {
                        val sepPct = (separationProgress.coerceIn(0f, 1f) * 100f).toInt()
                        LinearProgressIndicator(
                            progress = { separationProgress.coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics {
                                    liveRegion = LiveRegionMode.Polite
                                    contentDescription = "Đang tách lớp âm thanh, $sepPct phần trăm"
                                },
                        )
                        OutlinedButton(
                            onClick = {
                                vm.activeSeparator?.cancel()
                                vm.separationJob?.cancel()
                                vm.stemLoadJob?.cancel()
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Hủy tách hoặc nạp lớp")
                        }
                    } else if (!isMultiReady) {
                        val stemSuccess = latestStemServiceState as? SeparationState.Success
                        if (stemSuccess != null) {
                            Button(
                                onClick = { startStemLoad(stemSuccess) },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("Dùng kết quả vừa tách")
                            }
                        }
                        if (sourceUri != null) {
                            OutlinedButton(
                                onClick = ::startAutoSeparate,
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("Tách lớp từ tệp đang chọn")
                            }
                        }
                    } else {
                        val stemName = loadedStemSource?.name ?: "Bộ lớp đã nạp"
                        val currentQuality = stemQuality
                        if (currentQuality != null) {
                            val negPairs = currentQuality.pairs.count { (it.correlation ?: 0.0) < -0.5 }
                            val qualityTag = when {
                                negPairs > 0 -> "Cảnh báo: $negPairs cặp ngược pha"
                                currentQuality.silentTracks > 0 -> "Cảnh báo: ${currentQuality.silentTracks} lớp im lặng"
                                currentQuality.mixPeak > 1.05 -> "Đỉnh cộng ${String.format(Locale.US, "%.2f", currentQuality.mixPeak)}"
                                else -> "Đạt chuẩn"
                            }
                            OutlinedButton(
                                onClick = { showStemQualityDialog = true },
                                modifier = Modifier.fillMaxWidth(),
                            ) {
                                Text("Bộ lớp: $stemName · $qualityTag")
                            }
                        } else {
                            Text("Bộ lớp: $stemName")
                        }
                        if (sourceUri != null) OutlinedButton(onClick = ::startAutoSeparate, modifier = Modifier.fillMaxWidth()) {
                            Text("Tách bộ lớp mới từ tệp đang chọn")
                        }
                        val latest = latestStemServiceState as? SeparationState.Success
                        if (latest != null) OutlinedButton(onClick = { startStemLoad(latest) }, modifier = Modifier.fillMaxWidth()) {
                            Text("Thay bằng kết quả vừa tách")
                        }
                        val layerIdx = loadedLayers.indexOf(selectedLayer).coerceAtLeast(0)
                        val activeLayer = loadedLayers[layerIdx]
                        val pose = config.poseFor(activeLayer)

                        CompactDropdown(
                            label = "Lớp đang chỉnh",
                            values = loadedLayers.map { it.label },
                            selectedIndex = layerIdx,
                            onSelected = { idx -> vm.selectedLayer.value = loadedLayers[idx] },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        AccessibleValueSlider(
                            label = "Độ rộng",
                            valueDescription = "${pose.widthPercent.roundToInt()}%",
                            value = pose.widthPercent,
                            onValueChange = { updateConfig(config.withLayerPose(activeLayer, pose.copy(widthPercent = it))) },
                            valueRange = 0f..150f,
                        )
                        AccessibleValueSlider(
                            label = "Chiều cao",
                            valueDescription = "${formatSignedDeg(pose.elevationDeg)}",
                            value = pose.elevationDeg,
                            onValueChange = { updateConfig(config.withLayerPose(activeLayer, pose.copy(elevationDeg = it))) },
                            valueRange = -60f..90f,
                        )
                        AccessibleValueSlider(
                            label = "Trái / Phải",
                            valueDescription = "${formatSignedDeg(pose.azimuthDeg)}",
                            value = pose.azimuthDeg,
                            onValueChange = { updateConfig(config.withLayerPose(activeLayer, pose.copy(azimuthDeg = it))) },
                            valueRange = -180f..180f,
                        )
                        AccessibleValueSlider(
                            label = "Khoảng cách",
                            valueDescription = "${String.format(Locale.US, "%.1f", pose.distanceM)} m",
                            value = pose.distanceM,
                            onValueChange = { updateConfig(config.withLayerPose(activeLayer, pose.copy(distanceM = it))) },
                            valueRange = 0.8f..5.0f,
                        )
                        AccessibleValueSlider(
                            label = "Âm lượng",
                            valueDescription = "${formatSignedDb(pose.gainDb)}",
                            value = pose.gainDb,
                            onValueChange = { updateConfig(config.withLayerPose(activeLayer, pose.copy(gainDb = it))) },
                            valueRange = -12f..6f,
                        )
                        if (config.roomPreset != AcousticRoomPreset.OFF) {
                            AccessibleValueSlider(
                                label = "Độ vang lớp",
                                valueDescription = "${(pose.reverbSend * 100f).roundToInt()}%",
                                value = pose.reverbSend,
                                onValueChange = { updateConfig(config.withLayerPose(activeLayer, pose.copy(reverbSend = it))) },
                                valueRange = 0f..1f,
                            )
                        }
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            AccessibleSwitchRow(
                                checked = pose.muted,
                                onCheckedChange = { updateConfig(config.withLayerPose(activeLayer, pose.copy(muted = it))) },
                                label = "Tắt tiếng",
                                modifier = Modifier.weight(1f),
                            )
                            AccessibleSwitchRow(
                                checked = pose.solo,
                                onCheckedChange = { updateConfig(config.withLayerPose(activeLayer, pose.copy(solo = it))) },
                                label = "Nghe riêng",
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                } else if (!isBrirActive && !isEnvironmentMode) {
                    if (discreteSurround) {
                        val layoutLabel = when(sourceChannelMask) {
                            0xFC -> "5.1 Back"
                            0x183C -> "5.1 Side"
                            0x18FC -> "7.1"
                            else -> "Đa kênh"
                        }
                        val speakers = if (sourceChannelMask == 0x18FC) 7 else 5
                        Text("Nguồn $layoutLabel ($speakers loa + LFE)",
                            style = MaterialTheme.typography.bodySmall)
                    } else AccessibleValueSlider(
                        label = "Độ rộng",
                        valueDescription = "${config.widthPercent.roundToInt()}%",
                        value = config.widthPercent,
                        onValueChange = { updateConfig(config.copy(widthPercent = it)) },
                        valueRange = 0f..150f,
                    )
                    AccessibleValueSlider(
                        label = "Chiều cao",
                        valueDescription = "${formatSignedDeg(config.elevationDeg)}",
                        value = config.elevationDeg,
                        onValueChange = { updateConfig(config.copy(elevationDeg = it)) },
                        valueRange = -60f..90f,
                    )
                    AccessibleValueSlider(
                        label = "Trái / Phải",
                        valueDescription = "${formatSignedDeg(config.azimuthDeg)}",
                        value = config.azimuthDeg,
                        onValueChange = { updateConfig(config.copy(azimuthDeg = it)) },
                        valueRange = -180f..180f,
                    )
                    AccessibleValueSlider(
                        label = "Khoảng cách",
                        valueDescription = "${String.format(Locale.US, "%.1f", config.distanceM)} m",
                        value = config.distanceM,
                        onValueChange = { updateConfig(config.copy(distanceM = it)) },
                        valueRange = 0.8f..5.0f,
                    )
                }
                if (!isBrirActive && !isEnvironmentMode) {
                    AccessibleValueSlider(
                        label = "Độ dày nguồn âm",
                        valueDescription = "${String.format(Locale.US, "%.2f", config.sourceRadiusM)} m",
                        value = config.sourceRadiusM,
                        onValueChange = { updateConfig(config.copy(sourceRadiusM = it)) },
                        valueRange = 0f..1.5f,
                    )
                    if (config.motionMode == SoundstageMotionMode.ORBIT_360 || config.motionMode == SoundstageMotionMode.SWAY_FRONT) {
                        val cycleSec = (1f / config.motionSpeedHz.coerceAtLeast(0.02f))
                        AccessibleValueSlider(
                            label = "Tốc độ chuyển động (${config.motionMode.label})",
                            valueDescription = "${String.format(Locale.US, "%.1f", cycleSec)} giây/vòng",
                            value = config.motionSpeedHz,
                            onValueChange = { updateConfig(config.copy(motionSpeedHz = it)) },
                            valueRange = 0.02f..0.35f,
                        )
                    } else if (config.motionMode == SoundstageMotionMode.HEAD_TRACKING) {
                        OutlinedButton(
                            onClick = { headTracker.recenter() },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Căn giữa hướng đầu")
                        }
                    }
                }
            }

            // 3. Tốc độ, tông & âm sắc (chỉnh trực tiếp cho bài hát, đặt trước Môi trường)
            if (!isEnvironmentMode) {
            ToolSectionCard(title = "Tốc độ, tông & âm sắc") {
                val semiRounded = config.pitchSemitones.roundToInt()
                val semiText = if (semiRounded > 0) "+$semiRounded nửa cung" else "$semiRounded nửa cung"
                AccessibleValueSlider(
                    label = "Tông nhạc",
                    valueDescription = "$semiText",
                    value = config.pitchSemitones,
                    onValueChange = { updateConfig(config.copy(pitchSemitones = it.roundToInt().toFloat())) },
                    valueRange = -12f..12f,
                    steps = 23,
                )
                AccessibleValueSlider(
                    label = "Tốc độ",
                    valueDescription = "${String.format(Locale.US, "%.2fx", config.playbackSpeed)}",
                    value = config.playbackSpeed,
                    onValueChange = { updateConfig(config.copy(playbackSpeed = it)) },
                    valueRange = 0.5f..2.0f,
                )
                AccessibleValueSlider(
                    label = "Tăng Bass",
                    valueDescription = "${formatSignedDb(config.bassBoostDb)}",
                    value = config.bassBoostDb,
                    onValueChange = { updateConfig(config.copy(bassBoostDb = it)) },
                    valueRange = -6f..9f,
                )
                AccessibleValueSlider(
                    label = "Độ sáng (Treble)",
                    valueDescription = "${formatSignedDb(config.trebleBoostDb)}",
                    value = config.trebleBoostDb,
                    onValueChange = { updateConfig(config.copy(trebleBoostDb = it)) },
                    valueRange = -6f..6f,
                )
            }

            }

            // 4. Môi trường & Phòng nghe (chỉ dùng cho chế độ OpenAL Soft)
            if (!isBrirActive && !isEnvironmentMode) {
                ToolSectionCard(title = "Môi trường & Phòng nghe") {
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
                        AccessibleValueSlider(
                            label = "Độ vang",
                            valueDescription = "${(config.roomWet * 100f).roundToInt()}%",
                            value = config.roomWet,
                            onValueChange = { updateConfig(config.copy(roomWet = it)) },
                            valueRange = 0f..1f,
                        )
                        AccessibleValueSlider(
                            label = "Thời gian ngân",
                            valueDescription = "${String.format(Locale.US, "%.1fx", config.reverbDecayScale)}",
                            value = config.reverbDecayScale,
                            onValueChange = { updateConfig(config.copy(reverbDecayScale = it)) },
                            valueRange = 0.4f..2.0f,
                        )
                        AccessibleValueSlider(
                            label = "Độ sáng phòng",
                            valueDescription = "${(config.reverbBrightness * 100f).roundToInt()}%",
                            value = config.reverbBrightness,
                            onValueChange = { updateConfig(config.copy(reverbBrightness = it)) },
                            valueRange = 0.2f..1.5f,
                        )
                        AccessibleValueSlider(
                            label = "Độ nổi ngoài đầu",
                            valueDescription = "${(config.externalization * 100f).roundToInt()}%",
                            value = config.externalization,
                            onValueChange = { updateConfig(config.copy(externalization = it)) },
                            valueRange = 0f..1f,
                        )
                    }
                    if (config.auxEffect != SpatialAuxEffect.OFF) {
                        AccessibleValueSlider(
                            label = "Mức ${config.auxEffect.label}",
                            valueDescription = "${(config.auxEffectMix * 100f).roundToInt()}%",
                            value = config.auxEffectMix,
                            onValueChange = { updateConfig(config.copy(auxEffectMix = it)) },
                            valueRange = 0f..0.8f,
                        )
                    }
                }
            }

            if (exportedFile != null) {
                ToolSectionCard(title = "Kết quả") {
                    ResultFileActions(file = exportedFile)
                    if (onAnalyze != null) OutlinedButton(
                        onClick = { player.pause(); multiPlayer.pause(); onAnalyze(Uri.fromFile(exportedFile)) },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("Phân tích âm thanh 3D đã xuất") }
                }
            }
        }
    }

    activeEnvironmentPreset?.let { envPreset ->
        val resolvedEq = remember(config.headphoneEqPreset, config.customEqPath) {
            HeadphoneEqParser.resolve(config.headphoneEqPreset, config.customEqPath)
        }
        InteractiveEnvironmentOverlay(
            preset = envPreset,
            sofaHrtfPath = config.customSofaPath,
            hrtfLabel = selectedHrtfLabel,
            headphoneEq = resolvedEq,
            headphoneEqPreset = config.headphoneEqPreset,
            customEqPath = config.customEqPath,
            exportFormat = config.exportFormat,
            onSofaHrtfChanged = { nextSofa ->
                updateConfig(config.copy(customSofaPath = nextSofa), preservePreset = true)
            },
            onHeadphoneEqPresetChanged = { nextEq ->
                updateConfig(config.copy(headphoneEqPreset = nextEq), preservePreset = true)
            },
            onExit = { activeEnvironmentPreset = null },
        )
    }

    if (showStemQualityDialog) {
        stemQuality?.let { quality ->
            val sr = quality.sampleRate.toDouble().coerceAtLeast(8_000.0)
            val spreadMs = quality.durationSpreadFrames * 1_000.0 / sr
            fun number(value: Double) = String.format(Locale.US, "%.2f", value)
            val detailSummary = buildString {
                appendLine("Tần số mẫu: ${quality.sampleRate} Hz · Chênh độ dài: ${number(spreadMs)} ms · Đỉnh cộng: ${number(quality.mixPeak)}")
                if (quality.silentTracks > 0) appendLine("Có ${quality.silentTracks} lớp gần như im lặng.")
                quality.tracks.forEachIndexed { index, track ->
                    val label = loadedLayers.getOrNull(index)?.label ?: "Lớp ${index + 1}"
                    appendLine("$label: ${number(track.frames / sr)} giây · RMS ${number(track.rms)} · Tương quan L/R ${track.stereoCorrelation?.let(::number) ?: "N/A"}")
                }
                quality.pairs.filter { (it.correlation ?: 0.0) < -0.5 }.forEach { pair ->
                    val first = loadedLayers.getOrNull(pair.first)?.label ?: "Lớp ${pair.first + 1}"
                    val second = loadedLayers.getOrNull(pair.second)?.label ?: "Lớp ${pair.second + 1}"
                    appendLine("$first / $second: tương quan âm mạnh (${number(pair.correlation!!)}).")
                }
                val reconstruction = quality.reconstruction
                if (reconstruction != null) {
                    appendLine("So với tệp gốc: sai số RMS ${reconstruction.relativeRmsError?.let { number(it * 100) + "%" } ?: "N/A"} · tương quan ${reconstruction.correlation?.let(::number) ?: "N/A"} · chênh mức ${reconstruction.gainDeltaDb?.let { number(it) + " dB" } ?: "N/A"}.")
                    append("Độ trễ tổng: ${quality.stableLagFrames?.let { number(it * 1_000.0 / sr) + " ms" } ?: "chưa xác định"} · Tệp gốc: ${number(reconstruction.frames / sr)} giây.")
                } else {
                    append(quality.referenceUnavailable ?: "Chưa đối chiếu được tệp gốc.")
                }
            }.trimEnd()
            AlertDialog(
                onDismissRequest = { showStemQualityDialog = false },
                title = { Text("Chi tiết bộ lớp") },
                text = {
                    Column(modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                        Text(detailSummary, style = MaterialTheme.typography.bodySmall)
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showStemQualityDialog = false }) { Text("Đóng") }
                },
            )
        } ?: run { showStemQualityDialog = false }
    }

    if (showPresetPickerDialog) {
        AlertDialog(
            onDismissRequest = { showPresetPickerDialog = false },
            title = { Text("Chọn Preset") },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Chạm để áp dụng · Nhấn giữ vào tên để đổi tên, xóa, xuất hoặc nhập",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    presets.forEach { preset ->
                        val isSelected = preset.id == selectedPresetId
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = if (isSelected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics { selected = isSelected }
                                .combinedClickable(
                                    onClickLabel = "Áp dụng preset ${preset.name}",
                                    onLongClickLabel = "Tùy chọn đổi tên, xóa, xuất, nhập cho ${preset.name}",
                                    onClick = {
                                        selectedPresetId = preset.id
                                        updateConfig(preset.applyTo(config), preservePreset = true)
                                        showPresetPickerDialog = false
                                    },
                                    onLongClick = {
                                        actionTargetPreset = preset
                                    },
                                ),
                        ) {
                            Text(
                                text = preset.name,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            )
                        }
                    }
                    if (presets.isEmpty()) {
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    val restored = withContext(Dispatchers.IO) { SoundstagePresetStore.restoreDefaults(context) }
                                    vm.setPresets(restored)
                                    Toast.makeText(context, "Đã khôi phục Preset mặc định", Toast.LENGTH_SHORT).show()
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Khôi phục danh sách mặc định")
                        }
                    }
                    FilledTonalButton(
                        onClick = {
                            newPresetNameInput = ""
                            showAddPresetDialog = true
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("+ Thêm mới")
                    }
                    OutlinedButton(
                        onClick = {
                            showPresetPickerDialog = false
                            importPresetLauncher.launch(arrayOf("application/json", "text/*", "*/*"))
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Nhập Preset từ tệp (.json)")
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showPresetPickerDialog = false }) {
                    Text("Đóng")
                }
            },
        )
    }

    if (showAddPresetDialog) {
        AlertDialog(
            onDismissRequest = { showAddPresetDialog = false },
            title = { Text("Thêm Preset mới") },
            text = {
                OutlinedTextField(
                    value = newPresetNameInput,
                    onValueChange = { newPresetNameInput = it },
                    label = { Text("Tên Preset") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "Nhập tên Preset mới" },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val nameSnapshot = newPresetNameInput
                        val cfgSnapshot = config
                        scope.launch {
                            runCatching {
                                withContext(Dispatchers.IO) {
                                    SoundstagePresetStore.addPreset(context, nameSnapshot, cfgSnapshot)
                                }
                            }
                                .onSuccess { (created, updatedList) ->
                                    vm.setPresets(updatedList)
                                    selectedPresetId = created.id
                                    showAddPresetDialog = false
                                    showPresetPickerDialog = false
                                    Toast.makeText(context, "Đã lưu preset ${created.name}", Toast.LENGTH_SHORT).show()
                                }
                                .onFailure { err ->
                                    Toast.makeText(context, err.message ?: "Tên không hợp lệ", Toast.LENGTH_SHORT).show()
                                }
                        }
                    },
                ) {
                    Text("OK")
                }
            },
            dismissButton = {
                TextButton(onClick = { showAddPresetDialog = false }) {
                    Text("Hủy")
                }
            },
        )
    }

    actionTargetPreset?.let { target ->
        AlertDialog(
            onDismissRequest = { actionTargetPreset = null },
            title = { Text(target.name) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            actionTargetPreset = null
                            renameTargetPreset = target
                            renamePresetInput = target.name
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Đổi tên")
                    }
                    OutlinedButton(
                        onClick = {
                            actionTargetPreset = null
                            confirmDeletePreset = target
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Xóa")
                    }
                    OutlinedButton(
                        onClick = {
                            actionTargetPreset = null
                            pendingExportPreset = target
                            val safeName = target.name.replace(Regex("[^\\p{L}\\p{N}_-]+"), "_").trim('_').ifBlank { "preset_3d" }
                            exportPresetLauncher.launch("$safeName.json")
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Xuất")
                    }
                    OutlinedButton(
                        onClick = {
                            actionTargetPreset = null
                            showPresetPickerDialog = false
                            importPresetLauncher.launch(arrayOf("application/json", "text/*", "*/*"))
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Nhập")
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { actionTargetPreset = null }) {
                    Text("Hủy")
                }
            },
        )
    }

    renameTargetPreset?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTargetPreset = null },
            title = { Text("Đổi tên Preset") },
            text = {
                OutlinedTextField(
                    value = renamePresetInput,
                    onValueChange = { renamePresetInput = it },
                    label = { Text("Tên mới") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "Nhập tên mới" },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val nameSnapshot = renamePresetInput
                        scope.launch {
                            runCatching {
                                withContext(Dispatchers.IO) {
                                    SoundstagePresetStore.renamePreset(context, target.id, nameSnapshot)
                                }
                            }
                                .onSuccess { updatedList ->
                                    vm.setPresets(updatedList)
                                    renameTargetPreset = null
                                    Toast.makeText(context, "Đã đổi tên preset", Toast.LENGTH_SHORT).show()
                                }
                                .onFailure { err ->
                                    Toast.makeText(context, err.message ?: "Tên không hợp lệ", Toast.LENGTH_SHORT).show()
                                }
                        }
                    },
                ) {
                    Text("OK")
                }
            },
            dismissButton = {
                TextButton(onClick = { renameTargetPreset = null }) {
                    Text("Hủy")
                }
            },
        )
    }

    if (showBrirPickerDialog) {
        AlertDialog(
            onDismissRequest = { showBrirPickerDialog = false },
            title = { Text("Chọn phòng đo thật (BRIR)") },
            text = {
                Column(
                    modifier = Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Chạm để áp dụng · Nhấn giữ vào tên để đổi tên, xóa, xuất hoặc nhập",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                    val effectiveRoomId = config.selectedBrirRoomId
                        ?: if (config.brirPreset == BundledBrirPreset.NONE) brirRooms.firstOrNull()?.id
                        else brirRooms.firstOrNull { it.assetFileName != null && it.assetFileName == config.brirPreset.assetFileName }?.id
                    brirRooms.forEach { room ->
                        val isSelected = room.id == effectiveRoomId
                        Surface(
                            shape = MaterialTheme.shapes.medium,
                            color = if (isSelected) MaterialTheme.colorScheme.secondaryContainer else MaterialTheme.colorScheme.surfaceContainerLow,
                            modifier = Modifier
                                .fillMaxWidth()
                                .semantics { selected = isSelected }
                                .combinedClickable(
                                    onClickLabel = "Chọn phòng BRIR ${room.name}",
                                    onLongClickLabel = "Tùy chọn đổi tên, xóa, xuất, nhập cho ${room.name}",
                                    onClick = {
                                        updateConfig(
                                            config.copy(
                                                mode = SoundstageMode.BRIR_ROOM,
                                                selectedBrirRoomId = room.id,
                                            ),
                                        )
                                        showBrirPickerDialog = false
                                    },
                                    onLongClick = {
                                        actionTargetBrir = room
                                    },
                                ),
                        ) {
                            Text(
                                text = room.name,
                                fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Normal,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                            )
                        }
                    }
                    if (brirRooms.isEmpty()) {
                        OutlinedButton(
                            onClick = {
                                scope.launch {
                                    val restored = withContext(Dispatchers.IO) { BrirRoomStore.restoreDefaults(context) }
                                    vm.setBrirRooms(restored)
                                    updateConfig(config.copy(selectedBrirRoomId = restored.firstOrNull()?.id))
                                    Toast.makeText(context, "Đã khôi phục danh sách phòng BRIR mặc định", Toast.LENGTH_SHORT).show()
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Text("Khôi phục danh sách mặc định")
                        }
                    }
                    FilledTonalButton(
                        onClick = {
                            newBrirNameInput = ""
                            pendingAddBrirTempFile?.delete()
                            pendingAddBrirTempFile = null
                            showAddBrirDialog = true
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("+ Thêm mới")
                    }
                    OutlinedButton(
                        onClick = {
                            showBrirPickerDialog = false
                            importBrirLauncher.launch(arrayOf("audio/*", "*/*"))
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Nhập phòng BRIR (.wav/.irs)")
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { showBrirPickerDialog = false }) {
                    Text("Đóng")
                }
            },
        )
    }

    if (showAddBrirDialog) {
        AlertDialog(
            onDismissRequest = {
                pendingAddBrirTempFile?.delete()
                pendingAddBrirTempFile = null
                showAddBrirDialog = false
            },
            title = { Text("Thêm phòng BRIR mới") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    OutlinedTextField(
                        value = newBrirNameInput,
                        onValueChange = { newBrirNameInput = it },
                        label = { Text("Tên phòng BRIR") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedButton(
                        onClick = { addBrirFilePicker.launch(arrayOf("audio/*", "*/*")) },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text(
                            if (pendingAddBrirTempFile == null) {
                                "Chọn tệp BRIR (.wav/.irs — hỗ trợ 2/4/14/16 kênh)"
                            } else {
                                "Đã chọn tệp (.$pendingAddBrirExt) · Chạm để đổi"
                            },
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val temp = pendingAddBrirTempFile
                        if (temp == null || !temp.isFile) {
                            Toast.makeText(context, "Vui lòng chọn tệp BRIR (.wav/.irs)", Toast.LENGTH_SHORT).show()
                            return@TextButton
                        }
                        val nameSnapshot = newBrirNameInput
                        val extSnapshot = pendingAddBrirExt
                        scope.launch {
                            runCatching {
                                withContext(Dispatchers.IO) {
                                    BrirRoomStore.addRoom(context, nameSnapshot, temp, extSnapshot)
                                }
                            }
                                .onSuccess { (created, updatedList) ->
                                    temp.delete()
                                    pendingAddBrirTempFile = null
                                    vm.setBrirRooms(updatedList)
                                    updateConfig(
                                        config.copy(
                                            mode = SoundstageMode.BRIR_ROOM,
                                            selectedBrirRoomId = created.id,
                                        ),
                                    )
                                    showAddBrirDialog = false
                                    showBrirPickerDialog = false
                                    Toast.makeText(context, "Đã thêm phòng ${created.name}", Toast.LENGTH_SHORT).show()
                                }
                                .onFailure { err ->
                                    Toast.makeText(context, err.message ?: "Không thể thêm phòng BRIR", Toast.LENGTH_SHORT).show()
                                }
                        }
                    },
                ) {
                    Text("OK")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        pendingAddBrirTempFile?.delete()
                        pendingAddBrirTempFile = null
                        showAddBrirDialog = false
                    },
                ) {
                    Text("Hủy")
                }
            },
        )
    }

    actionTargetBrir?.let { target ->
        AlertDialog(
            onDismissRequest = { actionTargetBrir = null },
            title = { Text(target.name) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(
                        onClick = {
                            actionTargetBrir = null
                            renameTargetBrir = target
                            renameBrirInput = target.name
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Đổi tên")
                    }
                    OutlinedButton(
                        onClick = {
                            actionTargetBrir = null
                            confirmDeleteBrir = target
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Xóa")
                    }
                    OutlinedButton(
                        onClick = {
                            actionTargetBrir = null
                            pendingExportBrir = target
                            val safeName = target.name.replace(Regex("[^\\p{L}\\p{N}_-]+"), "_").trim('_').ifBlank { "phong_brir" }
                            val ext = BrirRoomStore.exportExtension(target)
                            exportBrirLauncher.launch("$safeName.$ext")
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Xuất")
                    }
                    OutlinedButton(
                        onClick = {
                            actionTargetBrir = null
                            showBrirPickerDialog = false
                            importBrirLauncher.launch(arrayOf("audio/*", "*/*"))
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Nhập")
                    }
                }
            },
            confirmButton = {},
            dismissButton = {
                TextButton(onClick = { actionTargetBrir = null }) {
                    Text("Hủy")
                }
            },
        )
    }

    renameTargetBrir?.let { target ->
        AlertDialog(
            onDismissRequest = { renameTargetBrir = null },
            title = { Text("Đổi tên phòng BRIR") },
            text = {
                OutlinedTextField(
                    value = renameBrirInput,
                    onValueChange = { renameBrirInput = it },
                    label = { Text("Tên mới") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .semantics { contentDescription = "Nhập tên mới" },
                )
            },
            confirmButton = {
                TextButton(
                    onClick = {
                        val nameSnapshot = renameBrirInput
                        scope.launch {
                            runCatching {
                                withContext(Dispatchers.IO) {
                                    BrirRoomStore.renameRoom(context, target.id, nameSnapshot)
                                }
                            }
                                .onSuccess { updatedList ->
                                    vm.setBrirRooms(updatedList)
                                    renameTargetBrir = null
                                    Toast.makeText(context, "Đã đổi tên phòng BRIR", Toast.LENGTH_SHORT).show()
                                }
                                .onFailure { err ->
                                    Toast.makeText(context, err.message ?: "Tên không hợp lệ", Toast.LENGTH_SHORT).show()
                                }
                        }
                    },
                ) {
                    Text("OK")
                }
            },
            dismissButton = {
                TextButton(onClick = { renameTargetBrir = null }) {
                    Text("Hủy")
                }
            },
        )
    }

    confirmDeletePreset?.let { target ->
        AlertDialog(
            onDismissRequest = { confirmDeletePreset = null },
            title = { Text("Xác nhận xóa Preset") },
            text = { Text("Bạn có chắc muốn xóa preset \"${target.name}\" không?") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDeletePreset = null
                        scope.launch {
                            val updated = withContext(Dispatchers.IO) {
                                SoundstagePresetStore.deletePreset(context, target.id)
                            }
                            vm.setPresets(updated)
                            if (selectedPresetId == target.id) selectedPresetId = null
                            Toast.makeText(context, "Đã xóa ${target.name}", Toast.LENGTH_SHORT).show()
                        }
                    },
                ) {
                    Text("Xóa")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeletePreset = null }) {
                    Text("Hủy")
                }
            },
        )
    }

    confirmDeleteBrir?.let { target ->
        AlertDialog(
            onDismissRequest = { confirmDeleteBrir = null },
            title = { Text("Xác nhận xóa phòng BRIR") },
            text = { Text("Bạn có chắc muốn xóa phòng \"${target.name}\" không?") },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmDeleteBrir = null
                        scope.launch {
                            val updated = withContext(Dispatchers.IO) {
                                BrirRoomStore.deleteRoom(context, target.id)
                            }
                            vm.setBrirRooms(updated)
                            if (config.selectedBrirRoomId == target.id) {
                                updateConfig(config.copy(selectedBrirRoomId = updated.firstOrNull()?.id))
                            }
                            Toast.makeText(context, "Đã xóa ${target.name}", Toast.LENGTH_SHORT).show()
                        }
                    },
                ) {
                    Text("Xóa")
                }
            },
            dismissButton = {
                TextButton(onClick = { confirmDeleteBrir = null }) {
                    Text("Hủy")
                }
            },
        )
    }
}

@Composable
private fun SpatialPlaybackCard(
    useMultiPlayer: Boolean,
    activePlaying: Boolean,
    activeDurMs: Long,
    enabled3d: Boolean,
    player: ExoPlayer,
    multiPlayer: MultiLayerAudioPlayer,
    onTogglePlay: () -> Unit,
    onToggle3d: (Boolean) -> Unit,
) {
    val multiPosMs by multiPlayer.positionMs.collectAsStateWithLifecycle()
    var exoPosMs by remember(player) { mutableLongStateOf(player.currentPosition.coerceAtLeast(0L)) }
    var isSeeking by remember { mutableStateOf(false) }
    var seekDragMs by remember { mutableLongStateOf(0L) }

    LaunchedEffect(activePlaying, useMultiPlayer) {
        if (!useMultiPlayer) {
            exoPosMs = player.currentPosition.coerceAtLeast(0L)
            while (activePlaying) {
                if (!isSeeking) {
                    exoPosMs = player.currentPosition.coerceAtLeast(0L)
                }
                delay(200L)
            }
        }
    }

    val livePosMs = if (useMultiPlayer) multiPosMs else exoPosMs
    val displayPosMs = if (isSeeking) seekDragMs else livePosMs

    ToolSectionCard(title = "Nghe trực tiếp") {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                IconButton(onClick = onTogglePlay) {
                    Icon(
                        imageVector = if (activePlaying) Icons.Default.Pause else Icons.Default.PlayArrow,
                        contentDescription = if (activePlaying) "Tạm dừng" else "Phát",
                    )
                }
                Text(
                    text = "${formatTimeMs(displayPosMs)} / ${formatTimeMs(activeDurMs)}",
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.clearAndSetSemantics { },
                )
            }
            Row(
                modifier = Modifier
                    .toggleable(
                        value = enabled3d,
                        role = Role.Switch,
                        onValueChange = onToggle3d,
                    )
                    .semantics(mergeDescendants = true) {
                        contentDescription = "Không gian 3D"
                        stateDescription = if (enabled3d) "Đang bật" else "Đang tắt"
                    },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                Text("3D", fontWeight = FontWeight.SemiBold)
                Switch(
                    checked = enabled3d,
                    onCheckedChange = null,
                )
            }
        }
        Slider(
            value = if (activeDurMs > 0L) displayPosMs.toFloat().coerceIn(0f, activeDurMs.toFloat()) else 0f,
            onValueChange = { target ->
                isSeeking = true
                seekDragMs = target.toLong()
            },
            onValueChangeFinished = {
                val target = seekDragMs
                isSeeking = false
                if (useMultiPlayer) {
                    multiPlayer.seekTo(target)
                } else {
                    exoPosMs = target
                    player.seekTo(target)
                }
            },
            valueRange = 0f..(activeDurMs.coerceAtLeast(1L).toFloat()),
            modifier = Modifier.fillMaxWidth().semantics {
                contentDescription = "Vị trí phát"
                stateDescription = "${formatTimeMs(displayPosMs)} trên ${formatTimeMs(activeDurMs)}"
            },
        )
    }
}

private fun formatSignedDeg(deg: Float): String {
    val rounded = deg.roundToInt()
    return if (rounded > 0) "+${rounded}°" else "${rounded}°"
}

private fun formatSignedDb(db: Float): String {
    val rounded = (db * 2f).roundToInt() / 2f
    return if (rounded > 0f) String.format(Locale.US, "+%.1f dB", rounded)
    else String.format(Locale.US, "%.1f dB", rounded)
}

private fun formatTimeMs(ms: Long): String {
    val totalSeconds = (ms / 1000L).coerceAtLeast(0L)
    val minutes = totalSeconds / 60L
    val seconds = totalSeconds % 60L
    return String.format(Locale.US, "%02d:%02d", minutes, seconds)
}
