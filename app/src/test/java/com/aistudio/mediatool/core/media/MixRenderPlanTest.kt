package com.aistudio.mediatool.core.media

import org.junit.Assert.*
import org.junit.Test

class MixRenderPlanTest {
    private fun track(path: String, duration: Long, start: Long = 0L, end: Long? = null) =
        MixTrackConfig(path, duration, listOf(TimelineSegment(start, end)), 0.5f, 25)

    @Test fun previewUsesSameGraphAndExactSampleOffset() {
        val plan = MixRenderPlan.build(track("base.wav", 5000),
            listOf(track("bg.wav", 4000, 1500, 3500)), false, false, false, true, 0.1)
        assertEquals(5000L, plan.durationMs)
        assertTrue(plan.graph.contains("atrim=end_sample=96000"))
        assertTrue(plan.graph.contains("adelay=1500|1500"))
        assertTrue(plan.graph.contains("sidechaincompress="))
        assertTrue(plan.graph.contains("alimiter="))
        assertTrue(plan.graph.contains("afade=t=in:ss=0:ns=4800"))
        val preview = plan.previewCommand("pipe", 1234)
        assertTrue(preview.contains(plan.graph))
        assertTrue(preview.contains("atrim=start_sample=59232"))
        assertTrue(preview.contains("pcm_f32le"))
    }

    @Test fun openEndedSourcesAreNeverTruncatedToRoundedMetadata() {
        val plan = MixRenderPlan.build(track("base.wav", 9999), listOf(track("bg.wav", 1000)),
            false, false, false, false, 0.0)
        assertFalse(plan.graph.contains("atrim=end_sample"))
        assertEquals(9999L, plan.durationMs)
    }

    @Test fun loopIsBoundedAndFadeOutOccursAtProjectEnd() {
        val plan = MixRenderPlan.build(track("base.wav", 10000),
            listOf(track("bg.wav", 2000, 1000)), true, false, true, false, 0.1)
        assertEquals(10000L, plan.durationMs)
        assertTrue(plan.inputs.contains("-stream_loop -1"))
        assertTrue(plan.graph.contains("atrim=end_sample=432000"))
        assertTrue(plan.graph.contains("afade=t=out:ss=427200:ns=4800"))
        assertTrue(plan.graph.contains("duration=first"))
    }

    @Test fun videoTimelineRetainsOriginalDurationWhenBaseAudioIsShortened() {
        val plan = MixRenderPlan.build(track("base.mp4",10000,1000,2000),
            listOf(track("bg.wav",10000)),true,false,false,false,0.0)
        assertEquals(10000L,plan.durationMs)
        assertTrue(plan.graph.contains("[a0]apad,atrim=end_sample=480000[base_video]"))
        assertTrue(plan.graph.contains("[base_video][a1]amix="))
    }

    @Test fun mutedBaseAndFiveBackgroundTracksAreSupported() {
        val plan = MixRenderPlan.build(track("base.mp4", 8000).copy(hasAudio = false),
            (1..5).map { track("bg$it.wav", 1000) }, true, true, false, true, 0.0)
        assertTrue(plan.graph.contains("anullsrc="))
        assertTrue(plan.graph.contains("amix=inputs=6"))
        assertFalse(plan.graph.contains("sidechaincompress="))
        assertTrue(plan.graph.contains("[5:a:0]"))
        assertEquals(8000L, plan.durationMs)
    }
}
