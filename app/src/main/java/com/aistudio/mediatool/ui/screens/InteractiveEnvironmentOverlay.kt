package com.aistudio.mediatool.ui.screens

import android.content.Context
import androidx.activity.result.contract.ActivityResultContracts
import com.aistudio.mediatool.core.spatial.environment.EnvironmentFileBrowser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import android.net.Uri
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.speech.tts.TextToSpeech
import android.view.accessibility.AccessibilityManager
import android.widget.Toast
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.TextButton
import androidx.compose.ui.semantics.contentDescription
import com.aistudio.mediatool.core.FileExportManager
import com.aistudio.mediatool.core.SettingsManager
import com.aistudio.mediatool.core.spatial.environment.EnvironmentAudioExporter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import com.aistudio.mediatool.core.DocumentUtils
import com.aistudio.mediatool.core.GetContentWithMimeTypes
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import com.aistudio.mediatool.core.spatial.environment.AcousticMaterialPreset
import com.aistudio.mediatool.core.spatial.environment.EnvironmentSoundEffects
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.aistudio.mediatool.core.spatial.HeadTrackingController
import com.aistudio.mediatool.core.spatial.HeadphoneEqParser
import com.aistudio.mediatool.core.spatial.HeadphoneEqPreset
import com.aistudio.mediatool.core.spatial.HeadphoneEqProfile
import com.aistudio.mediatool.core.spatial.HrtfLibrary
import com.aistudio.mediatool.core.spatial.HrtfSelection
import com.aistudio.mediatool.core.spatial.environment.EnvironmentRoomPreferences
import com.aistudio.mediatool.core.spatial.environment.EnvironmentRoomUserSettings
import com.aistudio.mediatool.core.spatial.environment.EnvironmentPlaybackBuffer
import com.aistudio.mediatool.core.spatial.environment.EnvironmentAudioPlayer
import com.aistudio.mediatool.core.spatial.environment.EnvironmentGesture
import com.aistudio.mediatool.core.spatial.environment.EnvironmentGestureBindingsStore
import com.aistudio.mediatool.core.spatial.environment.EnvironmentGestureClassifier
import com.aistudio.mediatool.core.spatial.environment.EnvironmentGestureId
import com.aistudio.mediatool.core.spatial.environment.EnvironmentRoomAction
import com.aistudio.mediatool.core.spatial.environment.EnvironmentQualityTier
import com.aistudio.mediatool.core.spatial.environment.EnvironmentSimulationOptions
import com.aistudio.mediatool.core.spatial.environment.GesturePoint
import com.aistudio.mediatool.core.spatial.environment.ListenerPose
import com.aistudio.mediatool.core.spatial.environment.RoomDimensions
import com.aistudio.mediatool.core.spatial.environment.SavedEnvironmentPreset
import com.aistudio.mediatool.core.spatial.environment.findCollidingWallObstacleSegment
import com.aistudio.mediatool.core.spatial.environment.findSafeListenerSpawnPose
import com.aistudio.mediatool.core.spatial.environment.findSafeStandPoseNearSource
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.launch

private class HeadOrientationRef {
    @Volatile var yawDeg: Float = 0f
    @Volatile var pitchDeg: Float = 0f
    var lastUiYawDeg: Float = 0f
    var lastUiUpdateMs: Long = 0L
}

private enum class EnvironmentMenuState {
    ROOM,
    SPEAKER_LIST,
    SPEAKER_DETAIL,
    ENVIRONMENT_SETTINGS,
    FILE_BROWSER,
    ADD_MODE_MENU,
    SAVE_MENU,
    GESTURE_GUIDE,
    GESTURE_REBIND,
}

private enum class AddSpeakerModeOption(val labelVi: String) {
    MONO("Loa đơn Mono"),
    STEREO_PAIR("Cặp loa Stereo"),
}

private enum class EnvironmentSettingItem(val titleVi: String) {
    REFLECTIONS_MIX("Độ vang phòng"),
    DIRECT_MIX("Âm trực tiếp"),
    MOVEMENT_MODE("Kiểu di chuyển"),
    HEAD_TRACKING("Xoay theo điện thoại"),
    RECENTER_HEAD_TRACKING("Căn giữa góc xoay"),
    HRTF("HRTF"),
    HEADPHONE_EQ("Bù tai nghe"),
    LIVE_QUALITY("Chất lượng"),
    IR_DURATION("Thời lượng phản xạ"),
    PLAYBACK_BUFFER("Bộ đệm phát"),
    SIMULATION_THREADS("Luồng mô phỏng"),
    DSP_THREADS("Luồng xử lý DSP Ultra"),
    DOPPLER("Doppler"),
}

private enum class SaveMenuOption(val labelVi: String) {
    QUICK_SAVE("Lưu"),
    MANUAL_NAME("Nhập thủ công"),
    CANCEL("Hủy"),
}

private enum class SpeakerControlItem(val titleVi: String) {
    PLAY_PAUSE("Phát hoặc tạm dừng riêng"),
    SEEK("Tua thời gian"),
    LOOP("Lặp lại"),
    VOLUME("Âm lượng"),
    MUTE("Tắt tiếng"),
    SOLO("Nghe riêng"),
    SOURCE_WIDTH("Độ rộng nguồn âm"),
    DIRECTIVITY("Tính định hướng của loa"),
    SPEAKER_YAW("Hướng quay mặt loa"),
    TELEMETRY("Thông tin âm học"),
    MOVE_SPEAKER_HERE("Đặt loa tại vị trí của tôi"),
    TELEPORT_TO_SPEAKER("Đi tới vị trí loa này"),
    DELETE_SPEAKER("Xóa loa này"),
}

/**
 * Full-screen eyes-free interactive 3D Acoustic Environment (Stage 2).
 *
 * Room controls:
 * - 1-finger double tap: Play / Pause all speakers.
 * - 2-finger double tap: Open per-speaker control menu.
 * - 1-finger swipes: North/South/West/East, Z up/down, coordinates, room overview, step size, exit.
 * - 2-finger swipes: Add speaker (up), Pick up/Place speaker (down), Turn head (left/right).
 *
 * Speaker menu controls:
 * - Swipe Left/Right (1 finger): Browse speakers or browse focused speaker's controls.
 * - Swipe Up/Down (1 finger): Adjust ONLY the currently focused control (seek, volume, width, etc.).
 * - 1-finger double tap: Select speaker or trigger focused toggle/action.
 * - Swipe Down then Left (↓←) or 2-finger double tap: Return directly to the room.
 */
