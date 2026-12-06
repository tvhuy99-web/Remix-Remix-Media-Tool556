package com.aistudio.mediatool.core.spatial

import org.junit.Assert.*
import org.junit.Test

class HrtfCalibrationTest {
    private val correct = HrtfCalibrationScoring.Answer(HrtfDirection.standard[0], 5, 5)

    @Test fun sphericalErrorHandlesRearWrapAndUnknown() {
        val rearA = HrtfDirection(180f, 0f, "rear")
        val rearB = HrtfDirection(-180f, 0f, "rear")
        val wrapped = HrtfCalibrationScoring.observe(rearA, correct.copy(direction = rearB))
        assertEquals(0.0, wrapped.angularError, 1e-5)
        assertEquals(true, wrapped.frontBackCorrect)
        val reversal = HrtfCalibrationScoring.observe(rearA, correct)
        assertEquals(180.0, reversal.angularError, 1e-5)
        assertEquals(false, reversal.frontBackCorrect)
        val unknown = HrtfCalibrationScoring.observe(rearA, correct.copy(direction = null))
        assertEquals(180.0, unknown.angularError, 0.0)
        assertEquals(false, unknown.frontBackCorrect)
        assertNull(HrtfCalibrationScoring.observe(HrtfDirection.standard[2], correct).frontBackCorrect)
    }

    @Test fun adaptiveStagesUseDisjointDirectionsAndMatchedGroups() {
        val ids = listOf(null, "a", "b", "c", "d", "e", "f", "g", "h")
        val session = HrtfCalibrationSession(ids, null, 1234)
        val sets = mutableMapOf<HrtfCalibrationSession.Stage, MutableSet<HrtfDirection>>()
        val groupCandidates = mutableMapOf<Int, Set<String?>>()
        while (session.stage != HrtfCalibrationSession.Stage.COMPLETE) {
            val group = checkNotNull(session.currentGroup)
            sets.getOrPut(session.stage) { mutableSetOf() }.add(group.spec.direction)
            groupCandidates[group.number] = group.candidateIds.toSet()
            assertTrue(null in group.candidateIds)
            try { session.submit(correct); fail("unplayed trial accepted") } catch (_: IllegalStateException) {}
            val id = group.candidateIds[session.currentIndex]
            session.markPlayed(group.number, session.currentIndex)
            val answer = if (id == "a") correct.copy(direction = group.spec.direction)
                else HrtfCalibrationScoring.Answer(null, 1, 1)
            session.submit(answer)
        }
        val result = checkNotNull(session.result)
        assertEquals("a", result.finalist)
        assertTrue(result.decision.recommend)
        assertEquals(6, result.decision.pairedWins)
        assertEquals(64, result.answered) // 9*4 + 4*4 + 2*6
        val all = sets.values.flatten()
        assertEquals(14, all.size)
        assertEquals(14, all.toSet().size)
        assertEquals(14, groupCandidates.size)
    }

    @Test fun tiedOrPoorHoldoutKeepsReference() {
        val a = List(6) { HrtfCalibrationScoring.observe(HrtfDirection.standard[0], correct) }
        assertFalse(HrtfCalibrationScoring.decide(a,a).recommend)
        val poor = List(6) { HrtfCalibrationScoring.observe(HrtfDirection.standard[4], correct) }
        assertFalse(HrtfCalibrationScoring.decide(a,poor).recommend)
    }

    @Test fun customReferenceAlwaysSurvivesAndPlaybackCanBeInvalidated() {
        val session = HrtfCalibrationSession(listOf(null, "current", "new"), "current", 55)
        val group = checkNotNull(session.currentGroup)
        session.markPlayed(group.number, 0)
        session.invalidatePlayback()
        assertFalse(session.played)
        try { session.submit(correct); fail() } catch (_: IllegalStateException) {}
        while (session.stage != HrtfCalibrationSession.Stage.COMPLETE) {
            val g = checkNotNull(session.currentGroup)
            assertTrue("current" in g.candidateIds)
            session.markPlayed(g.number, session.currentIndex)
            session.submit(correct.copy(direction = g.spec.direction))
        }
        assertFalse(checkNotNull(session.result).decision.recommend)
    }
}
