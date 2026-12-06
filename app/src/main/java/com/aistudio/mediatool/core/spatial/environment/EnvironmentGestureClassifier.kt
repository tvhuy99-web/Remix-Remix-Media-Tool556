package com.aistudio.mediatool.core.spatial.environment

import kotlin.math.abs
import kotlin.math.hypot

enum class EnvironmentGesture {
    MOVE_NORTH,
    MOVE_SOUTH,
    MOVE_WEST,
    MOVE_EAST,
    MOVE_Z_UP,
    MOVE_Z_DOWN,
    READ_COORDINATES,
    READ_ENVIRONMENT_INFO,
    TOGGLE_STEP_SIZE,
    EXIT_ENVIRONMENT,
    SINGLE_TAP,
    SINGLE_LONG_PRESS,
    ADD_AUDIO_DEVICE,
    PICK_OR_PLACE_DEVICE,
    TURN_LEFT,
    TURN_RIGHT,
    TWO_FINGER_TAP,
}

enum class EnvironmentGestureId(
    val id: String,
    val labelVi: String,
    val isReserved: Boolean = false,
) {
    SWIPE_UP("swipe_up", "Vuốt lên"),
    SWIPE_DOWN("swipe_down", "Vuốt xuống"),
    SWIPE_LEFT("swipe_left", "Vuốt sang trái"),
    SWIPE_RIGHT("swipe_right", "Vuốt sang phải"),
    SWIPE_LEFT_RIGHT("swipe_left_right", "Vuốt sang trái rồi sang phải"),
    SWIPE_RIGHT_LEFT("swipe_right_left", "Vuốt sang phải rồi sang trái"),
    SWIPE_UP_DOWN("swipe_up_down", "Vuốt lên rồi xuống"),
    SWIPE_DOWN_UP("swipe_down_up", "Vuốt xuống rồi lên"),
    SWIPE_LEFT_UP("swipe_left_up", "Vuốt sang trái rồi lên"),
    SWIPE_LEFT_DOWN("swipe_left_down", "Vuốt sang trái rồi xuống"),
    SWIPE_RIGHT_UP("swipe_right_up", "Vuốt sang phải rồi lên"),
    SWIPE_RIGHT_DOWN("swipe_right_down", "Vuốt sang phải rồi xuống"),
    SWIPE_UP_LEFT("swipe_up_left", "Vuốt lên rồi sang trái"),
    SWIPE_UP_RIGHT("swipe_up_right", "Vuốt lên rồi sang phải"),
    SWIPE_DOWN_LEFT("swipe_down_left", "Vuốt xuống rồi sang trái"),
    SWIPE_DOWN_RIGHT("swipe_down_right", "Vuốt xuống rồi sang phải"),
    TAP_1_1("tap_1_1", "Chạm một lần bằng một ngón tay", isReserved = true),
    TAP_1_2("tap_1_2", "Chạm hai lần bằng một ngón tay"),
    TAP_1_3("tap_1_3", "Chạm ba lần bằng một ngón tay"),
    HOLD_1("hold_1", "Chạm và giữ một ngón tay"),
    SWIPE_2_UP("swipe_2_up", "Vuốt lên bằng hai ngón tay"),
    SWIPE_2_DOWN("swipe_2_down", "Vuốt xuống bằng hai ngón tay"),
    SWIPE_2_LEFT("swipe_2_left", "Vuốt sang trái bằng hai ngón tay"),
    SWIPE_2_RIGHT("swipe_2_right", "Vuốt sang phải bằng hai ngón tay"),
    TAP_2_1("tap_2_1", "Chạm một lần bằng hai ngón tay"),
    TAP_2_2("tap_2_2", "Chạm hai lần bằng hai ngón tay"),
    TAP_2_3("tap_2_3", "Chạm ba lần bằng hai ngón tay", isReserved = true),
    HOLD_2("hold_2", "Chạm và giữ hai ngón tay"),
    SWIPE_3_UP("swipe_3_up", "Vuốt lên bằng ba ngón tay"),
    SWIPE_3_DOWN("swipe_3_down", "Vuốt xuống bằng ba ngón tay"),
    SWIPE_3_LEFT("swipe_3_left", "Vuốt sang trái bằng ba ngón tay"),
    SWIPE_3_RIGHT("swipe_3_right", "Vuốt sang phải bằng ba ngón tay"),
    TAP_3_1("tap_3_1", "Chạm một lần bằng ba ngón tay"),
    TAP_3_2("tap_3_2", "Chạm hai lần bằng ba ngón tay"),
    TAP_3_3("tap_3_3", "Chạm ba lần bằng ba ngón tay"),
    HOLD_3("hold_3", "Chạm và giữ ba ngón tay"),
    SWIPE_4_UP("swipe_4_up", "Vuốt lên bằng bốn ngón tay"),
    SWIPE_4_DOWN("swipe_4_down", "Vuốt xuống bằng bốn ngón tay"),
    SWIPE_4_LEFT("swipe_4_left", "Vuốt sang trái bằng bốn ngón tay"),
    SWIPE_4_RIGHT("swipe_4_right", "Vuốt sang phải bằng bốn ngón tay"),
    TAP_4_1("tap_4_1", "Chạm một lần bằng bốn ngón tay"),
    TAP_4_2("tap_4_2", "Chạm hai lần bằng bốn ngón tay"),
    TAP_4_3("tap_4_3", "Chạm ba lần bằng bốn ngón tay");

    companion object {
        val assignableEntries: List<EnvironmentGestureId> =
            entries.filterNot { it.isReserved }

        fun fromId(id: String?): EnvironmentGestureId? =
            entries.firstOrNull { it.id == id }

        fun tapFor(fingers: Int, count: Int): EnvironmentGestureId? = when (fingers) {
            1 -> when (count) {
                1 -> TAP_1_1
                2 -> TAP_1_2
                3 -> TAP_1_3
                else -> null
            }
            2 -> when (count) {
                1 -> TAP_2_1
                2 -> TAP_2_2
                3 -> TAP_2_3
                else -> null
            }
            3 -> when (count) {
                1 -> TAP_3_1
                2 -> TAP_3_2
                3 -> TAP_3_3
                else -> null
            }
            4 -> when (count) {
                1 -> TAP_4_1
                2 -> TAP_4_2
                3 -> TAP_4_3
                else -> null
            }
            else -> null
        }
    }
}

