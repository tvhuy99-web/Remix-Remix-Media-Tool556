package com.aistudio.mediatool.ui.screens

import android.app.Application
import android.content.Context
import androidx.annotation.OptIn as AndroidxOptIn
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.audio.AudioSink
import androidx.media3.exoplayer.audio.DefaultAudioSink
import com.aistudio.mediatool.core.media.MediaEngine
import com.aistudio.mediatool.core.ml.StemEngineRouter
import com.aistudio.mediatool.core.spatial.BrirAssetStore
import com.aistudio.mediatool.core.spatial.BrirRoomStore
import com.aistudio.mediatool.core.spatial.HeadTrackingController
import com.aistudio.mediatool.core.spatial.MultiLayerAudioPlayer
import com.aistudio.mediatool.core.spatial.SavedBrirRoom
import com.aistudio.mediatool.core.spatial.SavedSoundstagePreset
import com.aistudio.mediatool.core.spatial.SoundstageConfig
import com.aistudio.mediatool.core.spatial.SoundstageExporter
import com.aistudio.mediatool.core.spatial.SoundstageLayer
import com.aistudio.mediatool.core.spatial.SoundstagePreferences
import com.aistudio.mediatool.core.spatial.SoundstagePresetStore
import com.aistudio.mediatool.core.spatial.SoundstageSpeakerSlot
import com.aistudio.mediatool.core.spatial.SpatialAudioProcessor
import com.aistudio.mediatool.core.spatial.SpatialFloatAudioSink
import com.aistudio.mediatool.core.spatial.SpatialDecodeOnlyAudioSink
import androidx.media3.common.PlaybackException
import com.aistudio.mediatool.BuildConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Holds players, audio processors, long-running jobs, and persistent UI state for
 * [SpatialSoundstageScreen] so playback, separation, export, and speaker slots survive
 * configuration changes without leaking resources or running disk I/O on the Main thread.
 */
@AndroidxOptIn(UnstableApi::class)
class SpatialSoundstageViewModel(application: Application) : AndroidViewModel(application) {
    private val appContext: Context = application.applicationContext

    val mediaEngine = MediaEngine(appContext)
    val exporter = SoundstageExporter(appContext, mediaEngine)

    private val _toastMessages = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val toastMessages: SharedFlow<String> = _toastMessages.asSharedFlow()

    private val _config = MutableStateFlow(SoundstagePreferences.load(appContext))
    val config: StateFlow<SoundstageConfig> = _config.asStateFlow()

    val spatialProcessor = SpatialAudioProcessor(appContext, _config.value,
        onRequiredHrtfError = { errMsg -> pauseForRequiredHrtfError(errMsg) }) { errMsg ->
        _toastMessages.tryEmit(errMsg)
    }

    private fun pauseForRequiredHrtfError(message: String) {
        viewModelScope.launch {
            player.pause()
            _toastMessages.tryEmit("Không phát bằng HRTF/BRIR khác: $message")
        }
    }
    val multiPlayer = MultiLayerAudioPlayer(appContext, _config.value) { errMsg ->
        _toastMessages.tryEmit(errMsg)
    }
    val headTracker = HeadTrackingController(appContext) { yawDeg, pitchDeg ->
        spatialProcessor.updateListenerOrientation(yawDeg, pitchDeg)
        multiPlayer.updateListenerOrientation(yawDeg, pitchDeg)
    }

    private val _exoPlaying = MutableStateFlow(false)
    val exoPlaying: StateFlow<Boolean> = _exoPlaying.asStateFlow()

    private val _exoDurMs = MutableStateFlow(0L)
    val exoDurMs: StateFlow<Long> = _exoDurMs.asStateFlow()

