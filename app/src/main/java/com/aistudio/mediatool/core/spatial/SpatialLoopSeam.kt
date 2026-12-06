package com.aistudio.mediatool.core.spatial

import kotlin.math.abs

/**
 * Length-preserving, stereo-linked endpoint smoothing, mirrored in spatial_loop_seam.h.
 * Only repair a discontinuity larger than local sample slopes. Blend both ends
 * toward their shared midpoint over at most 5 ms per side, without changing
 * the first start, last end, source period or any samples outside the seam.
 */
internal class SpatialLoopSeam(
    private val trackFrames: Long,
    sampleRate: Int,
    head: FloatArray,
    tail: FloatArray,
) {
    private val radius = minOf(trackFrames / 2, maxOf(1, sampleRate / 200).toLong())
    private val midpoint = FloatArray(2)
    private var repair = false

    init {
        if (radius > 0 && head.size >= 4 && tail.size >= 4 &&
            head.all { it.isFinite() } && tail.all { it.isFinite() }) {
            for (ch in 0..1) {
                val first = head[ch]
                val last = tail[ch + 2]
                val slope = maxOf(abs(head[ch + 2] - first), abs(last - tail[ch]))
                if (abs(first - last) > maxOf(0.002f, 2f * slope)) repair = true
                midpoint[ch] = first * 0.5f + last * 0.5f
            }
        }
    }

    // The environment uses planar mono PCM. Both stereo partners share the
    // same repair decision and envelope, but use their own midpoint.
    fun applyMono(samples: FloatArray, offset: Int, count: Int, cursor: Long,
                  headWrap: Boolean, tailWrap: Boolean, channel: Int) {
        if (!repair || count <= 0) return
        if ((!headWrap || cursor >= radius) && (!tailWrap || cursor + count <= trackFrames - radius)) return
        for (i in 0 until count) {
            val pos = cursor + i
            val distance = when {
                headWrap && pos < radius -> pos
                tailWrap && pos >= trackFrames - radius -> trackFrames - 1 - pos
                else -> continue
            }
            val t = if (radius <= 1L) 1f else 1f - distance.toFloat() / (radius - 1).toFloat()
            val w = t * t * (3f - 2f * t)
            val index = offset + i
            samples[index] = samples[index] * (1f - w) + midpoint[channel] * w
        }
    }

    fun apply(samples: FloatArray, offset: Int, count: Int, cursor: Long, timelineFrame: Long, timelineLength: Long) {
        if (!repair || count <= 0) return
        val cycleStart = timelineFrame - cursor
        val headWrap = cycleStart > 0
        val tailWrap = trackFrames < timelineLength - cycleStart
        if ((!headWrap || cursor >= radius) && (!tailWrap || cursor + count <= trackFrames - radius)) return
        for (i in 0 until count) {
            val pos = cursor + i
            val distance = when {
                headWrap && pos < radius -> pos
                tailWrap && pos >= trackFrames - radius -> trackFrames - 1 - pos
                else -> continue
            }
            val t = if (radius <= 1L) 1f else 1f - distance.toFloat() / (radius - 1).toFloat()
            val w = t * t * (3f - 2f * t)
            for (ch in 0..1) {
                val index = offset + i * 2 + ch
                samples[index] = samples[index] * (1f - w) + midpoint[ch] * w
            }
        }
    }
}