data class GesturePoint(val x: Float, val y: Float)

object EnvironmentGestureClassifier {

    private enum class Dir { UP, DOWN, LEFT, RIGHT }

    private fun dominantDir(dx: Float, dy: Float): Dir =
        if (abs(dx) >= abs(dy)) {
            if (dx >= 0f) Dir.RIGHT else Dir.LEFT
        } else {
            if (dy >= 0f) Dir.DOWN else Dir.UP
        }

    fun classifySingleFingerId(
        points: List<GesturePoint>,
        minFirstLegPx: Float,
        minSecondLegPx: Float,
        durationMs: Long = 200L,
        maxTapMovePx: Float = 24f,
    ): EnvironmentGestureId? {
        if (points.isEmpty()) return null
        val start = points.first()
        val end = points.last()

        var maxDistFromStart = 0f
        var firstIdx = -1
        for (i in 1 until points.size) {
            val d = hypot(points[i].x - start.x, points[i].y - start.y)
            if (d > maxDistFromStart) maxDistFromStart = d
            if (firstIdx < 0 && d >= minFirstLegPx) {
                firstIdx = i
            }
        }

        if (maxDistFromStart <= maxTapMovePx) {
            if (durationMs >= 550L) return EnvironmentGestureId.HOLD_1
            if (durationMs <= 300L) return EnvironmentGestureId.TAP_1_1
            return null
        }
        if (firstIdx < 0) return null

        val firstDir = dominantDir(points[firstIdx].x - start.x, points[firstIdx].y - start.y)

        var bestSecondDir: Dir? = null
        var bestScore = 0f
        for (i in firstIdx until points.lastIndex) {
            val corner = points[i]
            val dx1 = corner.x - start.x
            val dy1 = corner.y - start.y
            val len1 = hypot(dx1, dy1)
            if (len1 < minFirstLegPx || dominantDir(dx1, dy1) != firstDir) continue

            val dx2 = end.x - corner.x
            val dy2 = end.y - corner.y
            val len2 = hypot(dx2, dy2)
            if (len2 < minSecondLegPx) continue

            val secondDir = dominantDir(dx2, dy2)
            if (secondDir != firstDir) {
                val score = minOf(len1, len2)
                if (score > bestScore) {
                    bestScore = score
                    bestSecondDir = secondDir
                }
            }
        }

        if (bestSecondDir != null) {
            return when (firstDir to bestSecondDir) {
                Dir.LEFT to Dir.RIGHT -> EnvironmentGestureId.SWIPE_LEFT_RIGHT
                Dir.RIGHT to Dir.LEFT -> EnvironmentGestureId.SWIPE_RIGHT_LEFT
                Dir.UP to Dir.DOWN -> EnvironmentGestureId.SWIPE_UP_DOWN
                Dir.DOWN to Dir.UP -> EnvironmentGestureId.SWIPE_DOWN_UP
                Dir.LEFT to Dir.UP -> EnvironmentGestureId.SWIPE_LEFT_UP
                Dir.LEFT to Dir.DOWN -> EnvironmentGestureId.SWIPE_LEFT_DOWN
                Dir.RIGHT to Dir.UP -> EnvironmentGestureId.SWIPE_RIGHT_UP
                Dir.RIGHT to Dir.DOWN -> EnvironmentGestureId.SWIPE_RIGHT_DOWN
                Dir.UP to Dir.LEFT -> EnvironmentGestureId.SWIPE_UP_LEFT
                Dir.UP to Dir.RIGHT -> EnvironmentGestureId.SWIPE_UP_RIGHT
                Dir.DOWN to Dir.LEFT -> EnvironmentGestureId.SWIPE_DOWN_LEFT
                Dir.DOWN to Dir.RIGHT -> EnvironmentGestureId.SWIPE_DOWN_RIGHT
                else -> null
            }
        }

        return when (firstDir) {
            Dir.UP -> EnvironmentGestureId.SWIPE_UP
            Dir.DOWN -> EnvironmentGestureId.SWIPE_DOWN
            Dir.LEFT -> EnvironmentGestureId.SWIPE_LEFT
            Dir.RIGHT -> EnvironmentGestureId.SWIPE_RIGHT
        }
    }

