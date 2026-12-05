package com.aistudio.mediatool.ui.screens

import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.provider.OpenableColumns
import android.speech.tts.TextToSpeech
import android.view.accessibility.AccessibilityManager
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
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
import com.aistudio.mediatool.core.spatial.environment.EnvironmentAudioPlayer
import com.aistudio.mediatool.core.spatial.environment.EnvironmentGesture
import com.aistudio.mediatool.core.spatial.environment.EnvironmentGestureClassifier
import com.aistudio.mediatool.core.spatial.environment.GesturePoint
import com.aistudio.mediatool.core.spatial.environment.ListenerPose
import com.aistudio.mediatool.core.spatial.environment.RoomDimensions
import com.aistudio.mediatool.core.spatial.environment.SavedEnvironmentPreset
import java.util.Locale
import kotlin.math.cos
import kotlin.math.round
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.coroutines.launch

private enum class EnvironmentMenuState {
    ROOM,
    SPEAKER_LIST,
    SPEAKER_DETAIL,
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
    onExit: () -> Unit,
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val scope = rememberCoroutineScope()

    val safePreset = remember(preset) { preset.normalized() }
    val roomDims = remember(safePreset) { RoomDimensions(safePreset.widthX, safePreset.lengthY, safePreset.heightZ) }

    val player = remember(safePreset.id) { EnvironmentAudioPlayer(context, safePreset) }
    val sfx = remember { EnvironmentSoundEffects(context) }
    val hostView = LocalView.current
    val floorMat = safePreset.floorMaterial ?: safePreset.defaultMaterial
    val isSoftFloor = !safePreset.hasFloor || floorMat == AcousticMaterialPreset.CARPET || floorMat == AcousticMaterialPreset.HEAVY_CURTAIN || floorMat == AcousticMaterialPreset.ACOUSTIC_FOAM
    val placedDevices by player.placedDevices.collectAsState()
    val isPlaying by player.isPlaying.collectAsState()

    val startZ = remember(roomDims) { 1.65f.coerceIn(0.4f, roomDims.heightZ - 0.25f) }
    var listenerPose by remember(safePreset.id) {
        mutableStateOf(ListenerPose(x = 0f, y = 0f, z = startZ, yawDeg = 0f))
    }
    var stepMeters by remember { mutableFloatStateOf(0.5f) }
    var heldDeviceId by remember { mutableStateOf<String?>(null) }
    var isLoadingDevice by remember { mutableStateOf(false) }
    var lastSpokenText by remember { mutableStateOf("") }
    var lastBackPressMs by remember { mutableLongStateOf(0L) }

    // Double-tap tracking for 1-finger and 2-finger taps
    var lastSingleTapMs by remember { mutableLongStateOf(0L) }
    var lastTwoFingerTapMs by remember { mutableLongStateOf(0L) }

    // Eyes-free per-speaker menu state
    var menuState by remember { mutableStateOf(EnvironmentMenuState.ROOM) }
    var focusedSpeakerListIdx by remember { mutableIntStateOf(0) }
    var selectedSpeakerId by remember { mutableStateOf<String?>(null) }
    var focusedControlIdx by remember { mutableIntStateOf(0) }
    var deleteConfirmArmedForId by remember { mutableStateOf<String?>(null) }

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
                vibrator.vibrate(VibrationEffect.createOneShot(durationMs, amplitude.coerceIn(1, 255)))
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

    DisposableEffect(Unit) {
        onDispose {
            sfx.close()
            runCatching {
                tts.stop()
                tts.shutdown()
            }
            scope.launch { player.release() }
        }
    }

    LaunchedEffect(ttsReady, touchExplorationEnabled) {
        player.updateListenerPose(listenerPose)
        if (ttsReady && !touchExplorationEnabled && !announcedWelcome) {
            announcedWelcome = true
            sfx.playEnter()
            speak(
                "Đã vào ${safePreset.name}. Đang đứng ở trung tâm, X 0, Y 0, cao ${formatCoord(listenerPose.z)} mét, hướng Bắc.",
            )
        }
    }

