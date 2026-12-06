package com.aistudio.mediatool.core.analysis

internal data class AnalysisRegion(val startFrame: Long, val endFrame: Long, val samples: Long = 0)
internal data class AnalysisFindingsResult(
    val fullScaleRegions: List<AnalysisRegion> = emptyList(),
    val omittedFullScaleRegions: Long = 0,
    val quietRegions: List<AnalysisRegion> = emptyList(),
    val omittedQuietRegions: Long = 0,
)

/** Independent from the downsampled chart. Full-scale bounds are source frame
 * positions measured by native code; close hits are grouped, not invented
 * continuous clipping. Quiet regions use complete low-peak PCM blocks.
 */
internal class AnalysisFindings(private val rate: Int, private val limit: Int = 128) {
    init { require(rate > 0 && limit > 0) }
    private val hits = mutableListOf<AnalysisRegion>()
    private val quiet = mutableListOf<AnalysisRegion>()
    private var activeHit: AnalysisRegion? = null
    private var activeQuiet: AnalysisRegion? = null
    private var omittedHits = 0L
    private var omittedQuiet = 0L
    private var finished = false

    private fun flushHit() {
        activeHit?.let { if(hits.size < limit) hits += it else omittedHits++ }
        activeHit = null
    }
    private fun flushQuiet() {
        activeQuiet?.takeIf { it.endFrame-it.startFrame >= rate }?.let {
            if(quiet.size < limit) quiet += it else omittedQuiet++
        }
        activeQuiet = null
    }
    fun add(start: Long, frames: Int, block: DoubleArray) {
        check(!finished)
        require(start >= 0 && frames > 0 && block.size == 74)
        val count = block[4].toLong()
        if (count > 0) {
            val first = block[72].toLong()
            val last = block[73].toLong()
            require(first in 0 until frames.toLong() && last in first until frames.toLong())
            val region = AnalysisRegion(start+first,start+last+1,count)
            val previous = activeHit
            if (previous != null && region.startFrame-previous.endFrame <= rate/10L) {
                activeHit = previous.copy(endFrame=region.endFrame,samples=previous.samples+count)
            } else {
                flushHit()
                activeHit = region
            }
        } else if (activeHit?.let { start+frames-it.endFrame > rate/10L } == true) flushHit()
        if (block[3] <= 0.001) {
            activeQuiet = activeQuiet?.copy(endFrame=start+frames) ?: AnalysisRegion(start,start+frames)
        } else flushQuiet()
    }
    fun finish(): AnalysisFindingsResult {
        check(!finished)
        finished = true
        flushHit(); flushQuiet()
        return AnalysisFindingsResult(hits.toList(),omittedHits,quiet.toList(),omittedQuiet)
    }
}
