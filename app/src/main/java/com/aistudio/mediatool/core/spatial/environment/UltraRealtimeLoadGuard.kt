package com.aistudio.mediatool.core.spatial.environment

/**
 * Diagnostic warning only. Two consecutive ~5-second content windows with
 * repeated transport underruns or at least 10% late DSP blocks. Never modifies
 * a preset or terminates playback. No per-block allocation or wall-clock timer.
 */
internal class UltraRealtimeLoadGuard(
    private val windowBlocks: Int = 469,
    private val deadlineNanos: Long = 10_666_667L,
) {
    private var blocks = 0
    private var misses = 0
    private var underruns = 0L
    private var badWindows = 0
    private var warned = false
    init { require(windowBlocks > 0 && deadlineNanos > 0) }

    fun observe(renderNanos: Long, underrunDelta: Long): Boolean {
        blocks++
        if (renderNanos > deadlineNanos) misses++
        underruns += underrunDelta.coerceAtLeast(0)
        if (blocks < windowBlocks) return false
        val bad = misses.toLong() * 10L >= blocks || underruns >= 3
        badWindows = if (bad) (badWindows + 1).coerceAtMost(2) else 0
        blocks = 0
        misses = 0
        underruns = 0
        if (badWindows < 2 || warned) return false
        warned = true
        return true
    }

    fun reset() {
        blocks = 0; misses = 0; underruns = 0; badWindows = 0; warned = false
    }
}
