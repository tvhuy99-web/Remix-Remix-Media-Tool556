package com.aistudio.mediatool.core.media

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class VideoCompressionPolicyTest {
    @Test fun sizePlanUsesActualBytesAndMuxReserve() {
        val plan = VideoCompressionPolicy.plan(60_000_000, 60_000, 1, 1080, null, 50, true)
        assertEquals(30_000_000L, plan.targetBytes)
        assertEquals(3_920_000, plan.targetTotalBitrate)
        assertEquals(3_792_000, plan.videoBitrate)
        assertTrue(plan.feasible)
    }

    @Test fun smallSourceCannotBeInflatedByQualityFloor() {
        val plan = VideoCompressionPolicy.plan(3_000_000, 60_000, 400_000, 720, null, 50, true)
        assertTrue(!plan.feasible)
        assertTrue(runCatching { plan.requireFeasible() }.isFailure)
        assertTrue(plan.videoBitrate + plan.audioBitrate < 400_000)
    }

    @Test fun silentVideoHasNoPhantomAudioBudget() {
        val plan = VideoCompressionPolicy.plan(60_000_000, 60_000, 0, 720, null, 50, false)
        assertEquals(0, plan.audioBitrate)
        assertEquals(plan.targetTotalBitrate, plan.videoBitrate)
    }

    @Test fun actualSizeWarningsAreHonest() {
        assertTrue(VideoCompressionPolicy.resultMessage(1000, 1200, 500).contains("không tiết kiệm"))
        assertTrue(VideoCompressionPolicy.resultMessage(1000, 600, 500).contains("vượt mục tiêu"))
    }

    @Test
    fun `720p request downscales 1080p source`() {
        assertEquals(720, VideoCompressionPolicy.effectiveHeight(1080, 1))
    }

    @Test
    fun `720p request never upscales 480p source`() {
        assertNull(VideoCompressionPolicy.effectiveHeight(480, 1))
    }

    @Test
    fun `portrait rotation resolves display height from raw width`() {
        assertEquals(1920, VideoCompressionPolicy.displayHeight(rawWidth = 1920, rawHeight = 1080, rotationDegrees = 90))
        assertEquals(1920, VideoCompressionPolicy.displayHeight(rawWidth = 1920, rawHeight = 1080, rotationDegrees = 270))
        assertEquals(1080, VideoCompressionPolicy.displayHeight(rawWidth = 1920, rawHeight = 1080, rotationDegrees = 0))
        assertEquals(1080, VideoCompressionPolicy.displayHeight(rawWidth = 1920, rawHeight = 1080, rotationDegrees = 180))
    }

    @Test
    fun `resolution aware floor prevents extreme macroblocking on 1080p`() {
        val low1080p = VideoCompressionPolicy.targetVideoBitrate(
            sourceBitrate = 2_000_000,
            sourceHeight = 1080,
            outputHeight = null,
            qualityPercent = 10,
        )
        val low480p = VideoCompressionPolicy.targetVideoBitrate(
            sourceBitrate = 2_000_000,
            sourceHeight = 1080,
            outputHeight = 480,
            qualityPercent = 10,
        )
        assertEquals(1_200_000, low1080p)
        assertEquals(300_000, low480p)
    }

    @Test
    fun `70 percent means about 70 percent total bitrate`() {
        val sourceTotal = 7_000_000
        val targetVideo = VideoCompressionPolicy.targetVideoBitrate(
            sourceBitrate = sourceTotal,
            sourceHeight = 1080,
            outputHeight = null,
            qualityPercent = 70,
        )
        val targetTotal = targetVideo + VideoCompressionPolicy.TARGET_AUDIO_BITRATE
        assertEquals(4_900_000, targetTotal)
    }

    @Test
    fun `100 percent targets original total bitrate`() {
        val sourceTotal = 10_000_000
        val targetVideo = VideoCompressionPolicy.targetVideoBitrate(
            sourceBitrate = sourceTotal,
            sourceHeight = 1080,
            outputHeight = null,
            qualityPercent = 100,
        )
        assertEquals(sourceTotal, targetVideo + VideoCompressionPolicy.TARGET_AUDIO_BITRATE)
    }

    @Test
    fun `lower target size produces lower bitrate`() {
        val low = VideoCompressionPolicy.targetVideoBitrate(
            sourceBitrate = 20_000_000,
            sourceHeight = 1080,
            outputHeight = null,
            qualityPercent = 30,
        )
        val high = VideoCompressionPolicy.targetVideoBitrate(
            sourceBitrate = 20_000_000,
            sourceHeight = 1080,
            outputHeight = null,
            qualityPercent = 90,
        )
        assertTrue(low < high)
    }

    @Test
    fun `target total bitrate helper follows requested ratio`() {
        assertEquals(3_500_000, VideoCompressionPolicy.targetTotalBitrate(5_000_000, 70))
    }
}
