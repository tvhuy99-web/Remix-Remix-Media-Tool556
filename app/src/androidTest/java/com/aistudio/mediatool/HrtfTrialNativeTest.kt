package com.aistudio.mediatool

import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aistudio.mediatool.core.spatial.HrtfDirection
import com.aistudio.mediatool.core.spatial.HrtfStimulus
import com.aistudio.mediatool.core.spatial.HrtfTrialNative
import com.aistudio.mediatool.core.spatial.HrtfTrialSignals
import com.aistudio.mediatool.core.spatial.HrtfTrialSpec
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import kotlin.math.abs

@RunWith(AndroidJUnit4::class)
class HrtfTrialNativeTest {
    @Test fun defaultHrtfRendersDirectionalStereoAndStableRepeat() {
        val left = HrtfTrialSpec(HrtfDirection(-90f, 0f, "left"), HrtfStimulus.BROADBAND, 7)
        val right = left.copy(direction = HrtfDirection(90f, 0f, "right"))
        val up = left.copy(direction = HrtfDirection(0f, 60f, "up"))
        val clips = HrtfTrialNative.renderBatch(null, listOf(left, right, up, left))
        fun energy(pcm: FloatArray, ear: Int): Double =
            (ear until pcm.size step 2).sumOf { pcm[it].toDouble() * pcm[it] }
        for (clip in clips) {
            assertTrue(clip.size >= HrtfTrialSignals.FRAMES * 2 && clip.size % 1024 == 0)
            assertTrue(clip.all(Float::isFinite))
            assertTrue(energy(clip, 0) + energy(clip, 1) > 1e-10)
        }
        assertTrue("Left stimulus should favor left ear", energy(clips[0], 0) > energy(clips[0], 1))
        assertTrue("Right stimulus should favor right ear", energy(clips[1], 1) > energy(clips[1], 0))
        assertArrayEquals(clips[0], clips[3], 1e-6f)
        val matched = HrtfTrialSignals.matchLevels(clips)
        assertTrue(matched.all { clip -> clip.all { abs(it) <= HrtfTrialSignals.peakLimit + 1e-6 } })
    }
}
