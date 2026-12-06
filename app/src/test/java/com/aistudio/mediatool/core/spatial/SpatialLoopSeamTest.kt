package com.aistudio.mediatool.core.spatial

import org.junit.Assert.*
import org.junit.Test

class SpatialLoopSeamTest {
    @Test fun discontinuityIsSmoothedWithoutChangingPeriodOrOuterEndpoints() {
        val n = 1000L
        val seam = SpatialLoopSeam(n, 48_000, floatArrayOf(1f, .5f, 1f, .5f), floatArrayOf(-1f, -.5f, -1f, -.5f))
        val tail = FloatArray(480) { if (it % 2 == 0) -1f else -.5f }
        val head = FloatArray(480) { if (it % 2 == 0) 1f else .5f }
        seam.apply(tail, 0, 240, n - 240, n - 240, n * 2)
        seam.apply(head, 0, 240, 0, n, n * 2)
        assertEquals(0f, tail[478], 1e-7f)
        assertEquals(tail[478], head[0], 1e-7f)
        assertEquals(tail[479], head[1], 1e-7f)
        assertEquals(-1f, tail[0], 1e-7f)
        assertEquals(1f, head[478], 1e-7f)
        val first = floatArrayOf(1f, .5f)
        seam.apply(first, 0, 1, 0, 0, n * 2)
        assertArrayEquals(floatArrayOf(1f, .5f), first, 0f)
        val last = floatArrayOf(-1f, -.5f)
        seam.apply(last, 0, 1, n - 1, 2 * n - 1, n * 2)
        assertArrayEquals(floatArrayOf(-1f, -.5f), last, 0f)
    }

    @Test fun seamlessLoopRemainsBitIdentical() {
        val seam = SpatialLoopSeam(1000, 48_000, floatArrayOf(0f, 0f, .01f, .01f), floatArrayOf(-.02f, -.02f, -.01f, -.01f))
        val data = floatArrayOf(-.01f, -.01f, 0f, 0f)
        val before = data.copyOf()
        seam.apply(data, 0, 1, 999, 999, 2000)
        seam.apply(data, 2, 1, 0, 1000, 2000)
        assertArrayEquals(before, data, 0f)
    }

    @Test fun shortLoopAndSplitBlocksStayContinuous() {
        val seam = SpatialLoopSeam(2, 48_000, floatArrayOf(1f, .5f, -1f, -.5f), floatArrayOf(1f, .5f, -1f, -.5f))
        // Large natural slope: do not flatten a legitimate short periodic waveform.
        val data = floatArrayOf(-1f, -.5f, 1f, .5f)
        val before = data.copyOf()
        seam.apply(data, 0, 1, 1, 1, 4)
        seam.apply(data, 2, 1, 0, 2, 4)
        assertArrayEquals(before, data, 0f)
    }
}
