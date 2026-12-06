package com.aistudio.mediatool.core.spatial.environment

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EnvironmentGestureClassifierTest {

    private val firstLeg = 60f
    private val secondLeg = 55f

    @Test
    fun singleFingerCardinalSwipesAndTapClassifyCorrectly() {
        assertEquals(
            EnvironmentGesture.SINGLE_TAP,
            EnvironmentGestureClassifier.classifySingleFinger(
                listOf(GesturePoint(200f, 200f), GesturePoint(205f, 204f)),
                firstLeg,
                secondLeg,
                durationMs = 110L,
            ),
        )
        assertEquals(
            EnvironmentGesture.SINGLE_LONG_PRESS,
            EnvironmentGestureClassifier.classifySingleFinger(
                listOf(GesturePoint(200f, 200f), GesturePoint(204f, 203f)),
                firstLeg,
                secondLeg,
                durationMs = 700L,
            ),
        )
        assertEquals(
            EnvironmentGesture.MOVE_NORTH,
            EnvironmentGestureClassifier.classifySingleFinger(
                listOf(GesturePoint(200f, 400f), GesturePoint(205f, 250f)),
                firstLeg,
                secondLeg,
            ),
        )
        assertEquals(
            EnvironmentGesture.MOVE_SOUTH,
            EnvironmentGestureClassifier.classifySingleFinger(
                listOf(GesturePoint(200f, 200f), GesturePoint(198f, 360f)),
                firstLeg,
                secondLeg,
            ),
        )
        assertEquals(
            EnvironmentGesture.MOVE_WEST,
            EnvironmentGestureClassifier.classifySingleFinger(
                listOf(GesturePoint(400f, 200f), GesturePoint(240f, 210f)),
                firstLeg,
                secondLeg,
            ),
        )
        assertEquals(
            EnvironmentGesture.MOVE_EAST,
            EnvironmentGestureClassifier.classifySingleFinger(
                listOf(GesturePoint(200f, 200f), GesturePoint(370f, 195f)),
                firstLeg,
                secondLeg,
            ),
        )
    }

    @Test
    fun singleFingerCompoundGesturesClassifyCorrectly() {
        assertEquals(
            EnvironmentGesture.MOVE_Z_UP,
            EnvironmentGestureClassifier.classifySingleFinger(
                listOf(GesturePoint(200f, 200f), GesturePoint(200f, 320f), GesturePoint(202f, 210f)),
                firstLeg,
                secondLeg,
            ),
        )
        assertEquals(
            EnvironmentGesture.MOVE_Z_DOWN,
            EnvironmentGestureClassifier.classifySingleFinger(
                listOf(GesturePoint(200f, 400f), GesturePoint(200f, 280f), GesturePoint(205f, 390f)),
                firstLeg,
                secondLeg,
            ),
        )
        assertEquals(
            EnvironmentGesture.READ_COORDINATES,
            EnvironmentGestureClassifier.classifySingleFinger(
                listOf(GesturePoint(300f, 200f), GesturePoint(300f, 320f), GesturePoint(180f, 325f)),
                firstLeg,
                secondLeg,
            ),
        )
        assertEquals(
            EnvironmentGesture.READ_ENVIRONMENT_INFO,
            EnvironmentGestureClassifier.classifySingleFinger(
                listOf(GesturePoint(200f, 200f), GesturePoint(200f, 320f), GesturePoint(330f, 315f)),
                firstLeg,
                secondLeg,
            ),
        )
        assertEquals(
            EnvironmentGesture.EXIT_ENVIRONMENT,
            EnvironmentGestureClassifier.classifySingleFinger(
                listOf(GesturePoint(300f, 350f), GesturePoint(300f, 220f), GesturePoint(180f, 220f)),
                firstLeg,
                secondLeg,
            ),
        )
        assertEquals(
            EnvironmentGesture.TOGGLE_STEP_SIZE,
            EnvironmentGestureClassifier.classifySingleFinger(
                listOf(GesturePoint(200f, 350f), GesturePoint(200f, 220f), GesturePoint(320f, 220f)),
                firstLeg,
                secondLeg,
            ),
        )
    }

    @Test
    fun twoFingerGesturesClassifyCorrectly() {
        assertEquals(
            EnvironmentGesture.ADD_AUDIO_DEVICE,
            EnvironmentGestureClassifier.classifyTwoFinger(dxAvg = 5f, dyAvg = -120f, durationMs = 200L, minSwipePx = 70f, maxTapMovePx = 28f),
        )
        assertEquals(
            EnvironmentGesture.PICK_OR_PLACE_DEVICE,
            EnvironmentGestureClassifier.classifyTwoFinger(dxAvg = -8f, dyAvg = 130f, durationMs = 220L, minSwipePx = 70f, maxTapMovePx = 28f),
        )
        assertEquals(
            EnvironmentGesture.TURN_LEFT,
            EnvironmentGestureClassifier.classifyTwoFinger(dxAvg = -110f, dyAvg = 10f, durationMs = 180L, minSwipePx = 70f, maxTapMovePx = 28f),
        )
        assertEquals(
            EnvironmentGesture.TURN_RIGHT,
            EnvironmentGestureClassifier.classifyTwoFinger(dxAvg = 115f, dyAvg = -10f, durationMs = 180L, minSwipePx = 70f, maxTapMovePx = 28f),
        )
        assertEquals(
            EnvironmentGesture.TWO_FINGER_TAP,
            EnvironmentGestureClassifier.classifyTwoFinger(dxAvg = 6f, dyAvg = -5f, durationMs = 120L, minSwipePx = 70f, maxTapMovePx = 28f),
        )
        assertNull(
            EnvironmentGestureClassifier.classifyTwoFinger(dxAvg = 40f, dyAvg = 0f, durationMs = 500L, minSwipePx = 70f, maxTapMovePx = 28f),
        )
    }

    @Test
    fun fullCompoundAndMultiFingerIdsClassifyCorrectly() {
        assertEquals(
            EnvironmentGestureId.SWIPE_LEFT_RIGHT,
            EnvironmentGestureClassifier.classifySingleFingerId(
                listOf(GesturePoint(300f, 200f), GesturePoint(180f, 200f), GesturePoint(310f, 205f)),
                firstLeg,
                secondLeg,
            ),
        )
        assertEquals(
            EnvironmentGestureId.SWIPE_RIGHT_UP,
            EnvironmentGestureClassifier.classifySingleFingerId(
                listOf(GesturePoint(200f, 300f), GesturePoint(320f, 300f), GesturePoint(325f, 180f)),
                firstLeg,
                secondLeg,
            ),
        )
        assertEquals(
            EnvironmentGestureId.SWIPE_3_LEFT,
            EnvironmentGestureClassifier.classifyMultiFingerId(
                fingerCount = 3, dxAvg = -110f, dyAvg = 8f, durationMs = 180L, minSwipePx = 70f, maxTapMovePx = 28f,
            ),
        )
        assertEquals(
            EnvironmentGestureId.SWIPE_4_UP,
            EnvironmentGestureClassifier.classifyMultiFingerId(
                fingerCount = 4, dxAvg = 4f, dyAvg = -120f, durationMs = 200L, minSwipePx = 70f, maxTapMovePx = 28f,
            ),
        )
        assertEquals(
            EnvironmentGestureId.HOLD_2,
            EnvironmentGestureClassifier.classifyMultiFingerId(
                fingerCount = 2, dxAvg = 3f, dyAvg = 2f, durationMs = 650L, minSwipePx = 70f, maxTapMovePx = 28f,
            ),
        )
        assertEquals(
            EnvironmentGestureId.HOLD_3,
            EnvironmentGestureClassifier.classifyMultiFingerId(
                fingerCount = 3, dxAvg = 2f, dyAvg = -4f, durationMs = 650L, minSwipePx = 70f, maxTapMovePx = 28f,
            ),
        )
        assertEquals(
            EnvironmentGestureId.TAP_4_1,
            EnvironmentGestureClassifier.classifyMultiFingerId(
                fingerCount = 4, dxAvg = 4f, dyAvg = 3f, durationMs = 120L, minSwipePx = 70f, maxTapMovePx = 28f,
            ),
        )
    }

    @Test
    fun roomGestureBindingsSwapOneToOneAndRoundTripJson() {
        val base = EnvironmentGestureMap.defaultMap()
        val res1 = base.assign(EnvironmentRoomAction.OPEN_SAVE_MENU, EnvironmentGestureId.SWIPE_3_UP)
        assertEquals(EnvironmentGestureId.SWIPE_3_UP, res1.map.gestureFor(EnvironmentRoomAction.OPEN_SAVE_MENU))
        assertEquals(EnvironmentRoomAction.OPEN_SAVE_MENU, res1.map.actionFor(EnvironmentGestureId.SWIPE_3_UP))
        assertNull(res1.swappedAction)

        val res2 = res1.map.assign(EnvironmentRoomAction.TURN_LEFT, EnvironmentGestureId.SWIPE_3_UP)
        assertEquals(EnvironmentGestureId.SWIPE_3_UP, res2.map.gestureFor(EnvironmentRoomAction.TURN_LEFT))
        assertEquals(EnvironmentRoomAction.OPEN_SAVE_MENU, res2.swappedAction)
        assertEquals(EnvironmentGestureId.SWIPE_2_LEFT, res2.map.gestureFor(EnvironmentRoomAction.OPEN_SAVE_MENU))

        val reservedIgnored = res2.map.assign(EnvironmentRoomAction.TURN_LEFT, EnvironmentGestureId.TAP_2_3)
        assertEquals(EnvironmentGestureId.SWIPE_3_UP, reservedIgnored.map.gestureFor(EnvironmentRoomAction.TURN_LEFT))

        val restored = EnvironmentGestureBindingsStore.fromJson(EnvironmentGestureBindingsStore.toJson(res2.map))
        assertEquals(EnvironmentGestureId.SWIPE_3_UP, restored.gestureFor(EnvironmentRoomAction.TURN_LEFT))
        assertEquals(EnvironmentGestureId.SWIPE_2_LEFT, restored.gestureFor(EnvironmentRoomAction.OPEN_SAVE_MENU))
    }
}