    fun classifyMultiFingerId(
        fingerCount: Int,
        dxAvg: Float,
        dyAvg: Float,
        durationMs: Long,
        minSwipePx: Float,
        maxTapMovePx: Float,
    ): EnvironmentGestureId? {
        if (fingerCount !in 2..4) return null
        val dist = hypot(dxAvg, dyAvg)
        if (dist <= maxTapMovePx) {
            if (durationMs >= 550L) {
                return when (fingerCount) {
                    2 -> EnvironmentGestureId.HOLD_2
                    3 -> EnvironmentGestureId.HOLD_3
                    else -> null
                }
            }
            if (durationMs <= 340L) {
                return EnvironmentGestureId.tapFor(fingerCount, 1)
            }
            return null
        }
        if (dist < minSwipePx) return null
        val dir = dominantDir(dxAvg, dyAvg)
        return when (fingerCount) {
            2 -> when (dir) {
                Dir.UP -> EnvironmentGestureId.SWIPE_2_UP
                Dir.DOWN -> EnvironmentGestureId.SWIPE_2_DOWN
                Dir.LEFT -> EnvironmentGestureId.SWIPE_2_LEFT
                Dir.RIGHT -> EnvironmentGestureId.SWIPE_2_RIGHT
            }
            3 -> when (dir) {
                Dir.UP -> EnvironmentGestureId.SWIPE_3_UP
                Dir.DOWN -> EnvironmentGestureId.SWIPE_3_DOWN
                Dir.LEFT -> EnvironmentGestureId.SWIPE_3_LEFT
                Dir.RIGHT -> EnvironmentGestureId.SWIPE_3_RIGHT
            }
            4 -> when (dir) {
                Dir.UP -> EnvironmentGestureId.SWIPE_4_UP
                Dir.DOWN -> EnvironmentGestureId.SWIPE_4_DOWN
                Dir.LEFT -> EnvironmentGestureId.SWIPE_4_LEFT
                Dir.RIGHT -> EnvironmentGestureId.SWIPE_4_RIGHT
            }
            else -> null
        }
    }

