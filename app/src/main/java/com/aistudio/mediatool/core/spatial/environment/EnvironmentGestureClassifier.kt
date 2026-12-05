package com.aistudio.mediatool.core.spatial.environment

import kotlin.math.abs
import kotlin.math.hypot

enum class EnvironmentGesture {
    MOVE_NORTH,              // 1 finger: Up
    MOVE_SOUTH,              // 1 finger: Down
    MOVE_WEST,               // 1 finger: Left
    MOVE_EAST,               // 1 finger: Right
    MOVE_Z_UP,               // 1 finger: Down then Up
    MOVE_Z_DOWN,             // 1 finger: Up then Down
    READ_COORDINATES,        // 1 finger: Down then Left (in menu: return to room)
    READ_ENVIRONMENT_INFO,   // 1 finger: Down then Right
    TOGGLE_STEP_SIZE,        // 1 finger: Up then Right
    EXIT_ENVIRONMENT,        // 1 finger: Up then Left (in speaker detail: back to speaker list)
    SINGLE_TAP,              // 1 finger: Tap (paired into double-tap by overlay)
    SINGLE_LONG_PRESS,       // 1 finger: Long press (>= 550 ms) -> Save 3D audio
    ADD_AUDIO_DEVICE,        // 2 fingers: Up
    PICK_OR_PLACE_DEVICE,    // 2 fingers: Down
    TURN_LEFT,               // 2 fingers: Left
    TURN_RIGHT,              // 2 fingers: Right
    TWO_FINGER_TAP,          // 2 fingers: Tap (paired into 2-finger double-tap by overlay)
}

data class GesturePoint(val x: Float, val y: Float)

/**
 * Pure, deterministic gesture classifier for the eyes-free 3D Acoustic Environment.
 * Tracks the turning apex along the initial swipe axis so 1-finger L-shaped and
 * back-and-forth gestures (↑↓, ↓↑, ↓←, ↓→, ↑←, ↑→) classify reliably without ambiguity.
 */
object EnvironmentGestureClassifier {

    private enum class Dir { UP, DOWN, LEFT, RIGHT }

    private fun dominantDir(dx: Float, dy: Float): Dir =
        if (abs(dx) >= abs(dy)) {
            if (dx >= 0f) Dir.RIGHT else Dir.LEFT
        } else {
            if (dy >= 0f) Dir.DOWN else Dir.UP
        }

    fun classifySingleFinger(
        points: List<GesturePoint>,
        minFirstLegPx: Float,
        minSecondLegPx: Float,
        durationMs: Long = 200L,
        maxTapMovePx: Float = 24f,
    ): EnvironmentGesture? {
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
            if (durationMs >= 550L) return EnvironmentGesture.SINGLE_LONG_PRESS
            if (durationMs <= 300L) return EnvironmentGesture.SINGLE_TAP
            return null
        }
        if (firstIdx < 0) return null

        val firstDir = dominantDir(points[firstIdx].x - start.x, points[firstIdx].y - start.y)

        // Find the sharpest turning corner where leg1 matches firstDir and leg2 turns into a distinct direction.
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
                Dir.DOWN to Dir.UP -> EnvironmentGesture.MOVE_Z_UP
                Dir.UP to Dir.DOWN -> EnvironmentGesture.MOVE_Z_DOWN
                Dir.DOWN to Dir.LEFT -> EnvironmentGesture.READ_COORDINATES
                Dir.DOWN to Dir.RIGHT -> EnvironmentGesture.READ_ENVIRONMENT_INFO
                Dir.UP to Dir.RIGHT -> EnvironmentGesture.TOGGLE_STEP_SIZE
                Dir.UP to Dir.LEFT -> EnvironmentGesture.EXIT_ENVIRONMENT
                else -> null
            }
        }

        return when (firstDir) {
            Dir.UP -> EnvironmentGesture.MOVE_NORTH
            Dir.DOWN -> EnvironmentGesture.MOVE_SOUTH
            Dir.LEFT -> EnvironmentGesture.MOVE_WEST
            Dir.RIGHT -> EnvironmentGesture.MOVE_EAST
        }
    }

    fun classifyTwoFinger(
        dxAvg: Float,
        dyAvg: Float,
        durationMs: Long,
        minSwipePx: Float,
        maxTapMovePx: Float,
    ): EnvironmentGesture? {
        val dist = hypot(dxAvg, dyAvg)
        if (dist <= maxTapMovePx && durationMs <= 320L) {
            return EnvironmentGesture.TWO_FINGER_TAP
        }
        if (dist < minSwipePx) return null
        return when (dominantDir(dxAvg, dyAvg)) {
            Dir.UP -> EnvironmentGesture.ADD_AUDIO_DEVICE
            Dir.DOWN -> EnvironmentGesture.PICK_OR_PLACE_DEVICE
            Dir.LEFT -> EnvironmentGesture.TURN_LEFT
            Dir.RIGHT -> EnvironmentGesture.TURN_RIGHT
        }
    }
}