    val audioPickerLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        if (uri == null) {
            speak("Đã hủy chọn tệp.")
            return@rememberLauncherForActivityResult
        }
        val displayName = resolveDisplayName(context, uri)
        val pos = listenerPose
        isLoadingDevice = true
        speak("Đang nạp $displayName...")
        scope.launch {
            val result = player.addDeviceAt(uri, displayName, pos.x, pos.y, pos.z)
            isLoadingDevice = false
            result.onSuccess { dev ->
                vibrate(45L, 200)
                sfx.playDevicePlace()
                speak(
                    "Đã đặt loa ${dev.slotIndex + 1}, ${dev.displayName}, tại X ${formatCoord(dev.x)}, Y ${formatCoord(dev.y)}, cao ${formatCoord(dev.z)} mét.",
                )
            }.onFailure { err ->
                vibrate(90L, 255)
                sfx.playLimitError()
                speak(err.message ?: "Không nạp được tệp âm thanh.")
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
        if (list.isEmpty()) return
        val safeIdx = idx.coerceIn(0, list.lastIndex)
        val dev = list[safeIdx]
        val state = when {
            dev.muted -> "đang tắt tiếng"
            !dev.isPlaying -> "đang tạm dừng"
            dev.solo -> "đang nghe riêng"
            else -> "đang phát"
        }
        speak("Loa ${dev.slotIndex + 1}, ${dev.displayName}, $state, âm lượng ${(dev.gain * 100f).roundToInt()} phần trăm.")
    }

    fun describeSpeakerControl(
        dev: EnvironmentAudioPlayer.PlacedAudioDevice,
        item: SpeakerControlItem,
    ): String = when (item) {
        SpeakerControlItem.PLAY_PAUSE ->
            "${item.titleVi}: ${if (dev.isPlaying) "Đang phát" else "Đang tạm dừng"}. Chạm đúp để đổi."
        SpeakerControlItem.SEEK -> {
            val pair = player.getDeviceTimeSeconds(dev.id)
            if (pair != null) {
                "${item.titleVi}: ${formatTimeVi(pair.first)} trên ${formatTimeVi(pair.second)}. Vuốt lên tua tới, vuốt xuống tua lùi."
            } else {
                "${item.titleVi}. Vuốt lên tua tới, vuốt xuống tua lùi."
            }
        }
        SpeakerControlItem.LOOP ->
            "${item.titleVi}: ${if (dev.looping) "Đang bật" else "Đang tắt"}."
        SpeakerControlItem.VOLUME ->
            "${item.titleVi}: ${(dev.gain * 100f).roundToInt()} phần trăm. Vuốt lên tăng, vuốt xuống giảm."
        SpeakerControlItem.MUTE ->
            "${item.titleVi}: ${if (dev.muted) "Đang bật" else "Đang tắt"}."
        SpeakerControlItem.SOLO ->
            "${item.titleVi}: ${if (dev.solo) "Đang bật" else "Đang tắt"}."
        SpeakerControlItem.SOURCE_WIDTH ->
            "${item.titleVi}: ${formatCoord(dev.radiusM)} mét. Vuốt lên mở rộng, vuốt xuống thu gọn."
        SpeakerControlItem.DIRECTIVITY ->
            "${item.titleVi}: ${(dev.directivityWeight * 100f).roundToInt()} phần trăm. Vuốt lên tập trung, vuốt xuống tỏa đều."
        SpeakerControlItem.SPEAKER_YAW ->
            "${item.titleVi}: hướng ${formatFacingVi(dev.yawDeg)}. Vuốt lên hoặc xuống để xoay."
        SpeakerControlItem.TELEMETRY ->
            "${item.titleVi}. Chạm đúp để đọc khoảng cách, độ chắn tường và độ vang."
        SpeakerControlItem.TELEPORT_TO_SPEAKER ->
            "${item.titleVi}. Chạm đúp để đứng ngay cạnh loa."
        SpeakerControlItem.DELETE_SPEAKER ->
            "${item.titleVi}. Chạm đúp để xóa loa khỏi phòng."
    }

    fun closeMenuToRoom() {
        menuState = EnvironmentMenuState.ROOM
        deleteConfirmArmedForId = null
        vibrate(30L, 140)
        sfx.playMenuClose()
        speak("Đã quay lại căn phòng.")
    }

    fun openSpeakerMenu() {
        if (placedDevices.isEmpty()) {
            vibrate(70L, 220)
            sfx.playLimitError()
            speak("Chưa có loa nào trong phòng. Vuốt hai ngón lên để chọn tệp đặt loa.")
            return
        }
        menuState = EnvironmentMenuState.SPEAKER_LIST
        focusedSpeakerListIdx = focusedSpeakerListIdx.coerceIn(0, placedDevices.lastIndex)
        deleteConfirmArmedForId = null
        vibrate(35L, 160)
        sfx.playMenuOpen()
        val dev = placedDevices[focusedSpeakerListIdx]
        speak(
            "Menu kiểm soát loa, có ${placedDevices.size} loa. Vuốt trái phải chọn loa, chạm đúp để chỉnh, vuốt xuống rồi sang trái để về phòng. Đang ở Loa ${dev.slotIndex + 1}, ${dev.displayName}.",
        )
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
        val next = listenerPose.copy(
            x = rawX.coerceIn(-halfX, halfX),
            y = rawY.coerceIn(-halfY, halfY),
            z = rawZ.coerceIn(minZ, maxZ),
        )
        listenerPose = next
        player.updateListenerPose(next)

        if (hitWall) {
            vibrate(75L, 240)
            sfx.playWallBump()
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
            vibrate(20L, 110)
            if (dz != 0f) {
                sfx.playElevate(dz > 0f)
            } else {
                sfx.playFootstep(isSoftFloor)
            }
            val nearby = if (heldDeviceId == null) player.findNearestDevice(next.x, next.y, next.z, 0.75f) else null
            if (dz != 0f) {
                speak("Cao ${formatCoord(next.z)} mét")
            } else if (nearby != null) {
                speak("$dirName. Gần loa ${nearby.slotIndex + 1}: ${nearby.displayName}")
            } else {
                speak(dirName)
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
                speak("Chạm đúp một ngón để thực hiện ${item.titleVi}.")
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
                    speak(
                        "Loa ${dev.slotIndex + 1} ở X ${formatCoord(dev.x)}, Y ${formatCoord(dev.y)}, cao ${formatCoord(dev.z)} mét. Khoảng cách ${formatCoord(t.distanceMeters)} mét. Mức bị tường chắn $occPct phần trăm. Độ vang trung bình ${formatCoord(t.averageRt60Seconds)} giây.",
                    )
                }
            }

            SpeakerControlItem.TELEPORT_TO_SPEAKER -> {
                val targetPose = listenerPose.copy(x = dev.x, y = dev.y, z = dev.z).clampedTo(roomDims)
                listenerPose = targetPose
                player.updateListenerPose(targetPose)
                menuState = EnvironmentMenuState.ROOM
                deleteConfirmArmedForId = null
                vibrate(40L, 180)
                speak("Đã di chuyển tới cạnh loa ${dev.slotIndex + 1}, ${dev.displayName}, tại X ${formatCoord(targetPose.x)}, Y ${formatCoord(targetPose.y)}.")
            }

            SpeakerControlItem.DELETE_SPEAKER -> {
                if (deleteConfirmArmedForId != dev.id) {
                    deleteConfirmArmedForId = dev.id
                    vibrate(40L, 180)
                    speak("Chạm đúp một ngón lần nữa để xác nhận xóa loa ${dev.slotIndex + 1}, ${dev.displayName}.")
                } else {
                    deleteConfirmArmedForId = null
                    if (heldDeviceId == dev.id) heldDeviceId = null
                    player.removeDevice(dev.id)
                    vibrate(60L, 220)
                    sfx.playLimitError()
                    val remaining = player.placedDevices.value
                    if (remaining.isEmpty()) {
                        menuState = EnvironmentMenuState.ROOM
                        speak("Đã xóa loa ${dev.slotIndex + 1}. Phòng hiện không còn loa nào, quay lại căn phòng.")
                    } else {
                        menuState = EnvironmentMenuState.SPEAKER_LIST
                        focusedSpeakerListIdx = focusedSpeakerListIdx.coerceIn(0, remaining.lastIndex)
                        speak("Đã xóa loa ${dev.slotIndex + 1}. Quay lại danh sách loa.")
                    }
                }
            }

            else -> {
                speak(describeSpeakerControl(dev, item))
            }
        }
    }