@Composable
fun InteractiveEnvironmentOverlay(
    preset: SavedEnvironmentPreset,
    sofaHrtfPath: String? = null,
    headphoneEq: HeadphoneEqProfile? = null,
    headphoneEqPreset: HeadphoneEqPreset = HeadphoneEqPreset.OFF,
    customEqPath: String? = null,
    exportFormat: com.aistudio.mediatool.core.spatial.SoundstageExportFormat = com.aistudio.mediatool.core.spatial.SoundstageExportFormat.DEFAULT,
    onSofaHrtfChanged: (String?) -> Unit = {},
    onHeadphoneEqPresetChanged: (HeadphoneEqPreset) -> Unit = {},
    onExit: () -> Unit,
    hrtfLabel: String? = null,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()

    val safePreset = remember(preset) { preset.normalized() }
    val roomDims = remember(safePreset) { RoomDimensions(safePreset.widthX, safePreset.lengthY, safePreset.heightZ) }

    // Room creation can allocate large native convolution/simulation buffers.
    // Never do it in Compose's main-thread remember calculation.
    val savedRoomSettings = remember { EnvironmentRoomPreferences.load(context) }
    val engineLoad = remember(safePreset.id) {
        mutableStateOf<Result<EnvironmentAudioPlayer>?>(null)
    }
    LaunchedEffect(engineLoad) {
        var owned: EnvironmentAudioPlayer? = null
        try {
            withContext(Dispatchers.IO) {
                owned = EnvironmentAudioPlayer(
                    context = context.applicationContext,
                    initialPreset = safePreset,
                    sofaHrtfPath = sofaHrtfPath,
                    headphoneEq = headphoneEq,
                    initialOptions = savedRoomSettings.simulationOptions,
                    initialPlaybackBuffer = savedRoomSettings.playbackBuffer,
                    simulationWorkerThreads = savedRoomSettings.simulationThreads,
                    dspWorkerThreads = savedRoomSettings.dspThreads,
                )
                check(owned?.isNativeReady == true) { "Không thể nạp HRTF hoặc Steam Audio ở chất lượng đã chọn." }
            }
            engineLoad.value = Result.success(checkNotNull(owned))
            awaitCancellation()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (error: Throwable) {
            engineLoad.value = Result.failure(error)
        } finally {
            // Even if the room is closed during native initialization, the completed
            // engine is disposed exactly once off Main.
            owned?.let { engine ->
                withContext(NonCancellable + Dispatchers.IO) { engine.release() }
            }
        }
    }
    val engineResult = engineLoad.value
    val player = engineResult?.getOrNull()
    if (player == null) {
        Dialog(onDismissRequest = onExit) {
            Surface(shape = MaterialTheme.shapes.large) {
                Column(Modifier.padding(24.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    Text(
                        if (engineResult == null) "Đang chuẩn bị môi trường âm thanh 3D"
                        else "Không thể mở môi trường 3D",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    if (engineResult == null) {
                        LinearProgressIndicator(Modifier.fillMaxWidth())
                    } else {
                        Text(engineResult.exceptionOrNull()?.message ?: "Hãy giải phóng bộ nhớ rồi thử lại.")
                    }
                    TextButton(onClick = onExit) { Text(if (engineResult == null) "Hủy" else "Đóng") }
                }
            }
        }
        return
    }
    val initialHrtfLabel = if (!HrtfSelection.isFile(sofaHrtfPath)) "Steam Audio mặc định"
        else hrtfLabel ?: "SOFA cá nhân"
    var activeSofaPath by remember(safePreset.id) { mutableStateOf(sofaHrtfPath) }
    var activeHrtfLabel by remember(safePreset.id) { mutableStateOf(initialHrtfLabel) }
    var hrtfOptions by remember { mutableStateOf<List<Pair<String?, String>>>(listOf(null to "Steam Audio mặc định")) }
    LaunchedEffect(Unit) {
        val entries = withContext(Dispatchers.IO) { runCatching { HrtfLibrary(context).list() }.getOrDefault(emptyList()) }
        hrtfOptions = listOf<Pair<String?, String>>(null to "Steam Audio mặc định") + entries.map { it.path to it.name }
    }
    var activeEqPreset by remember(safePreset.id) { mutableStateOf(headphoneEqPreset) }
    var activeEqProfile by remember(safePreset.id) {
        mutableStateOf(headphoneEq ?: HeadphoneEqParser.resolve(headphoneEqPreset, customEqPath))
    }
    val sfx = remember { EnvironmentSoundEffects(context) }
    val hostView = LocalView.current
    val floorMat = safePreset.floorMaterial ?: safePreset.defaultMaterial
    val isSoftFloor = !safePreset.hasFloor || floorMat == AcousticMaterialPreset.CARPET || floorMat == AcousticMaterialPreset.HEAVY_CURTAIN || floorMat == AcousticMaterialPreset.ACOUSTIC_FOAM
    val placedDevices by player.placedDevices.collectAsState()
    val isPlaying by player.isPlaying.collectAsState()
    val playbackError by player.playbackError.collectAsState()
    LaunchedEffect(playbackError) {
        playbackError?.let { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
    }
    val performanceWarning by player.performanceWarning.collectAsState()
    LaunchedEffect(performanceWarning) {
        performanceWarning?.let { Toast.makeText(context, it, Toast.LENGTH_LONG).show() }
    }

    val startZ = remember(roomDims) { 1.65f.coerceIn(0.4f, roomDims.heightZ - 0.25f) }
    var listenerPose by remember(safePreset.id) {
        mutableStateOf(findSafeListenerSpawnPose(roomDims, safePreset.walls, startZ))
    }
    var stepMeters by remember { mutableFloatStateOf(savedRoomSettings.stepMeters) }
    var heldDeviceId by remember { mutableStateOf<String?>(null) }
    var lastNearbyDeviceId by remember { mutableStateOf<String?>(null) }
    var isLoadingDevice by remember { mutableStateOf(false) }
    var lastSpokenText by remember { mutableStateOf("") }
    var lastBackPressMs by remember { mutableLongStateOf(0L) }

    var pendingTapFingers by remember { mutableIntStateOf(0) }
    var pendingTapCount by remember { mutableIntStateOf(0) }
    var lastTapTimeMs by remember { mutableLongStateOf(0L) }
    var pendingTapJob by remember { mutableStateOf<Job?>(null) }
    var roomGestureMap by remember { mutableStateOf(EnvironmentGestureBindingsStore.load(context)) }
    var rebindingAction by remember { mutableStateOf<EnvironmentRoomAction?>(null) }

    var showSaveDialog by remember { mutableStateOf(false) }
    var saveFileNameInput by remember { mutableStateOf("") }
    var isExporting by remember { mutableStateOf(false) }
    var exportProgress by remember { mutableFloatStateOf(0f) }
    var exportJob by remember { mutableStateOf<Job?>(null) }
    var exportStopping by remember { mutableStateOf(false) }
    var focusedGestureIdx by remember { mutableIntStateOf(0) }
    var focusedRebindIdx by remember { mutableIntStateOf(0) }
    var showStoragePermissionDialog by remember { mutableStateOf(false) }

    // Internal eyes-free file browser state
    var browserFolderKey by remember { mutableStateOf<String?>(null) }
    var browserTitle by remember { mutableStateOf("Thư mục âm thanh") }
    var browserEntries by remember { mutableStateOf<List<EnvironmentFileBrowser.Entry>>(emptyList()) }
    var focusedBrowserIdx by remember { mutableIntStateOf(0) }

    // Eyes-free 3-option save menu state (Lưu / Nhập thủ công / Hủy)
    var focusedSaveOptionIdx by remember { mutableIntStateOf(0) }
    var pendingAddUri by remember { mutableStateOf<Uri?>(null) }
    var pendingAddName by remember { mutableStateOf("") }
    var focusedAddModeIdx by remember { mutableIntStateOf(0) }

    // Eyes-free per-speaker menu state
    var menuState by remember { mutableStateOf(EnvironmentMenuState.ROOM) }
    var focusedSpeakerListIdx by remember { mutableIntStateOf(0) }
    var selectedSpeakerId by remember { mutableStateOf<String?>(null) }
    var focusedControlIdx by remember { mutableIntStateOf(0) }
    var focusedEnvSettingIdx by remember { mutableIntStateOf(0) }
    var deleteConfirmArmedForId by remember { mutableStateOf<String?>(null) }
    var liveSimOptions by remember { mutableStateOf(player.currentSimulationOptions) }
    var isSwitchingQuality by remember { mutableStateOf(false) }
    var moveRelativeToFacing by remember { mutableStateOf(savedRoomSettings.moveRelativeToFacing) }
    var headTrackingEnabled by remember { mutableStateOf(savedRoomSettings.headTrackingEnabled) }
    var playbackBuffer by remember { mutableStateOf(savedRoomSettings.playbackBuffer) }
    var simulationThreads by remember { mutableIntStateOf(savedRoomSettings.simulationThreads) }
    var dspThreads by remember { mutableIntStateOf(savedRoomSettings.dspThreads) }
    LaunchedEffect(liveSimOptions, moveRelativeToFacing, headTrackingEnabled, stepMeters, playbackBuffer, simulationThreads, dspThreads) {
        withContext(Dispatchers.IO) {
            EnvironmentRoomPreferences.save(
                context,
                EnvironmentRoomUserSettings(
                    simulationOptions = liveSimOptions,
                    moveRelativeToFacing = moveRelativeToFacing,
                    headTrackingEnabled = headTrackingEnabled,
                    stepMeters = stepMeters,
                    playbackBuffer = playbackBuffer,
                    simulationThreads = simulationThreads,
                    dspThreads = dspThreads,
                ),
            )
        }
    }
    val headOrientationRef = remember { HeadOrientationRef() }
    var uiHeadYawDeg by remember { mutableFloatStateOf(0f) }

    fun effectiveListenerPose(
        base: ListenerPose = listenerPose,
        hYaw: Float = if (headTrackingEnabled) headOrientationRef.yawDeg else 0f,
        hPitch: Float = if (headTrackingEnabled) headOrientationRef.pitchDeg else 0f,
    ): ListenerPose = base.copy(
        yawDeg = ((base.yawDeg + hYaw) + 540f) % 360f - 180f,
        pitchDeg = hPitch.coerceIn(-85f, 85f),
    )

    fun positionInFrontOf(pose: ListenerPose, distanceM: Float): Triple<Float, Float, Float> {
        val yawRad = Math.toRadians(pose.yawDeg.toDouble())
        val fwdX = sin(yawRad).toFloat()
        val fwdY = cos(yawRad).toFloat()
        val halfX = roomDims.widthX * 0.48f
        val halfY = roomDims.lengthY * 0.48f
        val targetX = (pose.x + fwdX * distanceM).coerceIn(-halfX, halfX)
        val targetY = (pose.y + fwdY * distanceM).coerceIn(-halfY, halfY)
        val targetZ = pose.z.coerceIn(0.15f, roomDims.heightZ - 0.15f)
        val blocked = findCollidingWallObstacleSegment(
            walls = safePreset.walls,
            fromX = pose.x,
            fromY = pose.y,
            fromZ = pose.z,
            toX = targetX,
            toY = targetY,
            toZ = targetZ,
            listenerRadiusM = 0.12f,
        )
        return if (blocked != null) {
            Triple(pose.x, pose.y, targetZ)
        } else {
            Triple(targetX, targetY, targetZ)
        }
    }

    fun syncHeldSpeakerWithPose(pose: ListenerPose) {
        val heldId = heldDeviceId ?: return
        val (hx, hy, hz) = positionInFrontOf(pose, 0.4f)
        player.moveDevice(heldId, hx, hy, hz)
    }

    val headTracker = remember(player) {
        HeadTrackingController(context) { yawDeg, pitchDeg ->
            headOrientationRef.yawDeg = yawDeg
            headOrientationRef.pitchDeg = pitchDeg
            player.updateListenerPose(
                listenerPose.copy(
                    yawDeg = ((listenerPose.yawDeg + yawDeg) + 540f) % 360f - 180f,
                    pitchDeg = pitchDeg.coerceIn(-85f, 85f),
                ),
            )
            if (menuState == EnvironmentMenuState.ROOM) {
                val nowMs = System.currentTimeMillis()
                if (nowMs - headOrientationRef.lastUiUpdateMs >= 50L &&
                    abs(yawDeg - headOrientationRef.lastUiYawDeg) >= 1.5f
                ) {
                    headOrientationRef.lastUiUpdateMs = nowMs
                    headOrientationRef.lastUiYawDeg = yawDeg
                    uiHeadYawDeg = yawDeg
                }
            }
        }
    }

    val accessibilityManager = remember {
        context.getSystemService(Context.ACCESSIBILITY_SERVICE) as? AccessibilityManager
    }
    var touchExplorationEnabled by remember {
        mutableStateOf(accessibilityManager?.isTouchExplorationEnabled == true)
    }
    var announcedWelcome by remember { mutableStateOf(false) }

    var ttsReady by remember { mutableStateOf(false) }
    val tts = remember {
        var engine: TextToSpeech? = null
        engine = TextToSpeech(context.applicationContext) { status ->
            if (status == TextToSpeech.SUCCESS) {
                val viLocale = Locale("vi", "VN")
                val res = engine?.setLanguage(viLocale)
                if (res == TextToSpeech.LANG_MISSING_DATA || res == TextToSpeech.LANG_NOT_SUPPORTED) {
                    engine?.setLanguage(Locale.getDefault())
                }
                ttsReady = true
            }
        }
        engine
    }

    fun speak(message: String) {
        lastSpokenText = message
        if (ttsReady && !touchExplorationEnabled) {
            tts.speak(message, TextToSpeech.QUEUE_FLUSH, null, "env_${System.nanoTime()}")
        }
    }

    fun vibrate(durationMs: Long, amplitude: Int = 140) {
        runCatching {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                (context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? VibratorManager)?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                context.getSystemService(Context.VIBRATOR_SERVICE) as? Vibrator
            } ?: return
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                val amp = if (vibrator.hasAmplitudeControl()) amplitude.coerceIn(1, 255) else VibrationEffect.DEFAULT_AMPLITUDE
                vibrator.vibrate(VibrationEffect.createOneShot(durationMs, amp))
            } else {
                @Suppress("DEPRECATION")
                vibrator.vibrate(durationMs)
            }
        }
    }

    DisposableEffect(accessibilityManager) {
        val listener = AccessibilityManager.TouchExplorationStateChangeListener { enabled ->
            touchExplorationEnabled = enabled
        }
        accessibilityManager?.addTouchExplorationStateChangeListener(listener)
        onDispose {
            accessibilityManager?.removeTouchExplorationStateChangeListener(listener)
        }
    }

    DisposableEffect(hostView) {
        val prevKeep = hostView.keepScreenOn
        hostView.keepScreenOn = true
        onDispose {
            hostView.keepScreenOn = prevKeep
        }
    }

    DisposableEffect(headTrackingEnabled, lifecycleOwner) {
        if (headTrackingEnabled) {
            headTracker.start()
        } else {
            headTracker.stop()
            headOrientationRef.yawDeg = 0f
            headOrientationRef.pitchDeg = 0f
            headOrientationRef.lastUiYawDeg = 0f
            uiHeadYawDeg = 0f
            player.updateListenerPose(effectiveListenerPose())
        }
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> headTracker.stop()
                Lifecycle.Event.ON_RESUME -> if (headTrackingEnabled) headTracker.start()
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
            exportJob?.cancel()
            pendingTapJob?.cancel()
            sfx.close()
            runCatching {
                tts.stop()
                tts.shutdown()
            }
        }
    }

    LaunchedEffect(ttsReady, touchExplorationEnabled) {
        player.updateListenerPose(effectiveListenerPose())
        if (ttsReady && !touchExplorationEnabled && !announcedWelcome) {
            announcedWelcome = true
            sfx.playEnter()
            speak(
                "Đã vào ${safePreset.name}.",
            )
        }
    }

    fun loadSelectedAudioFile(uri: Uri, displayName: String, asStereoPair: Boolean) {
        if (isLoadingDevice) return
        val pos = effectiveListenerPose()
        menuState = EnvironmentMenuState.ROOM
        isLoadingDevice = true
        vibrate(35L, 160)
        speak(if (asStereoPair) "Đang nạp cặp loa Stereo $displayName." else "Đang nạp $displayName.")
        scope.launch {
            try {
            if (asStereoPair) {
                val result = player.addStereoPairAt(
                    uri = uri,
                    displayName = displayName,
                    listenerPose = pos,
                    autoPlay = false,
                )
                result.onSuccess { (devL, devR) ->
                    vibrate(45L, 200)
                    player.play3dDeviceCue(devL.x, devL.y, devL.z, isPickup = false)
                    speak("Đã đặt cặp Stereo ${devL.slotIndex + 1} và ${devR.slotIndex + 1}.")
                }.onFailure { err ->
                    vibrate(90L, 255)
                    sfx.playLimitError()
                    speak(err.message ?: "Không nạp được cặp loa Stereo.")
                }
            } else {
                val frontDist = minOf(0.9f, minOf(roomDims.widthX, roomDims.lengthY) * 0.22f).coerceAtLeast(0.45f)
                val (placeX, placeY, placeZ) = positionInFrontOf(pos, frontDist)
                val speakerYaw = ((pos.yawDeg + 180f) + 540f) % 360f - 180f
                val result = player.addDeviceAt(
                    uri = uri,
                    displayName = displayName,
                    x = placeX,
                    y = placeY,
                    z = placeZ,
                    autoPlay = false,
                    yawDeg = speakerYaw,
                )
                result.onSuccess { dev ->
                    vibrate(45L, 200)
                    player.play3dDeviceCue(dev.x, dev.y, dev.z, isPickup = false)
                    speak("Đã đặt loa ${dev.slotIndex + 1}.")
                }.onFailure { err ->
                    vibrate(90L, 255)
                    sfx.playLimitError()
                    speak(err.message ?: "Không nạp được tệp âm thanh.")
                }
            }
            } finally { isLoadingDevice = false }
        }
    }

    fun promptOrAddAudioFile(uri: Uri, displayName: String) {
        val freeSlots = EnvironmentAudioPlayer.MAX_DEVICES - placedDevices.size
        if (freeSlots >= 2) {
            pendingAddUri = uri
            pendingAddName = displayName
            focusedAddModeIdx = 0
            menuState = EnvironmentMenuState.ADD_MODE_MENU
            vibrate(30L, 150)
            sfx.playMenuOpen()
            speak("Chọn kiểu đặt loa. ${AddSpeakerModeOption.entries[0].labelVi}.")
        } else {
            loadSelectedAudioFile(uri, displayName, asStereoPair = false)
        }
    }

    val audioPickerLauncher = rememberLauncherForActivityResult(
        GetContentWithMimeTypes(),
    ) { uri: Uri? ->
        if (uri == null) {
            speak("Đã hủy chọn tệp.")
            return@rememberLauncherForActivityResult
        }
        DocumentUtils.persistReadPermission(context, uri)
        val displayName = DocumentUtils.displayName(context, uri).substringBeforeLast('.').ifBlank { "Loa" }
        promptOrAddAudioFile(uri, displayName)
    }

    val audioPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            showStoragePermissionDialog = false
            speak("Đã cấp quyền.")
        } else {
            speak("Chưa cấp quyền đọc âm thanh.")
        }
    }

    fun cancelExport() {
        if (!isExporting || exportStopping) return
        exportStopping = true
        exportJob?.cancel()
        speak("Đang dừng lưu.")
    }

    fun startExportWithName(customName: String?) {
        showSaveDialog = false
        if (isSwitchingQuality || isExporting || exportJob?.isCompleted == false) return
        exportStopping = false
        isExporting = true
        exportProgress = 0f
        speak("Đang lưu.")
        exportJob = scope.launch {
            try {
                if (liveSimOptions.qualityTier.fullConvolution) player.pauseForUltraExport()
                val result = EnvironmentAudioExporter.exportFromListenerPose(
                    context = context,
                    preset = safePreset,
                    listenerPose = effectiveListenerPose(),
                    devices = placedDevices,
                    customFileName = customName,
                    simulationOptions = liveSimOptions,
                    sofaHrtfPath = activeSofaPath,
                    headphoneEq = activeEqProfile,
                    exportFormat = exportFormat,
                    simulationThreads = player.simulationWorkerThreads,
                    dspThreads = player.dspWorkerThreads,
                    onProgress = { exportProgress = it },
                )
                result.onSuccess { res ->
                    sfx.playDevicePlace()
                    Toast.makeText(context, "Đã lưu: ${res.savedDisplayName}", Toast.LENGTH_LONG).show()
                    speak("Đã lưu ${res.savedDisplayName}.")
                }.onFailure { err ->
                    sfx.playLimitError()
                    Toast.makeText(context, err.message ?: "Lưu thất bại", Toast.LENGTH_LONG).show()
                    speak(err.message ?: "Lưu thất bại.")
                }
            } catch (cancelled: CancellationException) {
                sfx.playMenuClose()
                speak("Đã hủy lưu.")
                throw cancelled
            } catch (error: Exception) {
                Toast.makeText(context, error.message ?: "Lưu thất bại", Toast.LENGTH_LONG).show()
                speak(error.message ?: "Lưu thất bại.")
            } finally {
                isExporting = false
                exportStopping = false
                exportJob = null
            }
        }
    }

    fun announceBrowserEntry(entry: EnvironmentFileBrowser.Entry) {
        if (entry.isParent) {
            speak("Thư mục cha")
        } else if (entry.isFolder) {
            speak("Thư mục ${entry.displayName}")
        } else {
            speak(entry.displayName.substringBeforeLast('.'))
        }
    }

    fun openBrowserFolder(folderKey: String?, announceTitle: Boolean) {
        scope.launch {
            val (title, items) = withContext(Dispatchers.IO) {
                EnvironmentFileBrowser.listEntries(context, folderKey)
            }
            browserFolderKey = folderKey
            browserTitle = title
            browserEntries = items
            focusedBrowserIdx = 0
            menuState = EnvironmentMenuState.FILE_BROWSER
            if (items.isEmpty()) {
                speak("Không có tệp âm thanh nào.")
            } else {
                val first = items[0]
                val firstLabel = when {
                    first.isParent -> "Thư mục cha"
                    first.isFolder -> "Thư mục ${first.displayName}"
                    else -> first.displayName.substringBeforeLast('.')
                }
                if (announceTitle) {
                    speak("$title. $firstLabel.")
                } else {
                    speak(firstLabel)
                }
            }
        }
    }

    fun formatFacingVi(yawDeg: Float): String {
        val norm = ((yawDeg % 360f) + 360f) % 360f
        return when {
            norm < 22.5f || norm >= 337.5f -> "Bắc"
            norm < 67.5f -> "Đông Bắc"
            norm < 112.5f -> "Đông"
            norm < 157.5f -> "Đông Nam"
            norm < 202.5f -> "Nam"
            norm < 247.5f -> "Tây Nam"
            norm < 292.5f -> "Tây"
            else -> "Tây Bắc"
        }
    }

    fun announceFocusedSpeakerItem(list: List<EnvironmentAudioPlayer.PlacedAudioDevice>, idx: Int) {
        val total = list.size + 1
        val safeIdx = idx.coerceIn(0, total - 1)
        if (safeIdx == list.size) {
            speak("Thiết lập môi trường.")
            return
        }
        val dev = list[safeIdx]
        val state = when {
            dev.muted -> "đang tắt tiếng"
            !dev.isPlaying -> "đang tạm dừng"
            dev.solo -> "đang nghe riêng"
            else -> "đang phát"
        }
        speak("Loa ${dev.slotIndex + 1}, ${dev.displayName}, $state.")
    }

    fun describeEnvSetting(item: EnvironmentSettingItem): String = when (item) {
        EnvironmentSettingItem.REFLECTIONS_MIX ->
            "Độ vang phòng: ${(liveSimOptions.reflectionsMix * 100f).roundToInt()}%"
        EnvironmentSettingItem.DIRECT_MIX ->
            "Âm trực tiếp: ${(liveSimOptions.directMix * 100f).roundToInt()}%"
        EnvironmentSettingItem.MOVEMENT_MODE ->
            "Kiểu di chuyển: ${if (moveRelativeToFacing) "Hướng mặt" else "La bàn"}"
        EnvironmentSettingItem.HEAD_TRACKING ->
            if (!headTracker.isAvailable) {
                "Xoay theo điện thoại: Không hỗ trợ"
            } else {
                "Xoay theo điện thoại: ${if (headTrackingEnabled) "Bật" else "Tắt"}"
            }
        EnvironmentSettingItem.RECENTER_HEAD_TRACKING -> "Căn giữa góc xoay"
        EnvironmentSettingItem.HRTF -> "HRTF: $activeHrtfLabel"
        EnvironmentSettingItem.HEADPHONE_EQ -> "Bù tai nghe: ${activeEqPreset.label}"
        EnvironmentSettingItem.DSP_THREADS -> "Luồng xử lý DSP Ultra: $dspThreads. Hiện tại ${player.dspWorkerThreads}. Áp dụng khi mở phòng lần sau. Một luồng là đường đối chiếu tuần tự; không thay đổi IR, Ambisonics hoặc HRTF."
        EnvironmentSettingItem.SIMULATION_THREADS -> "Luồng mô phỏng: $simulationThreads. Hiện tại ${player.simulationWorkerThreads}. Áp dụng khi mở phòng lần sau; không đổi chất lượng âm học."
        EnvironmentSettingItem.PLAYBACK_BUFFER -> "Bộ đệm phát: ${playbackBuffer.label}. Áp dụng khi mở đường phát tiếp theo; bộ đệm lớn tăng độ trễ điều khiển, không đổi chất lượng âm."
        EnvironmentSettingItem.DOPPLER -> "Doppler: ${if (liveSimOptions.enableDoppler) "Bật" else "Tắt"}"
        EnvironmentSettingItem.LIVE_QUALITY -> "Chất lượng: " + when (liveSimOptions.qualityTier) {
            EnvironmentQualityTier.MOBILE_BALANCED -> "Cân bằng"
            EnvironmentQualityTier.HIGH_FIDELITY -> "Chi tiết cao"
            EnvironmentQualityTier.ULTRA_OFFLINE -> "Ultra"
        }
        EnvironmentSettingItem.IR_DURATION -> {
            val mode = if (liveSimOptions.qualityTier.fullConvolution || liveSimOptions.longRoomIr) "Tự nhiên" else "Tiêu chuẩn"
            "Thời lượng phản xạ: $mode"
        }
    }

    fun handleEnvSettingAdjust(item: EnvironmentSettingItem, isUp: Boolean) {
        if (isSwitchingQuality || isExporting) return
        val sign = if (isUp) 1f else -1f
        when (item) {
            EnvironmentSettingItem.REFLECTIONS_MIX -> {
                val nextVal = (round((liveSimOptions.reflectionsMix + sign * 0.10f) * 10f) / 10f).coerceIn(0.0f, 1.5f)
                val nextOpts = liveSimOptions.copy(reflectionsMix = nextVal, enableReflections = nextVal > 0.001f)
                liveSimOptions = nextOpts
                player.updateSimulationOptions(nextOpts)
                vibrate(20L, 120)
                sfx.playAdjustTick(isUp)
                speak("Độ vang phòng ${(nextVal * 100f).roundToInt()} phần trăm.")
            }
            EnvironmentSettingItem.DIRECT_MIX -> {
                val nextVal = (round((liveSimOptions.directMix + sign * 0.10f) * 10f) / 10f).coerceIn(0.5f, 1.5f)
                val nextOpts = liveSimOptions.copy(directMix = nextVal)
                liveSimOptions = nextOpts
                player.updateSimulationOptions(nextOpts)
                vibrate(20L, 120)
                sfx.playAdjustTick(isUp)
                speak("Âm trực tiếp ${(nextVal * 100f).roundToInt()} phần trăm.")
            }
            EnvironmentSettingItem.MOVEMENT_MODE -> {
                moveRelativeToFacing = !moveRelativeToFacing
                vibrate(25L, 140)
                sfx.playAdjustTick(moveRelativeToFacing)
                speak(describeEnvSetting(item))
            }
            EnvironmentSettingItem.HEAD_TRACKING -> {
                if (!headTracker.isAvailable) {
                    vibrate(60L, 200)
                    sfx.playLimitError()
                    speak("Không có cảm biến xoay.")
                } else {
                    val next = !headTrackingEnabled
                    headTrackingEnabled = next
                    if (next) {
                        headTracker.start()
                        headTracker.recenter()
                    }
                    vibrate(25L, 140)
                    sfx.playAdjustTick(next)
                    speak("Xoay theo điện thoại: ${if (next) "Bật" else "Tắt"}.")
                }
            }
            EnvironmentSettingItem.RECENTER_HEAD_TRACKING -> {
                if (!headTrackingEnabled) {
                    vibrate(60L, 200)
                    sfx.playLimitError()
                    speak("Chưa bật xoay.")
                } else {
                    headTracker.recenter()
                    headOrientationRef.yawDeg = 0f
                    headOrientationRef.pitchDeg = 0f
                    headOrientationRef.lastUiYawDeg = 0f
                    uiHeadYawDeg = 0f
                    player.updateListenerPose(effectiveListenerPose())
                    vibrate(25L, 140)
                    sfx.playTurnTick()
                    speak("Đã căn giữa.")
                }
            }
            EnvironmentSettingItem.HRTF -> {
                if (isLoadingDevice) {
                    speak("Đang nạp loa.")
                    return
                }
                val options = hrtfOptions
                if (options.size <= 1) {
                    vibrate(60L, 200)
                    sfx.playLimitError()
                    speak("Không có HRTF khác.")
                    return
                }
                val currentKey = activeSofaPath.takeIf { HrtfSelection.isFile(it) }
                val curIdx = options.indexOfFirst { it.first == currentKey }.let { if (it < 0) 0 else it }
                val nextIdx = (curIdx + if (isUp) 1 else options.size - 1) % options.size
                val (nextPath, nextLabel) = options[nextIdx]
                isSwitchingQuality = true
                speak("Đang nạp HRTF $nextLabel.")
                scope.launch {
                    try {
                        player.changeSofaHrtf(nextPath)
                        activeSofaPath = nextPath
                        activeHrtfLabel = nextLabel
                        onSofaHrtfChanged(nextPath)
                        vibrate(25L, 140)
                        sfx.playAdjustTick(isUp)
                        speak("HRTF: $nextLabel.")
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        sfx.playLimitError()
                        speak(error.message ?: "Không thể nạp HRTF.")
                        Toast.makeText(context, error.message ?: "Không thể nạp HRTF.", Toast.LENGTH_LONG).show()
                    } finally {
                        isSwitchingQuality = false
                    }
                }
            }
            EnvironmentSettingItem.HEADPHONE_EQ -> {
                val available = HeadphoneEqPreset.entries.filter {
                    it != HeadphoneEqPreset.CUSTOM_AUTOEQ || customEqPath != null
                }
                val curIdx = available.indexOf(activeEqPreset).coerceAtLeast(0)
                val nextPreset = available[(curIdx + if (isUp) 1 else available.size - 1) % available.size]
                val profile = HeadphoneEqParser.resolve(nextPreset, customEqPath)
                player.updateHeadphoneEq(profile)
                activeEqPreset = nextPreset
                activeEqProfile = profile
                onHeadphoneEqPresetChanged(nextPreset)
                vibrate(25L, 140)
                sfx.playAdjustTick(isUp)
                speak("Bù tai nghe: ${nextPreset.label}.")
            }
            EnvironmentSettingItem.DOPPLER -> {
                val next = liveSimOptions.copy(enableDoppler = !liveSimOptions.enableDoppler)
                player.updateSimulationOptions(next)
                liveSimOptions = next
                vibrate(25L, 140)
                sfx.playAdjustTick(next.enableDoppler)
                speak(describeEnvSetting(item))
            }
            EnvironmentSettingItem.DSP_THREADS -> {
                dspThreads = 1 + (dspThreads - 1 + if (isUp) 1 else 3) % 4
                vibrate(25L, 140)
                speak(describeEnvSetting(item))
            }
            EnvironmentSettingItem.SIMULATION_THREADS -> {
                simulationThreads = 2 + (simulationThreads - 2 + if (isUp) 1 else 2) % 3
                vibrate(25L, 140)
                speak(describeEnvSetting(item))
            }
            EnvironmentSettingItem.PLAYBACK_BUFFER -> {
                val choices = EnvironmentPlaybackBuffer.entries
                playbackBuffer = choices[(playbackBuffer.ordinal + if (isUp) 1 else choices.size - 1) % choices.size]
                player.setPlaybackBuffer(playbackBuffer)
                vibrate(25L, 140)
                speak(describeEnvSetting(item))
            }
            EnvironmentSettingItem.LIVE_QUALITY, EnvironmentSettingItem.IR_DURATION -> {
                if (item == EnvironmentSettingItem.IR_DURATION && liveSimOptions.qualityTier.fullConvolution) {
                    speak(describeEnvSetting(item))
                    return
                }
                if (isLoadingDevice) {
                    speak("Đang nạp loa.")
                    return
                }
                val tiers = EnvironmentQualityTier.entries
                val nextTier = tiers[(liveSimOptions.qualityTier.ordinal + if (isUp) 1 else tiers.size - 1) % tiers.size]
                val nextOpts = if (item == EnvironmentSettingItem.IR_DURATION)
                    liveSimOptions.copy(longRoomIr = !liveSimOptions.longRoomIr)
                else liveSimOptions.copy(qualityTier = nextTier)
                isSwitchingQuality = true
                speak("Đang đổi chất lượng.")
                scope.launch {
                    try {
                        player.changeQuality(nextOpts)
                        liveSimOptions = nextOpts
                        vibrate(25L, 140)
                        sfx.playAdjustTick(isUp)
                        speak(describeEnvSetting(item))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (error: Exception) {
                        sfx.playLimitError()
                        speak(error.message ?: "Không thể chuyển chất lượng.")
                        Toast.makeText(context, error.message ?: "Không thể chuyển chất lượng.", Toast.LENGTH_LONG).show()
                    } finally {
                        isSwitchingQuality = false
                    }
                }
            }
        }
    }

    fun describeSpeakerControl(
        dev: EnvironmentAudioPlayer.PlacedAudioDevice,
        item: SpeakerControlItem,
    ): String = when (item) {
        SpeakerControlItem.PLAY_PAUSE ->
            "${if (dev.isPlaying) "Đang phát" else "Đang tạm dừng"}"
        SpeakerControlItem.SEEK -> {
            val pair = player.getDeviceTimeSeconds(dev.id)
            if (pair != null) {
                "Tua: ${formatTimeVi(pair.first)} / ${formatTimeVi(pair.second)}"
            } else {
                "Tua thời gian"
            }
        }
        SpeakerControlItem.LOOP ->
            "Lặp lại: ${if (dev.looping) "Bật" else "Tắt"}"
        SpeakerControlItem.VOLUME ->
            "Âm lượng: ${(dev.gain * 100f).roundToInt()}%"
        SpeakerControlItem.MUTE ->
            "Tắt tiếng: ${if (dev.muted) "Bật" else "Tắt"}"
        SpeakerControlItem.SOLO ->
            "Nghe riêng: ${if (dev.solo) "Bật" else "Tắt"}"
        SpeakerControlItem.SOURCE_WIDTH ->
            "Độ rộng: ${formatCoord(dev.radiusM)} mét"
        SpeakerControlItem.DIRECTIVITY ->
            "Định hướng: ${(dev.directivityWeight * 100f).roundToInt()}%"
        SpeakerControlItem.SPEAKER_YAW ->
            "Hướng loa: ${formatFacingVi(dev.yawDeg)}"
        SpeakerControlItem.TELEMETRY ->
            "Thông tin âm học"
        SpeakerControlItem.MOVE_SPEAKER_HERE ->
            "Đặt loa tại vị trí của tôi"
        SpeakerControlItem.TELEPORT_TO_SPEAKER ->
            "Đi tới loa này"
        SpeakerControlItem.DELETE_SPEAKER ->
            "Xóa loa này"
    }

    val fixedGestureGuides = remember {
        listOf(
            "Bảng cử chỉ. ${EnvironmentGestureId.TAP_2_3.labelVi}.",
            "Chuyển mục menu. Vuốt trái hoặc phải.",
            "Chỉnh giá trị. Vuốt lên hoặc xuống.",
            "Chọn mục. Chạm đúp 1 ngón.",
            "Quay lại. Vuốt xuống rồi trái.",
            "Về phòng. Chạm đúp 2 ngón.",
        )
    }

    fun gestureGuideTotalCount(): Int =
        EnvironmentRoomAction.entries.size +
            (if (roomGestureMap.hasAnyCustomBinding()) 1 else 0) +
            fixedGestureGuides.size

    fun describeGestureGuideItem(index: Int): String {
        val actions = EnvironmentRoomAction.entries
        val hasReset = roomGestureMap.hasAnyCustomBinding()
        return when {
            index in actions.indices -> {
                val action = actions[index]
                val bound = roomGestureMap.gestureFor(action)
                if (bound != null) "${action.labelVi}. ${bound.labelVi}." else "${action.labelVi}. Chưa gán."
            }
            hasReset && index == actions.size -> "Đặt lại cử chỉ mặc định."
            else -> {
                val fixedIdx = index - actions.size - (if (hasReset) 1 else 0)
                fixedGestureGuides.getOrElse(fixedIdx) { "" }
            }
        }
    }

    fun describeRebindCandidate(action: EnvironmentRoomAction, candidate: EnvironmentGestureId): String {
        val current = roomGestureMap.gestureFor(action)
        val owner = roomGestureMap.actionFor(candidate)?.takeIf { it != action }
        return when {
            candidate == current -> "${candidate.labelVi}. Đang dùng."
            owner != null -> "${candidate.labelVi}. ${owner.labelVi}."
            else -> "${candidate.labelVi}."
        }
    }

    fun closeMenuToRoom() {
        menuState = EnvironmentMenuState.ROOM
        deleteConfirmArmedForId = null
        rebindingAction = null
        vibrate(30L, 140)
        sfx.playMenuClose()
        speak("Về phòng.")
    }

    fun openSpeakerMenu() {
        menuState = EnvironmentMenuState.SPEAKER_LIST
        val total = placedDevices.size + 1
        focusedSpeakerListIdx = focusedSpeakerListIdx.coerceIn(0, total - 1)
        deleteConfirmArmedForId = null
        vibrate(35L, 160)
        sfx.playMenuOpen()
        if (focusedSpeakerListIdx == placedDevices.size) {
            speak("Menu. Thiết lập môi trường.")
        } else {
            val dev = placedDevices[focusedSpeakerListIdx]
            speak("Menu loa. Loa ${dev.slotIndex + 1}, ${dev.displayName}.")
        }
    }

    fun moveListener(dx: Float, dy: Float, dz: Float, dirName: String) {
        val halfX = roomDims.widthX * 0.48f
        val halfY = roomDims.lengthY * 0.48f
        val minZ = 0.25f
        val maxZ = roomDims.heightZ - 0.15f

        val rawX = listenerPose.x + dx
        val rawY = listenerPose.y + dy
        val rawZ = listenerPose.z + dz

        val hitWall = rawX < -halfX || rawX > halfX || rawY < -halfY || rawY > halfY || rawZ < minZ || rawZ > maxZ
        val candidate = listenerPose.copy(
            x = rawX.coerceIn(-halfX, halfX),
            y = rawY.coerceIn(-halfY, halfY),
            z = rawZ.coerceIn(minZ, maxZ),
        )
        val hitObstacle = findCollidingWallObstacleSegment(
            walls = safePreset.walls,
            fromX = listenerPose.x,
            fromY = listenerPose.y,
            fromZ = listenerPose.z,
            toX = candidate.x,
            toY = candidate.y,
            toZ = candidate.z,
        )
        if (hitObstacle != null) {
            vibrate(75L, 240)
            player.play3dWallBump(hitObstacle.impactX, hitObstacle.impactY, hitObstacle.impactZ)
            speak("Chạm ${hitObstacle.wall.label}")
            return
        }
        val next = candidate
        listenerPose = next
        val effNext = effectiveListenerPose(next)
        player.updateListenerPose(effNext)
        syncHeldSpeakerWithPose(effNext)

        if (hitWall) {
            val isSolidBoundary = when {
                rawY > halfY -> safePreset.hasNorthWall
                rawY < -halfY -> safePreset.hasSouthWall
                rawX > halfX -> safePreset.hasEastWall
                rawX < -halfX -> safePreset.hasWestWall
                rawZ > maxZ -> safePreset.hasCeiling
                else -> safePreset.hasFloor
            }
            if (isSolidBoundary) {
                vibrate(75L, 240)
                val impactX = when {
                    rawX > halfX -> next.x + 0.55f
                    rawX < -halfX -> next.x - 0.55f
                    else -> next.x
                }
                val impactY = when {
                    rawY > halfY -> next.y + 0.55f
                    rawY < -halfY -> next.y - 0.55f
                    else -> next.y
                }
                val impactZ = when {
                    rawZ > maxZ -> next.z + 0.55f
                    rawZ < minZ -> 0.10f
                    else -> next.z
                }
                player.play3dWallBump(impactX, impactY, impactZ)
            } else {
                vibrate(40L, 150)
                sfx.playLimitError()
            }
            val wallLabel = when {
                rawY > halfY -> if (safePreset.hasNorthWall) "Chạm tường Bắc" else "Chạm mép Bắc"
                rawY < -halfY -> if (safePreset.hasSouthWall) "Chạm tường Nam" else "Chạm mép Nam"
                rawX > halfX -> if (safePreset.hasEastWall) "Chạm tường Đông" else "Chạm mép Đông"
                rawX < -halfX -> if (safePreset.hasWestWall) "Chạm tường Tây" else "Chạm mép Tây"
                rawZ > maxZ -> if (safePreset.hasCeiling) "Chạm trần" else "Đạt độ cao tối đa"
                else -> if (safePreset.hasFloor) "Chạm sàn" else "Đạt độ cao tối thiểu"
            }
            speak(wallLabel)
        } else {
            vibrate(32L, 175)
            if (dz != 0f) {
                player.play3dElevate(next, dz > 0f)
            } else {
                player.play3dFootstep(next, isSoftFloor)
            }
            val nearby = if (heldDeviceId == null) player.findNearestDevice(next.x, next.y, next.z, 0.75f) else null
            if (nearby != null && nearby.id != lastNearbyDeviceId) {
                lastNearbyDeviceId = nearby.id
                speak("Gần loa ${nearby.slotIndex + 1}: ${nearby.displayName}")
            } else if (nearby == null) {
                lastNearbyDeviceId = null
            }
        }
    }

    fun handleSpeakerDetailAdjust(dev: EnvironmentAudioPlayer.PlacedAudioDevice, item: SpeakerControlItem, isUp: Boolean) {
        deleteConfirmArmedForId = null
        val sign = if (isUp) 1f else -1f
        when (item) {
            SpeakerControlItem.PLAY_PAUSE -> {
                val updated = player.toggleDevicePlayback(dev.id) ?: return
                vibrate(25L, 140)
                sfx.playAdjustTick(updated.isPlaying)
                speak(if (updated.isPlaying) "Đang phát loa ${updated.slotIndex + 1}." else "Đã tạm dừng loa ${updated.slotIndex + 1}.")
            }
            SpeakerControlItem.SEEK -> {
                val pair = player.seekDeviceBySeconds(dev.id, sign * 5f) ?: return
                vibrate(20L, 120)
                sfx.playAdjustTick(isUp)
                speak("${if (isUp) "Tua tới" else "Tua lùi"}: ${formatTimeVi(pair.first)} trên ${formatTimeVi(pair.second)}.")
            }
            SpeakerControlItem.LOOP -> {
                val updated = player.toggleDeviceLoop(dev.id) ?: return
                vibrate(25L, 130)
                sfx.playAdjustTick(updated.looping)
                speak("Lặp lại: ${if (updated.looping) "Bật" else "Tắt"}.")
            }
            SpeakerControlItem.VOLUME -> {
                val updated = player.adjustDeviceGain(dev.id, sign * 0.10f) ?: return
                vibrate(20L, 120)
                sfx.playAdjustTick(isUp)
                speak("Âm lượng ${(updated.gain * 100f).roundToInt()} phần trăm.")
            }
            SpeakerControlItem.MUTE -> {
                val updated = player.toggleDeviceMute(dev.id) ?: return
                vibrate(25L, 130)
                sfx.playAdjustTick(!updated.muted)
                speak("Tắt tiếng: ${if (updated.muted) "Bật" else "Tắt"}.")
            }
            SpeakerControlItem.SOLO -> {
                val updated = player.toggleDeviceSolo(dev.id) ?: return
                vibrate(25L, 130)
                sfx.playAdjustTick(updated.solo)
                speak("Nghe riêng: ${if (updated.solo) "Bật" else "Tắt"}.")
            }
            SpeakerControlItem.SOURCE_WIDTH -> {
                val updated = player.adjustDeviceRadius(dev.id, sign * 0.15f) ?: return
                vibrate(20L, 120)
                sfx.playAdjustTick(isUp)
                speak("Độ rộng nguồn âm ${formatCoord(updated.radiusM)} mét.")
            }
            SpeakerControlItem.DIRECTIVITY -> {
                val updated = player.adjustDeviceDirectivity(dev.id, sign * 0.25f) ?: return
                vibrate(20L, 120)
                sfx.playAdjustTick(isUp)
                speak("Tính định hướng ${(updated.directivityWeight * 100f).roundToInt()} phần trăm.")
            }
            SpeakerControlItem.SPEAKER_YAW -> {
                val updated = player.rotateDeviceYaw(dev.id, sign * 45f) ?: return
                vibrate(20L, 120)
                sfx.playTurnTick()
                speak("Hướng quay loa: ${formatFacingVi(updated.yawDeg)}.")
            }
            else -> {
                // Non-adjustable action items ignore up/down swipes to avoid accidental changes.
                vibrate(15L, 80)
                speak("${item.titleVi}")
            }
        }
    }

    fun handleSpeakerDetailActivate(dev: EnvironmentAudioPlayer.PlacedAudioDevice, item: SpeakerControlItem) {
        when (item) {
            SpeakerControlItem.PLAY_PAUSE,
            SpeakerControlItem.LOOP,
            SpeakerControlItem.MUTE,
            SpeakerControlItem.SOLO,
            -> handleSpeakerDetailAdjust(dev, item, isUp = true)

            SpeakerControlItem.TELEMETRY -> {
                vibrate(25L, 130)
                val t = player.readDeviceTelemetry(dev.id)
                if (t == null) {
                    speak("Loa ${dev.slotIndex + 1} ở X ${formatCoord(dev.x)}, Y ${formatCoord(dev.y)}, cao ${formatCoord(dev.z)} mét.")
                } else {
                    val occPct = ((1f - t.occlusionFactor) * 100f).roundToInt().coerceIn(0, 100)
                    speak("Cách ${formatCoord(t.distanceMeters)} mét, chắn $occPct%, vang ${formatCoord(t.averageRt60Seconds)} giây.")
                }
            }

            SpeakerControlItem.MOVE_SPEAKER_HERE -> {
                val (px, py, pz) = positionInFrontOf(effectiveListenerPose(), 0.45f)
                val moved = player.moveDevice(dev.id, px, py, pz)
                menuState = EnvironmentMenuState.ROOM
                deleteConfirmArmedForId = null
                if (moved != null) {
                    vibrate(50L, 210)
                    player.play3dDeviceCue(moved.x, moved.y, moved.z, isPickup = false)
                    speak("Đặt loa ${moved.slotIndex + 1} tại X ${formatCoord(moved.x)}, Y ${formatCoord(moved.y)}.")
                }
            }

            SpeakerControlItem.TELEPORT_TO_SPEAKER -> {
                val targetPose = findSafeStandPoseNearSource(
                    room = roomDims,
                    walls = safePreset.walls,
                    sourceX = dev.x,
                    sourceY = dev.y,
                    sourceZ = dev.z,
                    fromPose = listenerPose,
                )
                listenerPose = targetPose
                val effTarget = effectiveListenerPose(targetPose)
                player.updateListenerPose(effTarget)
                syncHeldSpeakerWithPose(effTarget)
                menuState = EnvironmentMenuState.ROOM
                deleteConfirmArmedForId = null
                vibrate(40L, 180)
                speak("Đứng trước loa ${dev.slotIndex + 1}, hướng ${formatFacingVi(targetPose.yawDeg)}.")
            }

            SpeakerControlItem.DELETE_SPEAKER -> {
                if (deleteConfirmArmedForId != dev.id) {
                    deleteConfirmArmedForId = dev.id
                    vibrate(40L, 180)
                    val delMsg = if (dev.stereoGroupId != null) "Chạm đúp lần nữa để xóa cả cặp loa Stereo ${dev.displayName}." else "Chạm đúp lần nữa để xóa loa ${dev.slotIndex + 1}."
                    speak(delMsg)
                } else {
                    deleteConfirmArmedForId = null
                    player.removeDevice(dev.id)
                    val remaining = player.placedDevices.value
                    if (heldDeviceId != null && remaining.none { it.id == heldDeviceId }) {
                        heldDeviceId = null
                    }
                    vibrate(60L, 220)
                    sfx.playLimitError()
                    val deletedLabel = if (dev.stereoGroupId != null) "cặp loa Stereo" else "loa ${dev.slotIndex + 1}"
                    if (remaining.isEmpty()) {
                        menuState = EnvironmentMenuState.ROOM
                        speak("Đã xóa $deletedLabel. Về phòng.")
                    } else {
                        menuState = EnvironmentMenuState.SPEAKER_LIST
                        focusedSpeakerListIdx = focusedSpeakerListIdx.coerceIn(0, remaining.lastIndex)
                        speak("Đã xóa $deletedLabel.")
                    }
                }
            }

            else -> {
                speak(describeSpeakerControl(dev, item))
            }
        }
    }

    fun handleMenuGesture(gesture: EnvironmentGesture) {
        if (menuState == EnvironmentMenuState.SPEAKER_LIST) {
            val list = placedDevices
            val total = list.size + 1
            when (gesture) {
                EnvironmentGesture.MOVE_EAST -> {
                    focusedSpeakerListIdx = (focusedSpeakerListIdx + 1) % total
                    vibrate(20L, 110)
                    sfx.playMenuTick()
                    announceFocusedSpeakerItem(list, focusedSpeakerListIdx)
                }
                EnvironmentGesture.MOVE_WEST -> {
                    focusedSpeakerListIdx = (focusedSpeakerListIdx - 1 + total) % total
                    vibrate(20L, 110)
                    sfx.playMenuTick()
                    announceFocusedSpeakerItem(list, focusedSpeakerListIdx)
                }
                EnvironmentGesture.EXIT_ENVIRONMENT -> closeMenuToRoom()
                else -> Unit
            }
        } else if (menuState == EnvironmentMenuState.ENVIRONMENT_SETTINGS) {
            val items = EnvironmentSettingItem.entries
            val currentItem = items[focusedEnvSettingIdx.coerceIn(0, items.lastIndex)]
            when (gesture) {
                EnvironmentGesture.MOVE_EAST -> {
                    focusedEnvSettingIdx = (focusedEnvSettingIdx + 1) % items.size
                    vibrate(20L, 110)
                    sfx.playMenuTick()
                    speak(describeEnvSetting(items[focusedEnvSettingIdx]))
                }
                EnvironmentGesture.MOVE_WEST -> {
                    focusedEnvSettingIdx = (focusedEnvSettingIdx - 1 + items.size) % items.size
                    vibrate(20L, 110)
                    sfx.playMenuTick()
                    speak(describeEnvSetting(items[focusedEnvSettingIdx]))
                }
                EnvironmentGesture.MOVE_NORTH -> handleEnvSettingAdjust(currentItem, isUp = true)
                EnvironmentGesture.MOVE_SOUTH -> handleEnvSettingAdjust(currentItem, isUp = false)
                EnvironmentGesture.EXIT_ENVIRONMENT -> {
                    menuState = EnvironmentMenuState.SPEAKER_LIST
                    vibrate(25L, 130)
                    sfx.playMenuTick()
                    announceFocusedSpeakerItem(placedDevices, focusedSpeakerListIdx)
                }
                else -> Unit
            }
        } else if (menuState == EnvironmentMenuState.FILE_BROWSER) {
            val list = browserEntries
            when (gesture) {
                EnvironmentGesture.MOVE_EAST -> {
                    if (list.isNotEmpty()) {
                        focusedBrowserIdx = (focusedBrowserIdx + 1) % list.size
                        vibrate(20L, 110)
                        sfx.playMenuTick()
                        announceBrowserEntry(list[focusedBrowserIdx])
                    }
                }
                EnvironmentGesture.MOVE_WEST -> {
                    if (list.isNotEmpty()) {
                        focusedBrowserIdx = (focusedBrowserIdx - 1 + list.size) % list.size
                        vibrate(20L, 110)
                        sfx.playMenuTick()
                        announceBrowserEntry(list[focusedBrowserIdx])
                    }
                }
                EnvironmentGesture.EXIT_ENVIRONMENT -> {
                    if (browserFolderKey != null) {
                        vibrate(25L, 130)
                        sfx.playMenuTick()
                        openBrowserFolder(null, announceTitle = true)
                    } else {
                        closeMenuToRoom()
                    }
                }
                else -> Unit
            }
        } else if (menuState == EnvironmentMenuState.ADD_MODE_MENU) {
            val options = AddSpeakerModeOption.entries
            when (gesture) {
                EnvironmentGesture.MOVE_EAST -> {
                    focusedAddModeIdx = (focusedAddModeIdx + 1) % options.size
                    vibrate(20L, 110)
                    sfx.playMenuTick()
                    speak(options[focusedAddModeIdx].labelVi)
                }
                EnvironmentGesture.MOVE_WEST -> {
                    focusedAddModeIdx = (focusedAddModeIdx - 1 + options.size) % options.size
                    vibrate(20L, 110)
                    sfx.playMenuTick()
                    speak(options[focusedAddModeIdx].labelVi)
                }
                EnvironmentGesture.EXIT_ENVIRONMENT -> {
                    pendingAddUri = null
                    closeMenuToRoom()
                }
                else -> Unit
            }
        } else if (menuState == EnvironmentMenuState.SAVE_MENU) {
            val options = SaveMenuOption.entries
            when (gesture) {
                EnvironmentGesture.MOVE_EAST -> {
                    focusedSaveOptionIdx = (focusedSaveOptionIdx + 1) % options.size
                    vibrate(20L, 110)
                    sfx.playMenuTick()
                    speak(options[focusedSaveOptionIdx].labelVi)
                }
                EnvironmentGesture.MOVE_WEST -> {
                    focusedSaveOptionIdx = (focusedSaveOptionIdx - 1 + options.size) % options.size
                    vibrate(20L, 110)
                    sfx.playMenuTick()
                    speak(options[focusedSaveOptionIdx].labelVi)
                }
                EnvironmentGesture.EXIT_ENVIRONMENT -> closeMenuToRoom()
                else -> Unit
            }
        } else if (menuState == EnvironmentMenuState.GESTURE_GUIDE) {
            val total = gestureGuideTotalCount()
            when (gesture) {
                EnvironmentGesture.MOVE_EAST -> {
                    focusedGestureIdx = (focusedGestureIdx + 1) % total
                    vibrate(20L, 110)
                    sfx.playMenuTick()
                    speak(describeGestureGuideItem(focusedGestureIdx))
                }
                EnvironmentGesture.MOVE_WEST -> {
                    focusedGestureIdx = (focusedGestureIdx - 1 + total) % total
                    vibrate(20L, 110)
                    sfx.playMenuTick()
                    speak(describeGestureGuideItem(focusedGestureIdx))
                }
                EnvironmentGesture.EXIT_ENVIRONMENT -> closeMenuToRoom()
                else -> Unit
            }
        } else if (menuState == EnvironmentMenuState.GESTURE_REBIND) {
            val targetAction = rebindingAction ?: run {
                menuState = EnvironmentMenuState.GESTURE_GUIDE
                return
            }
            val candidates = EnvironmentGestureId.assignableEntries
            when (gesture) {
                EnvironmentGesture.MOVE_EAST -> {
                    focusedRebindIdx = (focusedRebindIdx + 1) % candidates.size
                    vibrate(20L, 110)
                    sfx.playMenuTick()
                    speak(describeRebindCandidate(targetAction, candidates[focusedRebindIdx]))
                }
                EnvironmentGesture.MOVE_WEST -> {
                    focusedRebindIdx = (focusedRebindIdx - 1 + candidates.size) % candidates.size
                    vibrate(20L, 110)
                    sfx.playMenuTick()
                    speak(describeRebindCandidate(targetAction, candidates[focusedRebindIdx]))
                }
                EnvironmentGesture.EXIT_ENVIRONMENT -> {
                    rebindingAction = null
                    menuState = EnvironmentMenuState.GESTURE_GUIDE
                    vibrate(25L, 130)
                    sfx.playMenuTick()
                    speak(describeGestureGuideItem(focusedGestureIdx))
                }
                else -> Unit
            }
        } else if (menuState == EnvironmentMenuState.SPEAKER_DETAIL) {
            val dev = placedDevices.firstOrNull { it.id == selectedSpeakerId }
            if (dev == null) {
                closeMenuToRoom()
                return
            }
            val items = SpeakerControlItem.entries
            val currentItem = items[focusedControlIdx.coerceIn(0, items.lastIndex)]
            when (gesture) {
                EnvironmentGesture.MOVE_EAST -> {
                    deleteConfirmArmedForId = null
                    focusedControlIdx = (focusedControlIdx + 1) % items.size
                    vibrate(20L, 110)
                    sfx.playMenuTick()
                    speak(describeSpeakerControl(dev, items[focusedControlIdx]))
                }
                EnvironmentGesture.MOVE_WEST -> {
                    deleteConfirmArmedForId = null
                    focusedControlIdx = (focusedControlIdx - 1 + items.size) % items.size
                    vibrate(20L, 110)
                    sfx.playMenuTick()
                    speak(describeSpeakerControl(dev, items[focusedControlIdx]))
                }
                EnvironmentGesture.MOVE_NORTH -> handleSpeakerDetailAdjust(dev, currentItem, isUp = true)
                EnvironmentGesture.MOVE_SOUTH -> handleSpeakerDetailAdjust(dev, currentItem, isUp = false)
                EnvironmentGesture.EXIT_ENVIRONMENT -> {
                    deleteConfirmArmedForId = null
                    menuState = EnvironmentMenuState.SPEAKER_LIST
                    vibrate(25L, 130)
                    speak("Quay lại danh sách loa.")
                    announceFocusedSpeakerItem(placedDevices, focusedSpeakerListIdx)
                }
                else -> Unit
            }
        }
    }

    fun handleSingleFingerDoubleTap() {
        when (menuState) {
            EnvironmentMenuState.ROOM -> {
                if (placedDevices.isEmpty()) {
                    speak("Chưa có loa nào.")
                } else {
                    val nowPlaying = player.toggleAllPlayback()
                    vibrate(30L, 150)
                    speak(if (nowPlaying) "Phát tất cả." else "Tạm dừng tất cả.")
                }
            }
            EnvironmentMenuState.SPEAKER_LIST -> {
                val list = placedDevices
                val total = list.size + 1
                val safeIdx = focusedSpeakerListIdx.coerceIn(0, total - 1)
                if (safeIdx == list.size) {
                    focusedEnvSettingIdx = 0
                    menuState = EnvironmentMenuState.ENVIRONMENT_SETTINGS
                    vibrate(35L, 160)
                    sfx.playMenuOpen()
                    speak("Thiết lập môi trường. ${describeEnvSetting(EnvironmentSettingItem.entries[0])}")
                    return
                }
                val dev = list[safeIdx]
                selectedSpeakerId = dev.id
                focusedControlIdx = 0
                deleteConfirmArmedForId = null
                menuState = EnvironmentMenuState.SPEAKER_DETAIL
                vibrate(35L, 160)
                speak("Loa ${dev.slotIndex + 1}. ${describeSpeakerControl(dev, SpeakerControlItem.entries[0])}")
            }
            EnvironmentMenuState.ENVIRONMENT_SETTINGS -> {
                val items = EnvironmentSettingItem.entries
                val currentItem = items[focusedEnvSettingIdx.coerceIn(0, items.lastIndex)]
                if (currentItem == EnvironmentSettingItem.MOVEMENT_MODE ||
                    currentItem == EnvironmentSettingItem.HEAD_TRACKING ||
                    currentItem == EnvironmentSettingItem.RECENTER_HEAD_TRACKING ||
                    currentItem == EnvironmentSettingItem.HRTF ||
                    currentItem == EnvironmentSettingItem.HEADPHONE_EQ ||
                    currentItem == EnvironmentSettingItem.LIVE_QUALITY ||
                    currentItem == EnvironmentSettingItem.IR_DURATION ||
                    currentItem == EnvironmentSettingItem.PLAYBACK_BUFFER ||
                    currentItem == EnvironmentSettingItem.SIMULATION_THREADS ||
                    currentItem == EnvironmentSettingItem.DSP_THREADS ||
                    currentItem == EnvironmentSettingItem.DOPPLER
                ) {
                    handleEnvSettingAdjust(currentItem, isUp = true)
                } else {
                    speak(describeEnvSetting(currentItem))
                }
            }
            EnvironmentMenuState.FILE_BROWSER -> {
                val list = browserEntries
                if (list.isEmpty()) {
                    closeMenuToRoom()
                    return
                }
                val entry = list[focusedBrowserIdx.coerceIn(0, list.lastIndex)]
                if (entry.isFolder) {
                    vibrate(25L, 130)
                    sfx.playMenuOpen()
                    openBrowserFolder(if (entry.isParent) null else entry.folderKey, announceTitle = true)
                } else {
                    val chosenUri = entry.contentUri ?: return
                    val displayName = entry.displayName.substringBeforeLast('.').ifBlank { "Loa" }
                    promptOrAddAudioFile(chosenUri, displayName)
                }
            }
            EnvironmentMenuState.ADD_MODE_MENU -> {
                val uri = pendingAddUri
                val name = pendingAddName
                pendingAddUri = null
                if (uri == null) {
                    closeMenuToRoom()
                    return
                }
                val option = AddSpeakerModeOption.entries[focusedAddModeIdx.coerceIn(0, AddSpeakerModeOption.entries.lastIndex)]
                loadSelectedAudioFile(uri, name, asStereoPair = option == AddSpeakerModeOption.STEREO_PAIR)
            }
            EnvironmentMenuState.SAVE_MENU -> {
                val option = SaveMenuOption.entries[focusedSaveOptionIdx.coerceIn(0, SaveMenuOption.entries.lastIndex)]
                when (option) {
                    SaveMenuOption.QUICK_SAVE -> {
                        menuState = EnvironmentMenuState.ROOM
                        vibrate(40L, 180)
                        startExportWithName(null)
                    }
                    SaveMenuOption.MANUAL_NAME -> {
                        menuState = EnvironmentMenuState.ROOM
                        vibrate(35L, 160)
                        sfx.playMenuOpen()
                        saveFileNameInput = ""
                        showSaveDialog = true
                        speak("Nhập tên tệp.")
                    }
                    SaveMenuOption.CANCEL -> closeMenuToRoom()
                }
            }
            EnvironmentMenuState.SPEAKER_DETAIL -> {
                val dev = placedDevices.firstOrNull { it.id == selectedSpeakerId } ?: run {
                    closeMenuToRoom()
                    return
                }
                val item = SpeakerControlItem.entries[focusedControlIdx.coerceIn(0, SpeakerControlItem.entries.lastIndex)]
                handleSpeakerDetailActivate(dev, item)
            }
            EnvironmentMenuState.GESTURE_GUIDE -> {
                val actions = EnvironmentRoomAction.entries
                val hasReset = roomGestureMap.hasAnyCustomBinding()
                when {
                    focusedGestureIdx in actions.indices -> {
                        val action = actions[focusedGestureIdx]
                        val candidates = EnvironmentGestureId.assignableEntries
                        val current = roomGestureMap.gestureFor(action)
                        rebindingAction = action
                        focusedRebindIdx = candidates.indexOf(current).coerceAtLeast(0)
                        menuState = EnvironmentMenuState.GESTURE_REBIND
                        vibrate(35L, 160)
                        sfx.playMenuOpen()
                        speak("${action.labelVi}. ${describeRebindCandidate(action, candidates[focusedRebindIdx])}")
                    }
                    hasReset && focusedGestureIdx == actions.size -> {
                        roomGestureMap = EnvironmentGestureBindingsStore.resetAll(context)
                        focusedGestureIdx = 0
                        vibrate(30L, 150)
                        sfx.playAdjustTick(false)
                        speak("Đã đặt lại cử chỉ.")
                    }
                    else -> speak(describeGestureGuideItem(focusedGestureIdx))
                }
            }
            EnvironmentMenuState.GESTURE_REBIND -> {
                val targetAction = rebindingAction ?: run {
                    menuState = EnvironmentMenuState.GESTURE_GUIDE
                    return
                }
                val candidates = EnvironmentGestureId.assignableEntries
                val candidate = candidates[focusedRebindIdx.coerceIn(0, candidates.lastIndex)]
                val res = roomGestureMap.assign(targetAction, candidate)
                roomGestureMap = res.map
                EnvironmentGestureBindingsStore.save(context, res.map)
                rebindingAction = null
                menuState = EnvironmentMenuState.GESTURE_GUIDE
                vibrate(30L, 150)
                sfx.playAdjustTick(true)
                val swapped = res.swappedAction
                if (swapped != null) {
                    speak("Đã đổi ${targetAction.labelVi} và ${swapped.labelVi}.")
                } else {
                    speak("Đã gán ${candidate.labelVi}.")
                }
            }
        }
    }

    fun executeRoomAction(action: EnvironmentRoomAction) {
        when (action) {
            EnvironmentRoomAction.MOVE_NORTH -> {
                if (moveRelativeToFacing) {
                    val yawRad = Math.toRadians(effectiveListenerPose().yawDeg.toDouble())
                    moveListener((sin(yawRad) * stepMeters).toFloat(), (cos(yawRad) * stepMeters).toFloat(), 0f, "Tiến")
                } else {
                    moveListener(0f, stepMeters, 0f, "Bắc")
                }
            }
            EnvironmentRoomAction.MOVE_SOUTH -> {
                if (moveRelativeToFacing) {
                    val yawRad = Math.toRadians(effectiveListenerPose().yawDeg.toDouble())
                    moveListener((-sin(yawRad) * stepMeters).toFloat(), (-cos(yawRad) * stepMeters).toFloat(), 0f, "Lùi")
                } else {
                    moveListener(0f, -stepMeters, 0f, "Nam")
                }
            }
            EnvironmentRoomAction.MOVE_WEST -> {
                if (moveRelativeToFacing) {
                    val yawRad = Math.toRadians(effectiveListenerPose().yawDeg.toDouble())
                    moveListener((-cos(yawRad) * stepMeters).toFloat(), (sin(yawRad) * stepMeters).toFloat(), 0f, "Sang trái")
                } else {
                    moveListener(-stepMeters, 0f, 0f, "Tây")
                }
            }
            EnvironmentRoomAction.MOVE_EAST -> {
                if (moveRelativeToFacing) {
                    val yawRad = Math.toRadians(effectiveListenerPose().yawDeg.toDouble())
                    moveListener((cos(yawRad) * stepMeters).toFloat(), (-sin(yawRad) * stepMeters).toFloat(), 0f, "Sang phải")
                } else {
                    moveListener(stepMeters, 0f, 0f, "Đông")
                }
            }
            EnvironmentRoomAction.MOVE_Z_UP -> moveListener(0f, 0f, stepMeters, "Lên cao")
            EnvironmentRoomAction.MOVE_Z_DOWN -> moveListener(0f, 0f, -stepMeters, "Xuống thấp")

            EnvironmentRoomAction.READ_COORDINATES -> {
                vibrate(25L, 120)
                val held = heldDeviceId?.let { id -> placedDevices.firstOrNull { it.id == id } }
                val nearby = player.findNearestDevice(listenerPose.x, listenerPose.y, listenerPose.z, 0.85f)
                val extra = when {
                    held != null -> " Đang cầm loa ${held.slotIndex + 1}, ${held.displayName}."
                    nearby != null -> " Tại đây có loa ${nearby.slotIndex + 1}, ${nearby.displayName}."
                    else -> ""
                }
                speak("X ${formatCoord(listenerPose.x)}, Y ${formatCoord(listenerPose.y)}, Z ${formatCoord(listenerPose.z)}, trước mặt hướng ${formatFacingVi(effectiveListenerPose().yawDeg)}.$extra")
            }

            EnvironmentRoomAction.READ_ENVIRONMENT_INFO -> {
                vibrate(25L, 120)
                val rt60 = player.readAverageRt60Seconds()
                val rt60Text = if (rt60 != null) " Độ vang trung bình ${formatCoord(rt60)} giây." else ""
                speak("${safePreset.name}, ${placedDevices.size} loa, HRTF $activeHrtfLabel.$rt60Text")
            }

            EnvironmentRoomAction.TOGGLE_STEP_SIZE -> {
                stepMeters = if (stepMeters < 0.75f) 1.0f else 0.5f
                vibrate(30L, 140)
                speak("Cỡ bước ${formatCoord(stepMeters)} mét.")
            }

            EnvironmentRoomAction.EXIT_ENVIRONMENT -> {
                vibrate(40L, 180)
                sfx.playExit()
                onExit()
            }

            EnvironmentRoomAction.TOGGLE_PLAY_ALL -> {
                if (placedDevices.isEmpty()) {
                    speak("Chưa có loa nào.")
                } else {
                    val nowPlaying = player.toggleAllPlayback()
                    vibrate(30L, 150)
                    speak(if (nowPlaying) "Phát tất cả." else "Tạm dừng tất cả.")
                }
            }

            EnvironmentRoomAction.ADD_AUDIO_DEVICE -> {
                if (isLoadingDevice) {
                    speak("Đang nạp tệp.")
                } else if (placedDevices.size >= EnvironmentAudioPlayer.MAX_DEVICES) {
                    vibrate(80L, 240)
                    sfx.playLimitError()
                    speak("Đã đủ ${EnvironmentAudioPlayer.MAX_DEVICES} loa.")
                } else if (EnvironmentFileBrowser.hasAudioStoragePermission(context)) {
                    vibrate(35L, 160)
                    sfx.playMenuOpen()
                    openBrowserFolder(EnvironmentFileBrowser.loadLastFolder(context), announceTitle = true)
                } else {
                    vibrate(35L, 160)
                    sfx.playMenuOpen()
                    showStoragePermissionDialog = true
                    speak("Cần cấp quyền truy cập tệp.")
                }
            }

            EnvironmentRoomAction.PICK_OR_PLACE_DEVICE -> {
                val currentlyHeldId = heldDeviceId
                if (currentlyHeldId == null) {
                    val target = player.findNearestDevice(listenerPose.x, listenerPose.y, listenerPose.z, 0.85f)
                    if (target == null) {
                        vibrate(70L, 220)
                        sfx.playLimitError()
                        speak("Không có loa nào ở tọa độ này.")
                    } else {
                        heldDeviceId = target.id
                        val (hx, hy, hz) = positionInFrontOf(effectiveListenerPose(), 0.4f)
                        player.moveDevice(target.id, hx, hy, hz)
                        vibrate(40L, 180)
                        player.play3dDeviceCue(hx, hy, hz, isPickup = true)
                        speak("Nhấc loa ${target.slotIndex + 1}: ${target.displayName}.")
                    }
                } else {
                    val (px, py, pz) = positionInFrontOf(effectiveListenerPose(), 0.45f)
                    val moved = player.moveDevice(currentlyHeldId, px, py, pz)
                    heldDeviceId = null
                    if (moved != null) {
                        vibrate(50L, 210)
                        player.play3dDeviceCue(moved.x, moved.y, moved.z, isPickup = false)
                        speak("Đặt loa ${moved.slotIndex + 1} tại X ${formatCoord(moved.x)}, Y ${formatCoord(moved.y)}.")
                    } else {
                        speak("Không tìm thấy loa đang cầm.")
                    }
                }
            }

            EnvironmentRoomAction.OPEN_SAVE_MENU -> {
                if (placedDevices.isEmpty()) {
                    vibrate(70L, 220)
                    sfx.playLimitError()
                    speak("Chưa có loa nào để lưu.")
                } else {
                    player.pauseAll()
                    focusedSaveOptionIdx = 0
                    menuState = EnvironmentMenuState.SAVE_MENU
                    vibrate(40L, 180)
                    sfx.playMenuOpen()
                    speak("Lưu tệp. ${SaveMenuOption.entries[0].labelVi}.")
                }
            }

            EnvironmentRoomAction.OPEN_SPEAKER_MENU -> openSpeakerMenu()

            EnvironmentRoomAction.TURN_LEFT -> {
                val nextYaw = ((listenerPose.yawDeg - 45f) + 540f) % 360f - 180f
                val nextPose = listenerPose.copy(yawDeg = nextYaw)
                listenerPose = nextPose
                val effNext = effectiveListenerPose(nextPose)
                player.updateListenerPose(effNext)
                syncHeldSpeakerWithPose(effNext)
                vibrate(25L, 120)
                sfx.playTurnTick()
                speak("Hướng ${formatFacingVi(nextYaw)}")
            }

            EnvironmentRoomAction.TURN_RIGHT -> {
                val nextYaw = ((listenerPose.yawDeg + 45f) + 540f) % 360f - 180f
                val nextPose = listenerPose.copy(yawDeg = nextYaw)
                listenerPose = nextPose
                val effNext = effectiveListenerPose(nextPose)
                player.updateListenerPose(effNext)
                syncHeldSpeakerWithPose(effNext)
                vibrate(25L, 120)
                sfx.playTurnTick()
                speak("Hướng ${formatFacingVi(nextYaw)}")
            }

            EnvironmentRoomAction.SCAN_NEARBY_SPEAKERS -> {
                val list = placedDevices
                if (list.isEmpty()) {
                    vibrate(50L, 180)
                    speak("Chưa có loa nào.")
                } else {
                    val pose = effectiveListenerPose()
                    val summary = list.map { dev ->
                        val dx = dev.x - pose.x
                        val dy = dev.y - pose.y
                        val dist = hypot(dx.toDouble(), dy.toDouble()).toFloat()
                        val absAz = Math.toDegrees(atan2(dx.toDouble(), dy.toDouble())).toFloat()
                        val relAz = ((absAz - pose.yawDeg) + 540f) % 360f - 180f
                        val relDir = when {
                            abs(relAz) < 35f -> "trước mặt"
                            abs(relAz) > 145f -> "sau lưng"
                            relAz > 0f -> "bên phải"
                            else -> "bên trái"
                        }
                        dist to "Loa ${dev.slotIndex + 1} $relDir ${formatCoord(dist)} mét"
                    }.sortedBy { it.first }.joinToString(". ") { it.second }
                    vibrate(25L, 130)
                    speak("$summary.")
                }
            }

            EnvironmentRoomAction.RESET_LISTENER_POSITION -> {
                val resetPose = findSafeListenerSpawnPose(roomDims, safePreset.walls, startZ)
                listenerPose = resetPose
                val effNext = effectiveListenerPose(resetPose)
                player.updateListenerPose(effNext)
                syncHeldSpeakerWithPose(effNext)
                vibrate(30L, 150)
                sfx.playTurnTick()
                speak("Về giữa phòng.")
            }

            EnvironmentRoomAction.RECENTER_HEAD_TRACKING -> {
                if (!headTracker.isAvailable) {
                    vibrate(60L, 200)
                    sfx.playLimitError()
                    speak("Không có cảm biến xoay.")
                } else {
                    if (!headTrackingEnabled) {
                        headTrackingEnabled = true
                        headTracker.start()
                    }
                    headTracker.recenter()
                    headOrientationRef.yawDeg = 0f
                    headOrientationRef.pitchDeg = 0f
                    headOrientationRef.lastUiYawDeg = 0f
                    uiHeadYawDeg = 0f
                    player.updateListenerPose(effectiveListenerPose())
                    vibrate(25L, 140)
                    sfx.playTurnTick()
                    speak("Đã căn giữa.")
                }
            }

            EnvironmentRoomAction.SEEK_ALL_BACKWARD, EnvironmentRoomAction.SEEK_ALL_FORWARD -> {
                val list = placedDevices
                if (list.isEmpty()) {
                    vibrate(50L, 180)
                    speak("Chưa có loa nào.")
                } else {
                    val isFwd = action == EnvironmentRoomAction.SEEK_ALL_FORWARD
                    val delta = if (isFwd) 10f else -10f
                    val seenGroups = HashSet<String>()
                    for (dev in list) {
                        val gid = dev.stereoGroupId
                        if (gid == null || seenGroups.add(gid)) {
                            player.seekDeviceBySeconds(dev.id, delta)
                        }
                    }
                    vibrate(25L, 130)
                    sfx.playAdjustTick(isFwd)
                    speak(if (isFwd) "Tua tới 10 giây." else "Tua lùi 10 giây.")
                }
            }

            EnvironmentRoomAction.TURN_AROUND -> {
                val nextYaw = ((listenerPose.yawDeg + 180f) + 540f) % 360f - 180f
                val nextPose = listenerPose.copy(yawDeg = nextYaw)
                listenerPose = nextPose
                val effNext = effectiveListenerPose(nextPose)
                player.updateListenerPose(effNext)
                syncHeldSpeakerWithPose(effNext)
                vibrate(25L, 120)
                sfx.playTurnTick()
                speak("Hướng ${formatFacingVi(effNext.yawDeg)}")
            }

            EnvironmentRoomAction.RESTART_ALL_SPEAKERS -> {
                val list = placedDevices
                if (list.isEmpty()) {
                    vibrate(50L, 180)
                    speak("Chưa có loa nào.")
                } else {
                    val seenGroups = HashSet<String>()
                    for (dev in list) {
                        val gid = dev.stereoGroupId
                        if (gid == null || seenGroups.add(gid)) {
                            player.seekDeviceBySeconds(dev.id, -(dev.durationSeconds + 1f))
                        }
                    }
                    vibrate(25L, 140)
                    sfx.playAdjustTick(false)
                    speak("Về đầu bài.")
                }
            }

            EnvironmentRoomAction.TOGGLE_HEAD_TRACKING -> {
                handleEnvSettingAdjust(EnvironmentSettingItem.HEAD_TRACKING, isUp = true)
            }

            EnvironmentRoomAction.TOGGLE_MOVEMENT_MODE -> {
                handleEnvSettingAdjust(EnvironmentSettingItem.MOVEMENT_MODE, isUp = true)
            }

            EnvironmentRoomAction.OPEN_ENVIRONMENT_SETTINGS -> {
                focusedEnvSettingIdx = 0
                menuState = EnvironmentMenuState.ENVIRONMENT_SETTINGS
                vibrate(35L, 160)
                sfx.playMenuOpen()
                speak("Thiết lập môi trường. ${describeEnvSetting(EnvironmentSettingItem.entries[0])}")
            }
        }
    }

    fun dispatchPhysicalGesture(gestureId: EnvironmentGestureId) {
        if (gestureId == EnvironmentGestureId.TAP_2_3) {
            focusedGestureIdx = 0
            rebindingAction = null
            menuState = EnvironmentMenuState.GESTURE_GUIDE
            vibrate(35L, 160)
            sfx.playMenuOpen()
            speak("Bảng cử chỉ. ${describeGestureGuideItem(0)}")
            return
        }

        if (menuState != EnvironmentMenuState.ROOM) {
            when (gestureId) {
                EnvironmentGestureId.TAP_1_2 -> handleSingleFingerDoubleTap()
                EnvironmentGestureId.TAP_2_2 -> closeMenuToRoom()
                EnvironmentGestureId.SWIPE_DOWN_LEFT,
                EnvironmentGestureId.SWIPE_UP_LEFT,
                -> handleMenuGesture(EnvironmentGesture.EXIT_ENVIRONMENT)
                EnvironmentGestureId.SWIPE_RIGHT -> handleMenuGesture(EnvironmentGesture.MOVE_EAST)
                EnvironmentGestureId.SWIPE_LEFT -> handleMenuGesture(EnvironmentGesture.MOVE_WEST)
                EnvironmentGestureId.SWIPE_UP -> handleMenuGesture(EnvironmentGesture.MOVE_NORTH)
                EnvironmentGestureId.SWIPE_DOWN -> handleMenuGesture(EnvironmentGesture.MOVE_SOUTH)
                else -> Unit
            }
            return
        }

        val action = roomGestureMap.actionFor(gestureId)
        if (action != null) {
            executeRoomAction(action)
        }
    }

    fun handleRawGestureId(raw: EnvironmentGestureId) {
        val tapFingers = when (raw) {
            EnvironmentGestureId.TAP_1_1 -> 1
            EnvironmentGestureId.TAP_2_1 -> 2
            EnvironmentGestureId.TAP_3_1 -> 3
            EnvironmentGestureId.TAP_4_1 -> 4
            else -> 0
        }
        if (tapFingers > 0) {
            val now = System.currentTimeMillis()
            if (pendingTapFingers == tapFingers && now - lastTapTimeMs <= 420L) {
                pendingTapCount += 1
            } else {
                pendingTapFingers = tapFingers
                pendingTapCount = 1
            }
            lastTapTimeMs = now
            pendingTapJob?.cancel()

            if (menuState != EnvironmentMenuState.ROOM && tapFingers == 1 && pendingTapCount == 2) {
                pendingTapFingers = 0
                pendingTapCount = 0
                lastTapTimeMs = 0L
                dispatchPhysicalGesture(EnvironmentGestureId.TAP_1_2)
                return
            }

            if (pendingTapCount >= 3) {
                val resolved = EnvironmentGestureId.tapFor(tapFingers, 3)
                pendingTapFingers = 0
                pendingTapCount = 0
                lastTapTimeMs = 0L
                if (resolved != null) dispatchPhysicalGesture(resolved)
                return
            }

            val needWaitForTriple = tapFingers >= 2 || roomGestureMap.actionFor(EnvironmentGestureId.TAP_1_3) != null
            if (!needWaitForTriple && tapFingers == 1 && pendingTapCount == 2) {
                pendingTapFingers = 0
                pendingTapCount = 0
                lastTapTimeMs = 0L
                dispatchPhysicalGesture(EnvironmentGestureId.TAP_1_2)
                return
            }

            val scheduledFingers = pendingTapFingers
            val scheduledCount = pendingTapCount
            pendingTapJob = scope.launch {
                delay(380L)
                pendingTapFingers = 0
                pendingTapCount = 0
                lastTapTimeMs = 0L
                val resolved = EnvironmentGestureId.tapFor(scheduledFingers, scheduledCount)
                if (resolved != null) dispatchPhysicalGesture(resolved)
            }
            return
        }

        pendingTapJob?.cancel()
        pendingTapFingers = 0
        pendingTapCount = 0
        lastTapTimeMs = 0L
        dispatchPhysicalGesture(raw)
    }

    val minFirstLegPx = with(density) { 48.dp.toPx() }
    val minSecondLegPx = with(density) { 44.dp.toPx() }
    val minTwoFingerSwipePx = with(density) { 56.dp.toPx() }
    val maxTapMovePx = with(density) { 24.dp.toPx() }

    Dialog(
        onDismissRequest = { if (!isSwitchingQuality) onExit() },
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        BackHandler {
            if (isSwitchingQuality) return@BackHandler
            if (touchExplorationEnabled && !showSaveDialog && !showStoragePermissionDialog && !isExporting) {
                onExit()
            } else if (menuState != EnvironmentMenuState.ROOM) {
                closeMenuToRoom()
            } else {
                val now = System.currentTimeMillis()
                if (now - lastBackPressMs <= 2000L) {
                    onExit()
                } else {
                    lastBackPressMs = now
                    speak("Nhấn lại để thoát.")
                }
            }
        }

        Surface(
            modifier = Modifier.fillMaxSize(),
            color = Color(0xFF0D1117),
            contentColor = Color(0xFFF0F6FC),
        ) {
            if (touchExplorationEnabled) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                    verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    Text(
                        text = safePreset.name,
                        style = MaterialTheme.typography.headlineSmall,
                        fontWeight = FontWeight.Bold,
                    )
                    Text(
                        text = "Tạm tắt TalkBack để điều khiển bằng cử chỉ và giọng đọc riêng.",
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    OutlinedButton(
                        onClick = onExit,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("Thoát môi trường")
                    }
                }
            } else {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .pointerInput(Unit) {
                            awaitPointerEventScope {
                                while (true) {
                                    var event = awaitPointerEvent()
                                    val downChanges = event.changes.filter { it.pressed }
                                    if (downChanges.isEmpty()) continue

                                    val startTimeMs = System.currentTimeMillis()
                                    val pointerStarts = LinkedHashMap<PointerId, Offset>()
                                    val pointerLasts = LinkedHashMap<PointerId, Offset>()
                                    val singlePath = ArrayList<GesturePoint>(64)

                                    for (c in downChanges) {
                                        pointerStarts[c.id] = c.position
                                        pointerLasts[c.id] = c.position
                                        c.consume()
                                    }
                                    if (pointerStarts.size == 1) {
                                        val p = downChanges.first().position
                                        singlePath.add(GesturePoint(p.x, p.y))
                                    }

                                    var maxPointers = pointerStarts.size

                                    while (true) {
                                        event = awaitPointerEvent()
                                        val active = event.changes.filter { it.pressed }
                                        for (c in event.changes) {
                                            if (c.pressed && !pointerStarts.containsKey(c.id)) {
                                                pointerStarts[c.id] = c.position
                                            }
                                            pointerLasts[c.id] = c.position
                                            c.consume()
                                        }
                                        if (pointerStarts.size > maxPointers) {
                                            maxPointers = pointerStarts.size
                                        }
                                        if (maxPointers == 1 && active.size == 1) {
                                            val p = active.first().position
                                            singlePath.add(GesturePoint(p.x, p.y))
                                        }
                                        if (active.isEmpty()) break
                                    }

                                    val durationMs = System.currentTimeMillis() - startTimeMs
                                    val recognized = if (maxPointers >= 2) {
                                        var sumDx = 0f
                                        var sumDy = 0f
                                        var count = 0
                                        for ((id, startPos) in pointerStarts) {
                                            val endPos = pointerLasts[id] ?: continue
                                            sumDx += (endPos.x - startPos.x)
                                            sumDy += (endPos.y - startPos.y)
                                            count++
                                        }
                                        if (count > 0) {
                                            EnvironmentGestureClassifier.classifyMultiFingerId(
                                                fingerCount = maxPointers.coerceIn(2, 4),
                                                dxAvg = sumDx / count,
                                                dyAvg = sumDy / count,
                                                durationMs = durationMs,
                                                minSwipePx = minTwoFingerSwipePx,
                                                maxTapMovePx = maxTapMovePx,
                                            )
                                        } else {
                                            null
                                        }
                                    } else {
                                        EnvironmentGestureClassifier.classifySingleFingerId(
                                            points = singlePath,
                                            minFirstLegPx = minFirstLegPx,
                                            minSecondLegPx = minSecondLegPx,
                                            durationMs = durationMs,
                                            maxTapMovePx = maxTapMovePx,
                                        )
                                    }

                                    if (recognized != null) {
                                        handleRawGestureId(recognized)
                                    }
                                }
                            }
                        },
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(20.dp),
                        verticalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            val modeTag = when (menuState) {
                                EnvironmentMenuState.ROOM -> safePreset.name
                                EnvironmentMenuState.SPEAKER_LIST -> "Menu loa (${placedDevices.size}/${EnvironmentAudioPlayer.MAX_DEVICES})"
                                EnvironmentMenuState.SPEAKER_DETAIL -> {
                                    val dev = placedDevices.firstOrNull { it.id == selectedSpeakerId }
                                    if (dev != null) "Loa ${dev.slotIndex + 1} · ${dev.displayName}" else "Điều khiển loa"
                                }
                                EnvironmentMenuState.ENVIRONMENT_SETTINGS -> "Thiết lập môi trường"
                                EnvironmentMenuState.FILE_BROWSER -> "Chọn tệp · $browserTitle"
                                EnvironmentMenuState.ADD_MODE_MENU -> "Chọn kiểu đặt loa"
                                EnvironmentMenuState.SAVE_MENU -> "Lưu âm thanh 3D"
                                EnvironmentMenuState.GESTURE_GUIDE -> "Bảng cử chỉ"
                                EnvironmentMenuState.GESTURE_REBIND -> rebindingAction?.labelVi ?: "Đổi cử chỉ"
                            }
                            Text(
                                text = modeTag,
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = "X: ${formatCoord(listenerPose.x)}m · Y: ${formatCoord(listenerPose.y)}m · Z: ${formatCoord(listenerPose.z)}m · Trước mặt: ${formatFacingVi(effectiveListenerPose(hYaw = if (headTrackingEnabled) uiHeadYawDeg else 0f).yawDeg)}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = Color(0xFF8B949E),
                            )
                            Text(
                                text = "Loa: ${placedDevices.size}/${EnvironmentAudioPlayer.MAX_DEVICES} · ${if (isPlaying) "Đang phát" else "Tạm dừng"} · Bước ${formatCoord(stepMeters)}m",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFF58A6FF),
                            )
                            Text("HRTF: $activeHrtfLabel", style = MaterialTheme.typography.bodySmall, color = Color(0xFF8B949E))
                        }

                        if (menuState == EnvironmentMenuState.ROOM) {
                            Canvas(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f)
                                    .padding(vertical = 20.dp),
                            ) {
                                val pad = 32f
                                val availW = (size.width - pad * 2f).coerceAtLeast(10f)
                                val availH = (size.height - pad * 2f).coerceAtLeast(10f)
                                val scale = minOf(availW / roomDims.widthX, availH / roomDims.lengthY)
                                val rectW = roomDims.widthX * scale
                                val rectH = roomDims.lengthY * scale
                                val left = (size.width - rectW) / 2f
                                val top = (size.height - rectH) / 2f
                                val right = left + rectW
                                val bottom = top + rectH

                                val solidColor = Color(0xFF58A6FF)
                                val openColor = Color(0xFF30363D)
                                val dash = PathEffect.dashPathEffect(floatArrayOf(14f, 12f), 0f)

                                drawLine(if (safePreset.hasNorthWall) solidColor else openColor, Offset(left, top), Offset(right, top), strokeWidth = 6f, pathEffect = if (safePreset.hasNorthWall) null else dash)
                                drawLine(if (safePreset.hasSouthWall) solidColor else openColor, Offset(left, bottom), Offset(right, bottom), strokeWidth = 6f, pathEffect = if (safePreset.hasSouthWall) null else dash)
                                drawLine(if (safePreset.hasWestWall) solidColor else openColor, Offset(left, top), Offset(left, bottom), strokeWidth = 6f, pathEffect = if (safePreset.hasWestWall) null else dash)
                                drawLine(if (safePreset.hasEastWall) solidColor else openColor, Offset(right, top), Offset(right, bottom), strokeWidth = 6f, pathEffect = if (safePreset.hasEastWall) null else dash)

                                fun toCanvas(ax: Float, ay: Float): Offset {
                                    val cx = left + (ax + roomDims.widthX * 0.5f) * scale
                                    val cy = bottom - (ay + roomDims.lengthY * 0.5f) * scale
                                    return Offset(cx, cy)
                                }

                                safePreset.walls.forEach { wall ->
                                    val rad = Math.toRadians(wall.yawDeg.toDouble())
                                    val halfW = wall.width * 0.5f
                                    val dxW = (cos(rad) * halfW).toFloat()
                                    val dyW = (sin(rad) * halfW).toFloat()
                                    val p1 = toCanvas(wall.centerX - dxW, wall.centerY - dyW)
                                    val p2 = toCanvas(wall.centerX + dxW, wall.centerY + dyW)
                                    drawLine(
                                        color = Color(0xFFD29922),
                                        start = p1,
                                        end = p2,
                                        strokeWidth = (wall.thickness * scale).coerceIn(5f, 16f),
                                    )
                                }

                                placedDevices.forEach { dev ->
                                    val pt = toCanvas(dev.x, dev.y)
                                    val isHeld = dev.id == heldDeviceId
                                    val color = when {
                                        isHeld -> Color(0xFFF0883E)
                                        dev.muted || !dev.isPlaying -> Color(0xFF6E7681)
                                        else -> Color(0xFF3FB950)
                                    }
                                    drawCircle(
                                        color = color,
                                        radius = if (isHeld) 16f else 12f,
                                        center = pt,
                                    )
                                }

                                val lp = toCanvas(listenerPose.x, listenerPose.y)
                                val displayYawDeg = listenerPose.yawDeg + if (headTrackingEnabled) uiHeadYawDeg else 0f
                                val yawRad = Math.toRadians(displayYawDeg.toDouble())
                                val arrowEnd = Offset(
                                    lp.x + (sin(yawRad) * 28.0).toFloat(),
                                    lp.y - (cos(yawRad) * 28.0).toFloat(),
                                )
                                drawCircle(color = Color(0xFFFFFFFF), radius = 13f, center = lp)
                                drawCircle(color = Color(0xFF58A6FF), radius = 22f, center = lp, style = Stroke(width = 3f))
                                drawLine(color = Color(0xFFFFFFFF), start = lp, end = arrowEnd, strokeWidth = 5f)
                            }
                        } else {
                            // Visual readout of current eyes-free menu focus
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .weight(1f)
                                    .padding(vertical = 16.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp, Alignment.CenterVertically),
                            ) {
                                if (menuState == EnvironmentMenuState.FILE_BROWSER) {
                                    val startIdx = (focusedBrowserIdx - 3).coerceAtLeast(0)
                                    val endIdx = (startIdx + 7).coerceAtMost(browserEntries.size)
                                    for (i in startIdx until endIdx) {
                                        val entry = browserEntries[i]
                                        val focused = i == focusedBrowserIdx
                                        val prefix = if (entry.isFolder) "📁 " else "🎵 "
                                        Text(
                                            text = "${if (focused) "▶ " else "   "}$prefix${entry.displayName}",
                                            style = MaterialTheme.typography.bodyLarge,
                                            fontWeight = if (focused) FontWeight.Bold else FontWeight.Normal,
                                            color = if (focused) Color(0xFF58A6FF) else Color(0xFF8B949E),
                                        )
                                    }
                                } else if (menuState == EnvironmentMenuState.ADD_MODE_MENU) {
                                    AddSpeakerModeOption.entries.forEachIndexed { idx, opt ->
                                        val focused = idx == focusedAddModeIdx
                                        Text(
                                            text = "${if (focused) "▶ " else "   "}${opt.labelVi}",
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = if (focused) FontWeight.Bold else FontWeight.Normal,
                                            color = if (focused) Color(0xFF58A6FF) else Color(0xFF8B949E),
                                        )
                                    }
                                } else if (menuState == EnvironmentMenuState.SAVE_MENU) {
                                    SaveMenuOption.entries.forEachIndexed { idx, opt ->
                                        val focused = idx == focusedSaveOptionIdx
                                        Text(
                                            text = "${if (focused) "▶ " else "   "}${opt.labelVi}",
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = if (focused) FontWeight.Bold else FontWeight.Normal,
                                            color = if (focused) Color(0xFF58A6FF) else Color(0xFF8B949E),
                                        )
                                    }
                                } else if (menuState == EnvironmentMenuState.SPEAKER_LIST) {
                                    placedDevices.forEachIndexed { idx, dev ->
                                        val focused = idx == focusedSpeakerListIdx
                                        Text(
                                            text = "${if (focused) "▶ " else "   "}Loa ${dev.slotIndex + 1}: ${dev.displayName} (${(dev.gain * 100f).roundToInt()}%)",
                                            style = MaterialTheme.typography.bodyLarge,
                                            fontWeight = if (focused) FontWeight.Bold else FontWeight.Normal,
                                            color = if (focused) Color(0xFF58A6FF) else Color(0xFF8B949E),
                                        )
                                    }
                                    val envFocused = focusedSpeakerListIdx == placedDevices.size
                                    Text(
                                        text = "${if (envFocused) "▶ " else "   "}Thiết lập môi trường",
                                        style = MaterialTheme.typography.bodyLarge,
                                        fontWeight = if (envFocused) FontWeight.Bold else FontWeight.Normal,
                                        color = if (envFocused) Color(0xFF58A6FF) else Color(0xFF8B949E),
                                    )
                                } else if (menuState == EnvironmentMenuState.ENVIRONMENT_SETTINGS) {
                                    val items = EnvironmentSettingItem.entries
                                    val focusedItem = items[focusedEnvSettingIdx.coerceIn(0, items.lastIndex)]
                                    Text(
                                        text = "Mục ${focusedEnvSettingIdx + 1}/${items.size}: ${focusedItem.titleVi}",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = Color(0xFF58A6FF),
                                    )
                                    Text(
                                        text = describeEnvSetting(focusedItem),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = Color(0xFFC9D1D9),
                                    )
                                } else if (menuState == EnvironmentMenuState.GESTURE_GUIDE) {
                                    val total = gestureGuideTotalCount()
                                    val safeIdx = focusedGestureIdx.coerceIn(0, (total - 1).coerceAtLeast(0))
                                    Text(
                                        text = "Mục ${safeIdx + 1}/$total",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = Color(0xFF58A6FF),
                                    )
                                    Text(
                                        text = describeGestureGuideItem(safeIdx),
                                        style = MaterialTheme.typography.bodyMedium,
                                        color = Color(0xFFC9D1D9),
                                    )
                                } else if (menuState == EnvironmentMenuState.GESTURE_REBIND) {
                                    val targetAction = rebindingAction
                                    val candidates = EnvironmentGestureId.assignableEntries
                                    val safeIdx = focusedRebindIdx.coerceIn(0, candidates.lastIndex)
                                    if (targetAction != null) {
                                        Text(
                                            text = "Cử chỉ ${safeIdx + 1}/${candidates.size}",
                                            style = MaterialTheme.typography.titleMedium,
                                            fontWeight = FontWeight.Bold,
                                            color = Color(0xFF58A6FF),
                                        )
                                        Text(
                                            text = describeRebindCandidate(targetAction, candidates[safeIdx]),
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = Color(0xFFC9D1D9),
                                        )
                                    }
                                } else {
                                    val dev = placedDevices.firstOrNull { it.id == selectedSpeakerId }
                                    val items = SpeakerControlItem.entries
                                    val focusedItem = items[focusedControlIdx.coerceIn(0, items.lastIndex)]
                                    Text(
                                        text = "Mục ${focusedControlIdx + 1}/${items.size}: ${focusedItem.titleVi}",
                                        style = MaterialTheme.typography.titleMedium,
                                        fontWeight = FontWeight.Bold,
                                        color = Color(0xFF58A6FF),
                                    )
                                    if (dev != null) {
                                        Text(
                                            text = describeSpeakerControl(dev, focusedItem),
                                            style = MaterialTheme.typography.bodyMedium,
                                            color = Color(0xFFC9D1D9),
                                        )
                                    }
                                }
                            }
                        }

                        if (lastSpokenText.isNotBlank()) {
                            Text(
                                text = lastSpokenText,
                                style = MaterialTheme.typography.bodyMedium,
                                color = Color(0xFFD2A8FF),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .background(Color(0xFF161B22), MaterialTheme.shapes.medium)
                                    .padding(12.dp),
                            )
                        }
                    }
                }
            }

            if (showSaveDialog) {
                val ext = remember { SettingsManager.getAudioFormatExt(context) }
                val defaultStem = remember(safePreset.name) {
                    FileExportManager.buildSaveFileName(safePreset.name, ext).substringBeforeLast('.')
                }
                AlertDialog(
                    onDismissRequest = { showSaveDialog = false },
                    title = { Text("Lưu âm thanh 3D") },
                    text = {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .swipeDownLeftToExit(minFirstLegPx, minSecondLegPx) {
                                    showSaveDialog = false
                                    sfx.playMenuClose()
                                    speak("Về phòng.")
                                },
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            OutlinedTextField(
                                value = saveFileNameInput,
                                onValueChange = { saveFileNameInput = it },
                                label = { Text("Tên tệp (.$ext)") },
                                placeholder = { Text(defaultStem) },
                                singleLine = true,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .semantics { contentDescription = "Tên tệp lưu, để trống sẽ tự dùng tên mặc định" },
                            )
                        }
                    },
                    confirmButton = {
                        TextButton(onClick = { startExportWithName(saveFileNameInput) }) { Text("Lưu") }
                    },
                    dismissButton = {
                        TextButton(onClick = { showSaveDialog = false }) { Text("Hủy") }
                    },
                )
            }

            if (showStoragePermissionDialog) {
                AlertDialog(
                    onDismissRequest = { showStoragePermissionDialog = false },
                    title = { Text("Cần quyền truy cập tệp") },
                    text = {
                        Text(
                            "Cấp quyền truy cập tệp một lần để duyệt thư mục và chọn nhạc trực tiếp trong môi trường 3D mà không cần bật tắt TalkBack.",
                            modifier = Modifier.swipeDownLeftToExit(minFirstLegPx, minSecondLegPx) {
                                showStoragePermissionDialog = false
                                sfx.playMenuClose()
                                speak("Về phòng.")
                            },
                        )
                    },
                    confirmButton = {
                        TextButton(
                            onClick = {
                                showStoragePermissionDialog = false
                                audioPermissionLauncher.launch(EnvironmentFileBrowser.requiredAudioPermission())
                            },
                        ) { Text("Cấp quyền") }
                    },
                    dismissButton = {
                        TextButton(
                            onClick = {
                                showStoragePermissionDialog = false
                                audioPickerLauncher.launch(arrayOf("audio/*", "video/*"))
                            },
                        ) { Text("Bộ chọn hệ thống") }
                    },
                )
            }

            if (isSwitchingQuality) {
                AlertDialog(
                    onDismissRequest = {},
                    properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
                    title = { Text("Đang chuẩn bị chất lượng âm thanh") },
                    text = { LinearProgressIndicator(Modifier.fillMaxWidth()) },
                    confirmButton = {},
                )
            }

            if (isExporting) {
                AlertDialog(
                    onDismissRequest = { cancelExport() },
                    title = { Text(if (exportStopping) "Đang dừng lưu" else "Đang lưu âm thanh 3D") },
                    text = {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Text("Tiến độ: ${(exportProgress * 100f).roundToInt()}%")
                            LinearProgressIndicator(
                                progress = { exportProgress },
                                modifier = Modifier.fillMaxWidth(),
                            )
                        }
                    },
                    confirmButton = {},
                    dismissButton = {
                        TextButton(onClick = { cancelExport() }, enabled = !exportStopping) { Text("Hủy") }
                    },
                )
            }

        }
    }
}

