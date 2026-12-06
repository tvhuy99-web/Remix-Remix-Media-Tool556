package com.aistudio.mediatool.core.spatial

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

class SpatialPreparationTest {
    @Test
    fun invalidatedNativeResultIsDisposedAndNeverPublished() {
        val started = CountDownLatch(1)
        val proceed = CountDownLatch(1)
        val disposed = CountDownLatch(1)
        val loader = SpatialPreparation<String>("test-spatial-loader") { disposed.countDown() }
        try {
            loader.request("old") {
                started.countDown()
                check(proceed.await(3, TimeUnit.SECONDS))
                "old handle"
            }
            assertTrue(started.await(3, TimeUnit.SECONDS))
            loader.invalidate()
            proceed.countDown()
            assertTrue(disposed.await(3, TimeUnit.SECONDS))
            assertNull(loader.take())
        } finally {
            proceed.countDown()
            loader.close()
        }
    }

    @Test
    fun sameLatencyCrossfadeStartsOnOldAndEndsOnNew() {
        val fade = SpatialTransition(128, 128, 48000, 512)
        val old = FloatArray(512 * 2) { 0.5f }
        val next = FloatArray(512 * 2) { -0.5f }
        fade.mix(old, next, 512)
        assertEquals(0.5f, next[0], 1e-6f)
        repeat(20) {
            next.fill(-0.5f)
            fade.mix(old, next, 512)
            assertTrue(next.all { it.isFinite() && it in -0.50001f..0.50001f })
        }
        assertTrue(fade.finished)
        assertEquals(-0.5f, next.last(), 1e-6f)
    }

    @Test
    fun fallbackPreservesCenterAndSurroundsAndFiniteOutput() {
        val out = FloatArray(4)
        spatialFallbackStereo(floatArrayOf(0f, 0f, 1f, 0f, 0f, 0f, 0f, 0f,
            Float.NaN, 0f, 0f, 0f, 1f, 0f, 1f, 0f), out, 2, 8)
        assertEquals(out[0], out[1], 1e-6f)
        assertTrue(out[0] > 0.4f)
        assertTrue(out[2] > 0.4f)
        assertEquals(0f, out[3], 1e-6f)
        assertTrue(out.all { it.isFinite() && it in -1f..1f })
    }
}