    fun handleMenuGesture(gesture: EnvironmentGesture) {
        // Down-then-Left (↓←) ALWAYS returns straight back to the room from any menu level.
        if (gesture == EnvironmentGesture.READ_COORDINATES) {
            closeMenuToRoom()
            return
        }

        if (menuState == EnvironmentMenuState.SPEAKER_LIST) {
            val list = placedDevices
            if (list.isEmpty()) {
                closeMenuToRoom()
                return
            }
            when (gesture) {
                EnvironmentGesture.MOVE_EAST -> {
                    focusedSpeakerListIdx = (focusedSpeakerListIdx + 1) % list.size
                    vibrate(20L, 110)
                    sfx.playMenuTick()
                    announceFocusedSpeakerItem(list, focusedSpeakerListIdx)
                }
                EnvironmentGesture.MOVE_WEST -> {
                    focusedSpeakerListIdx = (focusedSpeakerListIdx - 1 + list.size) % list.size
                    vibrate(20L, 110)
                    sfx.playMenuTick()
                    announceFocusedSpeakerItem(list, focusedSpeakerListIdx)
                }
                EnvironmentGesture.EXIT_ENVIRONMENT -> closeMenuToRoom()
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
                    speak("Chưa có loa nào trong phòng. Vuốt hai ngón lên để chọn tệp.")
                } else {
                    val nowPlaying = player.toggleAllPlayback()
                    vibrate(30L, 150)
                    speak(if (nowPlaying) "Đang phát tất cả các loa." else "Đã tạm dừng tất cả các loa.")
                }
            }
            EnvironmentMenuState.SPEAKER_LIST -> {
                val list = placedDevices
                if (list.isEmpty()) {
                    closeMenuToRoom()
                    return
                }
                val dev = list[focusedSpeakerListIdx.coerceIn(0, list.lastIndex)]
                selectedSpeakerId = dev.id
                focusedControlIdx = 0
                deleteConfirmArmedForId = null
                menuState = EnvironmentMenuState.SPEAKER_DETAIL
                vibrate(35L, 160)
                speak(
                    "Đang chỉnh loa ${dev.slotIndex + 1}, ${dev.displayName}. ${describeSpeakerControl(dev, SpeakerControlItem.entries[0])}",
                )
            }
            EnvironmentMenuState.SPEAKER_DETAIL -> {
                val dev = placedDevices.firstOrNull { it.id == selectedSpeakerId } ?: run {
                    closeMenuToRoom()
                    return
                }
                val item = SpeakerControlItem.entries[focusedControlIdx.coerceIn(0, SpeakerControlItem.entries.lastIndex)]
                handleSpeakerDetailActivate(dev, item)
            }
        }
    }

    fun handleTwoFingerDoubleTap() {
        if (menuState == EnvironmentMenuState.ROOM) {
            openSpeakerMenu()
        } else {
            closeMenuToRoom()
        }
    }

    fun handleGesture(gesture: EnvironmentGesture) {
        val now = System.currentTimeMillis()
        if (gesture == EnvironmentGesture.SINGLE_TAP) {
            if (now - lastSingleTapMs <= 380L) {
                lastSingleTapMs = 0L
                handleSingleFingerDoubleTap()
            } else {
                lastSingleTapMs = now
            }
            return
        }
        if (gesture == EnvironmentGesture.TWO_FINGER_TAP) {
            if (now - lastTwoFingerTapMs <= 420L) {
                lastTwoFingerTapMs = 0L
                handleTwoFingerDoubleTap()
            } else {
                lastTwoFingerTapMs = now
            }
            return
        }

        // Reset tap timers on any non-tap gesture.
        lastSingleTapMs = 0L
        lastTwoFingerTapMs = 0L

        if (menuState != EnvironmentMenuState.ROOM) {
            handleMenuGesture(gesture)
            return
        }

        when (gesture) {
            EnvironmentGesture.MOVE_NORTH -> moveListener(0f, stepMeters, 0f, "Bắc")
            EnvironmentGesture.MOVE_SOUTH -> moveListener(0f, -stepMeters, 0f, "Nam")
            EnvironmentGesture.MOVE_WEST -> moveListener(-stepMeters, 0f, 0f, "Tây")
            EnvironmentGesture.MOVE_EAST -> moveListener(stepMeters, 0f, 0f, "Đông")
            EnvironmentGesture.MOVE_Z_UP -> moveListener(0f, 0f, stepMeters, "Lên cao")
            EnvironmentGesture.MOVE_Z_DOWN -> moveListener(0f, 0f, -stepMeters, "Xuống thấp")

            EnvironmentGesture.READ_COORDINATES -> {
                vibrate(25L, 120)
                val held = heldDeviceId?.let { id -> placedDevices.firstOrNull { it.id == id } }
                val nearby = player.findNearestDevice(listenerPose.x, listenerPose.y, listenerPose.z, 0.85f)
                val extra = when {
                    held != null -> " Đang cầm loa ${held.slotIndex + 1}, ${held.displayName}."
                    nearby != null -> " Tại đây có loa ${nearby.slotIndex + 1}, ${nearby.displayName}."
                    else -> ""
                }
                speak(
                    "Tọa độ X ${formatCoord(listenerPose.x)}, Y ${formatCoord(listenerPose.y)}, cao ${formatCoord(listenerPose.z)} mét. Hướng mặt ${formatFacingVi(listenerPose.yawDeg)}.$extra",
                )
            }

            EnvironmentGesture.READ_ENVIRONMENT_INFO -> {
                vibrate(25L, 120)
                val rt60 = player.readAverageRt60Seconds()
                val rt60Text = if (rt60 != null) " Độ vang trung bình ${formatCoord(rt60)} giây." else ""
                speak(
                    "${safePreset.name}. ${safePreset.summaryText()}. Đang có ${placedDevices.size} trên ${EnvironmentAudioPlayer.MAX_DEVICES} loa.$rt60Text",
                )
            }

            EnvironmentGesture.TOGGLE_STEP_SIZE -> {
                stepMeters = if (stepMeters < 0.75f) 1.0f else 0.5f
                vibrate(30L, 140)
                speak("Cỡ bước ${formatCoord(stepMeters)} mét.")
            }

            EnvironmentGesture.EXIT_ENVIRONMENT -> {
                vibrate(40L, 180)
                sfx.playExit()
                onExit()
            }

            EnvironmentGesture.ADD_AUDIO_DEVICE -> {
                if (isLoadingDevice) {
                    speak("Đang nạp tệp trước đó, vui lòng chờ.")
                } else if (placedDevices.size >= EnvironmentAudioPlayer.MAX_DEVICES) {
                    vibrate(80L, 240)
                    speak("Đã đủ tối đa ${EnvironmentAudioPlayer.MAX_DEVICES} loa.")
                } else {
                    vibrate(35L, 160)
                    speak("Mở trình chọn tệp. Bật trình đọc màn hình để chọn tệp, sau đó tắt đi để tiếp tục.")
                    audioPickerLauncher.launch(arrayOf("audio/*", "video/*"))
                }
            }

            EnvironmentGesture.PICK_OR_PLACE_DEVICE -> {
                val currentlyHeldId = heldDeviceId
                if (currentlyHeldId == null) {
                    val target = player.findNearestDevice(listenerPose.x, listenerPose.y, listenerPose.z, 0.85f)
                    if (target == null) {
                        vibrate(70L, 220)
                        sfx.playLimitError()
                        speak("Không có loa nào ở tọa độ này.")
                    } else {
                        heldDeviceId = target.id
                        vibrate(40L, 180)
                        sfx.playDevicePickup()
                        speak("Đã nhấc loa ${target.slotIndex + 1}, ${target.displayName}. Di chuyển tới vị trí mới rồi vuốt hai ngón xuống để đặt.")
                    }
                } else {
                    val moved = player.moveDevice(currentlyHeldId, listenerPose.x, listenerPose.y, listenerPose.z)
                    heldDeviceId = null
                    if (moved != null) {
                        vibrate(50L, 210)
                        sfx.playDevicePlace()
                        speak("Đã đặt loa ${moved.slotIndex + 1}, ${moved.displayName}, tại X ${formatCoord(moved.x)}, Y ${formatCoord(moved.y)}, cao ${formatCoord(moved.z)} mét.")
                    } else {
                        speak("Không tìm thấy loa đang cầm.")
                    }
                }
            }

            EnvironmentGesture.TURN_LEFT -> {
                val nextYaw = ((listenerPose.yawDeg - 45f) + 540f) % 360f - 180f
                listenerPose = listenerPose.copy(yawDeg = nextYaw)
                player.updateListenerPose(listenerPose)
                vibrate(25L, 120)
                sfx.playTurnTick()
                speak("Quay trái, hướng ${formatFacingVi(nextYaw)}")
            }

            EnvironmentGesture.TURN_RIGHT -> {
                val nextYaw = ((listenerPose.yawDeg + 45f) + 540f) % 360f - 180f
                listenerPose = listenerPose.copy(yawDeg = nextYaw)
                player.updateListenerPose(listenerPose)
                vibrate(25L, 120)
                sfx.playTurnTick()
                speak("Quay phải, hướng ${formatFacingVi(nextYaw)}")
            }

            EnvironmentGesture.SINGLE_TAP,
            EnvironmentGesture.TWO_FINGER_TAP,
            -> Unit
        }
    }

    val minFirstLegPx = with(density) { 48.dp.toPx() }
    val minSecondLegPx = with(density) { 44.dp.toPx() }
    val minTwoFingerSwipePx = with(density) { 56.dp.toPx() }
    val maxTapMovePx = with(density) { 24.dp.toPx() }

    Dialog(
        onDismissRequest = onExit,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        BackHandler {
            if (touchExplorationEnabled) {
                onExit()
            } else if (menuState != EnvironmentMenuState.ROOM) {
                closeMenuToRoom()
            } else {
                val now = System.currentTimeMillis()
                if (now - lastBackPressMs <= 2000L) {
                    onExit()
                } else {
                    lastBackPressMs = now
                    speak("Nhấn quay lại một lần nữa để thoát môi trường.")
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
                        text = "Hãy tạm tắt trình đọc màn hình (TalkBack) để bắt đầu đi lại và điều khiển bằng cử chỉ riêng trong môi trường 3D.",
                        style = MaterialTheme.typography.bodyLarge,
                        modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                    )
                    Text(
                        text = "Khi bạn tắt TalkBack, môi trường sẽ tự kích hoạt ngay và dùng giọng đọc riêng.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = Color(0xFF9FB0C4),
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
                                            EnvironmentGestureClassifier.classifyTwoFinger(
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
                                        EnvironmentGestureClassifier.classifySingleFinger(
                                            points = singlePath,
                                            minFirstLegPx = minFirstLegPx,
                                            minSecondLegPx = minSecondLegPx,
                                            durationMs = durationMs,
                                            maxTapMovePx = maxTapMovePx,
                                        )
                                    }

                                    if (recognized != null) {
                                        handleGesture(recognized)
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
                            }
                            Text(
                                text = modeTag,
                                style = MaterialTheme.typography.titleLarge,
                                fontWeight = FontWeight.Bold,
                            )
                            Text(
                                text = "X: ${formatCoord(listenerPose.x)}m · Y: ${formatCoord(listenerPose.y)}m · Z: ${formatCoord(listenerPose.z)}m · Hướng ${formatFacingVi(listenerPose.yawDeg)}",
                                style = MaterialTheme.typography.bodyMedium,
                                color = Color(0xFF8B949E),
                            )
                            Text(
                                text = "Loa: ${placedDevices.size}/${EnvironmentAudioPlayer.MAX_DEVICES} · ${if (isPlaying) "Đang phát" else "Tạm dừng"} · Bước ${formatCoord(stepMeters)}m",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFF58A6FF),
                            )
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
                                val yawRad = Math.toRadians(listenerPose.yawDeg.toDouble())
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
                                if (menuState == EnvironmentMenuState.SPEAKER_LIST) {
                                    placedDevices.forEachIndexed { idx, dev ->
                                        val focused = idx == focusedSpeakerListIdx
                                        Text(
                                            text = "${if (focused) "▶ " else "   "}Loa ${dev.slotIndex + 1}: ${dev.displayName} (${(dev.gain * 100f).roundToInt()}%)",
                                            style = MaterialTheme.typography.bodyLarge,
                                            fontWeight = if (focused) FontWeight.Bold else FontWeight.Normal,
                                            color = if (focused) Color(0xFF58A6FF) else Color(0xFF8B949E),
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
                                Text(
                                    text = "Vuốt Trái/Phải đổi mục · Vuốt Lên/Xuống chỉnh mục đang chọn · Chạm đúp 1 ngón kích hoạt · Vuốt Xuống rồi sang Trái để về phòng",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = Color(0xFF6E7681),
                                )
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

private fun resolveDisplayName(context: Context, uri: Uri): String {
    runCatching {
        context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { cursor ->
            if (cursor.moveToFirst()) {
                val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                if (idx >= 0) {
                    val name = cursor.getString(idx)
                    if (!name.isNullOrBlank()) return name.substringBeforeLast('.')
                }
            }
        }
    }
    return uri.lastPathSegment?.substringAfterLast('/')?.substringBeforeLast('.')?.ifBlank { "Loa" }
        ?: "Loa"
}