private fun formatCoord(value: Float): String {
    val r = round(value * 10f) / 10f
    return if (r == r.toInt().toFloat()) r.toInt().toString() else r.toString().replace('.', ',')
}

private fun formatTimeVi(seconds: Float): String {
    val total = seconds.roundToInt().coerceAtLeast(0)
    val mins = total / 60
    val secs = total % 60
    return if (mins > 0) "$mins phút $secs giây" else "$secs giây"
}

/**
 * Universal sub-screen exit gesture: single-finger swipe Down then Left (↓←) exits back out.
 */
private fun Modifier.swipeDownLeftToExit(
    minFirstLegPx: Float,
    minSecondLegPx: Float,
    onExit: () -> Unit,
): Modifier = pointerInput(minFirstLegPx, minSecondLegPx) {
    awaitPointerEventScope {
        while (true) {
            var event = awaitPointerEvent()
            val down = event.changes.filter { it.pressed }
            if (down.size != 1) continue
            val path = ArrayList<GesturePoint>(48)
            path.add(GesturePoint(down.first().position.x, down.first().position.y))
            var multiTouch = false
            while (true) {
                event = awaitPointerEvent()
                val active = event.changes.filter { it.pressed }
                if (active.size > 1) multiTouch = true
                if (!multiTouch && active.size == 1) {
                    path.add(GesturePoint(active.first().position.x, active.first().position.y))
                }
                if (active.isEmpty()) break
            }
            if (!multiTouch) {
                val g = EnvironmentGestureClassifier.classifySingleFinger(
                    points = path,
                    minFirstLegPx = minFirstLegPx,
                    minSecondLegPx = minSecondLegPx,
                )
                if (g == EnvironmentGesture.READ_COORDINATES) {
                    onExit()
                }
            }
        }
    }
}

