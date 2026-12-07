package com.aistudio.mediatool.core.spatial.environment

import android.content.Context
import org.json.JSONObject

enum class EnvironmentRoomAction(
    val actionId: String,
    val labelVi: String,
    val defaultGesture: EnvironmentGestureId?,
) {
    MOVE_NORTH("move_north", "Đi Bắc / Tiến", EnvironmentGestureId.SWIPE_UP),
    MOVE_SOUTH("move_south", "Đi Nam / Lùi", EnvironmentGestureId.SWIPE_DOWN),
    MOVE_WEST("move_west", "Đi Tây / Trái", EnvironmentGestureId.SWIPE_LEFT),
    MOVE_EAST("move_east", "Đi Đông / Phải", EnvironmentGestureId.SWIPE_RIGHT),
    MOVE_Z_UP("move_z_up", "Nâng độ cao Z", EnvironmentGestureId.SWIPE_DOWN_UP),
    MOVE_Z_DOWN("move_z_down", "Hạ độ cao Z", EnvironmentGestureId.SWIPE_UP_DOWN),
    READ_COORDINATES("read_coordinates", "Đọc tọa độ", EnvironmentGestureId.SWIPE_DOWN_LEFT),
    READ_ENVIRONMENT_INFO("read_environment_info", "Thông tin phòng", EnvironmentGestureId.SWIPE_DOWN_RIGHT),
    TOGGLE_STEP_SIZE("toggle_step_size", "Đổi cỡ bước", EnvironmentGestureId.SWIPE_UP_RIGHT),
    EXIT_ENVIRONMENT("exit_environment", "Thoát môi trường", EnvironmentGestureId.SWIPE_UP_LEFT),
    TOGGLE_PLAY_ALL("toggle_play_all", "Phát / Tạm dừng tất cả", EnvironmentGestureId.TAP_1_2),
    ADD_AUDIO_DEVICE("add_audio_device", "Thêm loa", EnvironmentGestureId.SWIPE_2_UP),
    PICK_OR_PLACE_DEVICE("pick_or_place_device", "Nhấc / Đặt loa", EnvironmentGestureId.SWIPE_2_DOWN),
    TURN_LEFT("turn_left", "Xoay trái", EnvironmentGestureId.SWIPE_2_LEFT),
    TURN_RIGHT("turn_right", "Xoay phải", EnvironmentGestureId.SWIPE_2_RIGHT),
    OPEN_SPEAKER_MENU("open_speaker_menu", "Mở menu", EnvironmentGestureId.TAP_2_2),
    OPEN_SAVE_MENU("open_save_menu", "Lưu âm thanh 3D", EnvironmentGestureId.HOLD_1),
    SCAN_NEARBY_SPEAKERS("scan_nearby_speakers", "Tìm loa xung quanh", null),
    RESET_LISTENER_POSITION("reset_listener_position", "Về giữa phòng", null),
    RECENTER_HEAD_TRACKING("recenter_head_tracking", "Căn giữa góc xoay", null),
    SEEK_ALL_BACKWARD("seek_all_backward", "Tua lùi 10 giây", null),
    SEEK_ALL_FORWARD("seek_all_forward", "Tua tới 10 giây", null),
    TURN_AROUND("turn_around", "Quay ngược 180 độ", null),
    RESTART_ALL_SPEAKERS("restart_all_speakers", "Phát lại từ đầu tất cả", null),
    TOGGLE_HEAD_TRACKING("toggle_head_tracking", "Bật / Tắt xoay theo điện thoại", null),
    TOGGLE_MOVEMENT_MODE("toggle_movement_mode", "Đổi kiểu di chuyển", null),
    OPEN_ENVIRONMENT_SETTINGS("open_environment_settings", "Thiết lập môi trường", null);

    companion object {
        fun fromActionId(id: String?): EnvironmentRoomAction? =
            entries.firstOrNull { it.actionId == id }
    }
}

data class EnvironmentGestureAssignmentResult(
    val map: EnvironmentGestureMap,
    val swappedAction: EnvironmentRoomAction?,
    val swappedToGesture: EnvironmentGestureId?,
)