    fun classifySingleFinger(
        points: List<GesturePoint>,
        minFirstLegPx: Float,
        minSecondLegPx: Float,
        durationMs: Long = 200L,
        maxTapMovePx: Float = 24f,
    ): EnvironmentGesture? = when (
        classifySingleFingerId(points, minFirstLegPx, minSecondLegPx, durationMs, maxTapMovePx)
    ) {
        EnvironmentGestureId.HOLD_1 -> EnvironmentGesture.SINGLE_LONG_PRESS
        EnvironmentGestureId.TAP_1_1 -> EnvironmentGesture.SINGLE_TAP
        EnvironmentGestureId.SWIPE_DOWN_UP -> EnvironmentGesture.MOVE_Z_UP
        EnvironmentGestureId.SWIPE_UP_DOWN -> EnvironmentGesture.MOVE_Z_DOWN
        EnvironmentGestureId.SWIPE_DOWN_LEFT -> EnvironmentGesture.READ_COORDINATES
        EnvironmentGestureId.SWIPE_DOWN_RIGHT -> EnvironmentGesture.READ_ENVIRONMENT_INFO
        EnvironmentGestureId.SWIPE_UP_RIGHT -> EnvironmentGesture.TOGGLE_STEP_SIZE
        EnvironmentGestureId.SWIPE_UP_LEFT -> EnvironmentGesture.EXIT_ENVIRONMENT
        EnvironmentGestureId.SWIPE_UP -> EnvironmentGesture.MOVE_NORTH
        EnvironmentGestureId.SWIPE_DOWN -> EnvironmentGesture.MOVE_SOUTH
        EnvironmentGestureId.SWIPE_LEFT -> EnvironmentGesture.MOVE_WEST
        EnvironmentGestureId.SWIPE_RIGHT -> EnvironmentGesture.MOVE_EAST
        else -> null
    }

    fun classifyTwoFinger(
        dxAvg: Float,
        dyAvg: Float,
        durationMs: Long,
        minSwipePx: Float,
        maxTapMovePx: Float,
    ): EnvironmentGesture? = when (
        classifyMultiFingerId(2, dxAvg, dyAvg, durationMs, minSwipePx, maxTapMovePx)
    ) {
        EnvironmentGestureId.TAP_2_1 -> EnvironmentGesture.TWO_FINGER_TAP
        EnvironmentGestureId.SWIPE_2_UP -> EnvironmentGesture.ADD_AUDIO_DEVICE
        EnvironmentGestureId.SWIPE_2_DOWN -> EnvironmentGesture.PICK_OR_PLACE_DEVICE
        EnvironmentGestureId.SWIPE_2_LEFT -> EnvironmentGesture.TURN_LEFT
        EnvironmentGestureId.SWIPE_2_RIGHT -> EnvironmentGesture.TURN_RIGHT
        else -> null
    }
}