    val player: ExoPlayer = run {
        val renderersFactory = object : DefaultRenderersFactory(appContext) {
            override fun buildAudioSink(
                context: Context,
                enableFloatOutput: Boolean,
                enableAudioTrackPlaybackParams: Boolean,
            ): AudioSink {
                if (BuildConfig.SPATIAL_FLOAT_PREVIEW) {
                    val floatSink = DefaultAudioSink.Builder(context)
                        .setEnableFloatOutput(true)
                        // Float32 cannot use Media3's 16-bit Sonic processor.
                        .setEnableAudioTrackPlaybackParams(true)
                        .build()
                    return SpatialFloatAudioSink(floatSink, spatialProcessor) { spatialProcessor.drainFullRoomTail = it }
                }
                return SpatialDecodeOnlyAudioSink(DefaultAudioSink.Builder(context)
                    .setEnableFloatOutput(false) // Compatibility path retains the spatial processor.
                    .setEnableAudioTrackPlaybackParams(enableAudioTrackPlaybackParams)
                    .setAudioProcessors(arrayOf(spatialProcessor))
                    .build())
            }
        }
        val mediaAudioAttributes = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
            // Our custom AudioProcessor already outputs binaural stereo.
            .setSpatializationBehavior(C.SPATIALIZATION_BEHAVIOR_NEVER)
            .build()
        ExoPlayer.Builder(appContext, renderersFactory)
            .setAudioAttributes(mediaAudioAttributes, /* handleAudioFocus = */ true)
            .setHandleAudioBecomingNoisy(true)
            .build()
            .apply {
            addAnalyticsListener(object : AnalyticsListener {
                override fun onAudioUnderrun(eventTime: AnalyticsListener.EventTime, bufferSize: Int, bufferSizeMs: Long, elapsedSinceLastFeedMs: Long) {
                    spatialProcessor.recordAudioUnderrun()
                }
            })
            addListener(object : Player.Listener {
                override fun onPlayerError(error: PlaybackException) {
                    _toastMessages.tryEmit("Không thể phát Không gian 3D: " + (error.cause?.message ?: error.message ?: error.errorCodeName))
                }

                override fun onIsPlayingChanged(playing: Boolean) {
                    _exoPlaying.value = playing
                }

                override fun onPlaybackStateChanged(playbackState: Int) {
                    if (playbackState == Player.STATE_READY) {
                        _exoDurMs.value = duration.coerceAtLeast(0L)
                    } else if (playbackState == Player.STATE_ENDED) {
                        _exoPlaying.value = false
                        seekTo(0L)
                        pause()
                    }
                }
            })
        }
    }

    private val _presets = MutableStateFlow<List<SavedSoundstagePreset>>(emptyList())
    val presets: StateFlow<List<SavedSoundstagePreset>> = _presets.asStateFlow()

    private val _brirRooms = MutableStateFlow<List<SavedBrirRoom>>(emptyList())
    val brirRooms: StateFlow<List<SavedBrirRoom>> = _brirRooms.asStateFlow()

    data class LoadedStemSource(val name: String, val videoUriText: String? = null)
    val loadedStemSource = MutableStateFlow<LoadedStemSource?>(null)
    val loadedLayers = MutableStateFlow<List<SoundstageLayer>>(emptyList())
    val selectedLayer = MutableStateFlow(SoundstageLayer.VOCALS)
    val speakerSlots = MutableStateFlow<List<SoundstageSpeakerSlot>>(emptyList())
    val selectedSpeakerIndex = MutableStateFlow(0)
    val isLoadingSpeakers = MutableStateFlow(false)
    val isSeparating = MutableStateFlow(false)
    val separationProgress = MutableStateFlow(0f)
    val isExporting = MutableStateFlow(false)
    val exportProgress = MutableStateFlow(0f)

    var lastPreparedUriText: String? = null
    var separationJob: Job? = null
    var activeSeparator: StemEngineRouter? = null
    var exportJob: Job? = null
    var speakerLoadJob: Job? = null
    var stemLoadJob: Job? = null
    private var prefsSaveJob: Job? = null

    init {
        viewModelScope.launch(Dispatchers.IO) {
            BrirAssetStore.cleanOrphanedSpatialCaches(appContext)
            _presets.value = SoundstagePresetStore.loadAll(appContext)
            _brirRooms.value = BrirRoomStore.loadAll(appContext)
        }
    }

    fun updateConfig(next: SoundstageConfig) {
        val normalized = next.normalized()
        _config.value = normalized
        spatialProcessor.updateConfig(normalized)
        multiPlayer.updateConfig(normalized)
        prefsSaveJob?.cancel()
        prefsSaveJob = viewModelScope.launch(Dispatchers.IO) {
            delay(250L)
            SoundstagePreferences.save(appContext, normalized)
        }
    }

    fun setPresets(list: List<SavedSoundstagePreset>) {
        _presets.value = list
    }

    fun setBrirRooms(list: List<SavedBrirRoom>) {
        _brirRooms.value = list
    }

    fun runStoreIo(block: suspend () -> Unit) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { block() }
        }
    }

    override fun onCleared() {
        super.onCleared()
        prefsSaveJob?.cancel()
        SoundstagePreferences.save(appContext, _config.value)
        headTracker.stop()
        activeSeparator?.cancel()
        separationJob?.cancel()
        speakerLoadJob?.cancel()
        stemLoadJob?.cancel()
        exportJob?.cancel()
        exporter.cancel()
        multiPlayer.release()
        player.release()
        spatialProcessor.release()
    }
}
