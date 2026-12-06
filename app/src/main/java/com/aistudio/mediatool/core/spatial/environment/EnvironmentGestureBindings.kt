package com.aistudio.mediatool.core.spatial.environment

import android.content.Context
import org.json.JSONObject

enum class EnvironmentRoomAction(
    val actionId: String,
    val labelVi: String,
    val defaultGesture: EnvironmentGestureId,
) {
    MOVE_NORTH("move_north", "Đi về phía Bắc / Tiến thẳng", EnvironmentGestureId.SWIPE_UP),
    MOVE_SOUTH("move_south", "Đi về phía Nam / Lùi lại", EnvironmentGestureId.SWIPE_DOWN),
    MOVE_WEST("move_west", "Đi về phía Tây / Sang trái", EnvironmentGestureId.SWIPE_LEFT),
    MOVE_EAST("move_east", "Đi về phía Đông / Sang phải", EnvironmentGestureId.SWIPE_RIGHT),
    MOVE_Z_UP("move_z_up", "Nâng độ cao Z", EnvironmentGestureId.SWIPE_DOWN_UP),
    MOVE_Z_DOWN("move_z_down", "Hạ độ cao Z", EnvironmentGestureId.SWIPE_UP_DOWN),
    READ_COORDINATES("read_coordinates", "Đọc tọa độ hiện tại", EnvironmentGestureId.SWIPE_DOWN_LEFT),
    READ_ENVIRONMENT_INFO("read_environment_info", "Đọc tổng quan môi trường", EnvironmentGestureId.SWIPE_DOWN_RIGHT),
    TOGGLE_STEP_SIZE("toggle_step_size", "Đổi cỡ bước 0,5 m hoặc 1 m", EnvironmentGestureId.SWIPE_UP_RIGHT),
    EXIT_ENVIRONMENT("exit_environment", "Thoát môi trường", EnvironmentGestureId.SWIPE_UP_LEFT),
    TOGGLE_PLAY_ALL("toggle_play_all", "Phát hoặc tạm dừng tất cả loa", EnvironmentGestureId.TAP_1_2),
    ADD_AUDIO_DEVICE("add_audio_device", "Thêm loa mới", EnvironmentGestureId.SWIPE_2_UP),
    PICK_OR_PLACE_DEVICE("pick_or_place_device", "Nhấc hoặc đặt loa", EnvironmentGestureId.SWIPE_2_DOWN),
    TURN_LEFT("turn_left", "Xoay mặt sang trái 45 độ", EnvironmentGestureId.SWIPE_2_LEFT),
    TURN_RIGHT("turn_right", "Xoay mặt sang phải 45 độ", EnvironmentGestureId.SWIPE_2_RIGHT),
    OPEN_SPEAKER_MENU("open_speaker_menu", "Mở menu loa và thiết lập môi trường", EnvironmentGestureId.TAP_2_2),
    OPEN_SAVE_MENU("open_save_menu", "Lưu bản phối âm thanh 3D", EnvironmentGestureId.HOLD_1);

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
    fun gestureFor(action: EnvironmentRoomAction): EnvironmentGestureId =
        bindings[action] ?: action.defaultGesture

    fun actionFor(gesture: EnvironmentGestureId): EnvironmentRoomAction? {
        if (gesture.isReserved) return null
        return EnvironmentRoomAction.entries.firstOrNull { gestureFor(it) == gesture }
    }

    fun isCustomized(action: EnvironmentRoomAction): Boolean =
        gestureFor(action) != action.defaultGesture

    fun hasAnyCustomBinding(): Boolean =
        EnvironmentRoomAction.entries.any { isCustomized(it) }

    fun assign(action: EnvironmentRoomAction, gesture: EnvironmentGestureId): EnvironmentGestureAssignmentResult {
        if (gesture.isReserved) {
            return EnvironmentGestureAssignmentResult(this, null, null)
        }
        val currentGesture = gestureFor(action)
        if (currentGesture == gesture) {
            return EnvironmentGestureAssignmentResult(this, null, null)
        }
        val next = LinkedHashMap<EnvironmentRoomAction, EnvironmentGestureId>(EnvironmentRoomAction.entries.size)
        EnvironmentRoomAction.entries.forEach { a -> next[a] = gestureFor(a) }
        val displaced = EnvironmentRoomAction.entries.firstOrNull { it != action && next[it] == gesture }
        next[action] = gesture
        if (displaced != null) {
            next[displaced] = currentGesture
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
            EnvironmentRoomAction.entries.forEach { a -> map[a] = a.defaultGesture }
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
            if (g != action.defaultGesture && !g.isReserved) {
                obj.put(action.actionId, g.id)
            }
        }
        return obj.toString()
    }

    fun fromJson(raw: String?): EnvironmentGestureMap {
        var current = EnvironmentGestureMap.defaultMap()
        if (raw.isNullOrBlank()) return current
        val obj = runCatching { JSONObject(raw) }.getOrNull() ?: return current
        EnvironmentRoomAction.entries.forEach { action ->
            val gestureIdStr = obj.optString(action.actionId, "")
            val gesture = EnvironmentGestureId.fromId(gestureIdStr)
            if (gesture != null && !gesture.isReserved) {
                current = current.assign(action, gesture).map
            }
        }
        return current
    }

    fun load(context: Context): EnvironmentGestureMap {
        val raw = context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .getString(KEY_MAP_V1, null)
        return fromJson(raw)
    }

    fun save(context: Context, map: EnvironmentGestureMap) {
        context.applicationContext
            .getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putString(KEY_MAP_V1, toJson(map))
            .apply()
    }

    fun resetAll(context: Context): EnvironmentGestureMap {
        val defaults = EnvironmentGestureMap.defaultMap()
        save(context, defaults)
        return defaults
    }
}