data class EnvironmentGestureMap(
    val bindings: Map<EnvironmentRoomAction, EnvironmentGestureId>,
) {
    fun gestureFor(action: EnvironmentRoomAction): EnvironmentGestureId? = bindings[action]

    fun actionFor(gesture: EnvironmentGestureId): EnvironmentRoomAction? {
        if (gesture.isReserved) return null
        return EnvironmentRoomAction.entries.firstOrNull { gestureFor(it) == gesture }
    }

    fun isCustomized(action: EnvironmentRoomAction): Boolean =
        gestureFor(action) != action.defaultGesture

    fun hasAnyCustomBinding(): Boolean =
        EnvironmentRoomAction.entries.any { isCustomized(it) }

    fun assign(action: EnvironmentRoomAction, gesture: EnvironmentGestureId?): EnvironmentGestureAssignmentResult {
        if (gesture != null && gesture.isReserved) {
            return EnvironmentGestureAssignmentResult(this, null, null)
        }
        val currentGesture = gestureFor(action)
        if (currentGesture == gesture) {
            return EnvironmentGestureAssignmentResult(this, null, null)
        }
        val next = LinkedHashMap<EnvironmentRoomAction, EnvironmentGestureId>(bindings)
        if (gesture == null) {
            next.remove(action)
            return EnvironmentGestureAssignmentResult(EnvironmentGestureMap(next), null, null)
        }
        val displaced = EnvironmentRoomAction.entries.firstOrNull { it != action && next[it] == gesture }
        next[action] = gesture
        if (displaced != null) {
            if (currentGesture != null) {
                next[displaced] = currentGesture
            } else {
                next.remove(displaced)
            }
        }
        return EnvironmentGestureAssignmentResult(
            map = EnvironmentGestureMap(next),
            swappedAction = displaced,
            swappedToGesture = if (displaced != null) currentGesture else null,
        )
    }

    fun resetAction(action: EnvironmentRoomAction): EnvironmentGestureAssignmentResult =
        assign(action, action.defaultGesture)

    companion object {
        fun defaultMap(): EnvironmentGestureMap {
            val map = LinkedHashMap<EnvironmentRoomAction, EnvironmentGestureId>(EnvironmentRoomAction.entries.size)
            EnvironmentRoomAction.entries.forEach { a -> a.defaultGesture?.let { map[a] = it } }
            return EnvironmentGestureMap(map)
        }
    }
}

object EnvironmentGestureBindingsStore {
    private const val PREFS_NAME = "mediatool_env_gesture_bindings"
    private const val KEY_MAP_V1 = "room_gesture_bindings_v1"

    fun toJson(map: EnvironmentGestureMap): String {
        val obj = JSONObject()
        EnvironmentRoomAction.entries.forEach { action ->
            val g = map.gestureFor(action)
            if (g != action.defaultGesture && (g == null || !g.isReserved)) {
                obj.put(action.actionId, g?.id ?: "")
            }
        }
        return obj.toString()
    }

    fun fromJson(raw: String?): EnvironmentGestureMap {
        var current = EnvironmentGestureMap.defaultMap()
        if (raw.isNullOrBlank()) return current
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return current
        EnvironmentRoomAction.entries.forEach { action ->
            if (!obj.has(action.actionId)) return@forEach
            val gestureIdStr = obj.optString(action.actionId, "")
            if (gestureIdStr.isEmpty()) {
                current = current.assign(action, null).map
            } else {
                val gesture = EnvironmentGestureId.fromId(gestureIdStr)
                if (gesture != null && !gesture.isReserved) {
                    current = current.assign(action, gesture).map
                }
            }
        }
        return current
    }

    fun load(context: Context): EnvironmentGestureMap {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return fromJson(prefs.getString(KEY_MAP_V1, null))
    }

    fun save(context: Context, map: EnvironmentGestureMap) {
        val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        prefs.edit().putString(KEY_MAP_V1, toJson(map)).apply()
    }

    fun resetAll(context: Context): EnvironmentGestureMap {
        val defaults = EnvironmentGestureMap.defaultMap()
        save(context, defaults)
        return defaults
    }
}
