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
}
