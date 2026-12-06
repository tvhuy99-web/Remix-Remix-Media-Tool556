package com.aistudio.mediatool.core.analysis

import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

internal data class AudioAnalysisSource(
    val name: String, val codec: String, val sampleRate: Int, val channels: Int,
    val layout: String, val sampleFormat: String, val bits: Int?,
    val integerBits: Int, val durationMs: Long?, val audioStreams: Int,
) {
    val losslessCodec: Boolean get() = codec in setOf("flac","alac") ||
        codec.matches(Regex("pcm_([su](8|16|24|32|64)|(f32|f64))(le|be)?"))
}

internal fun amplitudeDb(value: Double): Double? =
    if (value.isFinite() && value > 0.0) 20.0*log10(value) else null

internal fun powerDb(value: Double): Double? =
    if (value.isFinite() && value > 0.0) 10.0*log10(value) else null

internal data class AnalysisPoint(
    val startFrame: Long, val frames: Long, val minimum: Double, val maximum: Double,
    val rmsPower: Double, val peak: Double, val fullScale: Long, val overScale: Long,
    val minCorrelation: Double?, val shortTermLufs: Double?, val bands: List<Double>,
)

internal data class AudioAnalysisReport(
    val source: AudioAnalysisSource,
    val frames: Long,
    val integratedLufs: Double?,
    val loudnessRangeLu: Double?,
    val truePeakDbtp: Double?,
    val samplePeakDbfs: Double?,
    val rmsDbfs: Double?,
    val fullScaleSamples: Long,
    val overScaleSamples: Long,
    val channelRmsDbfs: List<Double?>,
    val dcOffsets: List<Double>,
    val correlation: Double?,
    val spectrum: List<Double>,
    val timeline: List<AnalysisPoint>,
) {
    val durationMs get() = frames*1000L/source.sampleRate
    val balanceDb: Double? get() = if (channelRmsDbfs.size == 2)
        channelRmsDbfs[0]?.let { left -> channelRmsDbfs[1]?.let { right -> left-right } } else null
    val crestDb: Double? get() = samplePeakDbfs?.let { peak -> rmsDbfs?.let { peak-it } }
    val silent: Boolean get() = samplePeakDbfs == null
    val frequencyLimitHz: Int get() = source.sampleRate/2

    /** The display groups log-spaced FFT power bands, not subjective quality scores. */
    fun frequencyShares(): List<Double>? {
        val totals = DoubleArray(3)
        spectrum.forEachIndexed { i, value ->
            val hz = 20.0*(frequencyLimitHz/20.0).pow((i+0.5)/spectrum.size)
            totals[if (hz < 250) 0 else if (hz < 2000) 1 else 2] += value
        }
        val sum = totals.sum()
        return if (sum > 0 && sum.isFinite()) totals.map { it/sum } else null
    }

    fun warnings(ceiling: Double): List<String> = buildList {
        if (silent) add("Tệp không chứa tín hiệu âm thanh khác 0.")
        if (truePeakDbtp != null && truePeakDbtp > ceiling + 0.005)
            add("Đỉnh âm thanh cao hơn mức tham chiếu; cân nhắc giảm âm lượng khi xuất.")
        if (overScaleSamples > 0) add("Có mẫu vượt toàn thang; có thể vỡ tiếng khi phát hoặc chuyển sang PCM số nguyên.")
        else if (fullScaleSamples > 0) add("Có mẫu chạm giới hạn. Hãy nghe lại đoạn được đánh dấu; chưa đủ bằng chứng khẳng định vỡ tiếng.")
        balanceDb?.let { if (kotlin.math.abs(it) > 3.0) add("Một bên trái/phải lớn hơn đáng kể. Có thể là chủ ý của bản phối.") }
        if (source.channels == 2 && channelRmsDbfs.count { it == null } == 1)
            add("Một kênh không có tín hiệu.")
        if (correlation != null && correlation < -0.1)
            add("Hai kênh có tương quan âm; hãy kiểm tra khi nghe bằng loa mono.")
        if (dcOffsets.any { kotlin.math.abs(it) > 0.01 }) add("Có độ lệch tín hiệu đáng chú ý (DC offset).")
        if (integratedLufs == null && !silent) add("Không đủ tín hiệu đủ lớn hoặc đủ dài để xác định độ lớn toàn bài.")
        if (source.audioStreams > 1) add("Chỉ phân tích luồng âm thanh đầu tiên; tệp có nhiều luồng.")
    }

    companion object {
        fun fromNative(source: AudioAnalysisSource, values: DoubleArray, points: List<AnalysisPoint>): AudioAnalysisReport {
            require(values.size == 77 && values[5].isFinite() && values[5] > 0)
            require(values.sliceArray(2..4).all { it.isFinite() && it >= 0.0 })
            val frames = values[5].toLong()
            require(points.sumOf { it.frames } == frames)
            fun finite(i: Int) = values[i].takeIf(Double::isFinite)
            val spectrum = values.drop(13)
            require(spectrum.all { it.isFinite() && it >= 0.0 })
            return AudioAnalysisReport(source,frames,finite(0),finite(1),amplitudeDb(values[2]),
                amplitudeDb(values[3]),powerDb(values[4]),values[6].toLong(),values[7].toLong(),
                (0 until source.channels).map { powerDb(values[8+it]) },
                (0 until source.channels).map { values[10+it] },finite(12),spectrum,points)
        }
    }
}

/** Bounded, frame-weighted chart summaries. Every PCM frame is measured;
 * only the display resolution is coarsened as a recording grows.
 */
internal class AnalysisTimeline(private val blockFrames: Int = 4096, private val maxPoints: Int = 256) {
    init { require(blockFrames > 0 && maxPoints >= 4 && maxPoints % 2 == 0) }
    private class Bucket(val start: Long) {
        var frames = 0L
        var min = Double.POSITIVE_INFINITY
        var max = Double.NEGATIVE_INFINITY
        var power = 0.0
        var peak = 0.0
        var hits = 0L
        var overs = 0L
        var correlation: Double? = null
        var shortTerm: Double? = null
        val spectrum = DoubleArray(64)
        fun add(count: Long, low: Double, high: Double, weightedPower: Double, maxPeak: Double,
                fullScale: Long, overScale: Long, corr: Double?, st: Double?,
                values: DoubleArray, offset: Int, bandWeight: Double) {
            frames += count; min = minOf(min,low); max = maxOf(max,high)
            power += weightedPower; peak = maxOf(peak,maxPeak)
            hits += fullScale; overs += overScale
            if (corr != null) correlation = minOf(correlation ?: corr,corr)
            shortTerm = st
            for (i in spectrum.indices) spectrum[i] += values[offset+i]*bandWeight
        }
        fun merge(next: Bucket) {
            require(start+frames == next.start)
            add(next.frames,next.min,next.max,next.power,next.peak,next.hits,next.overs,
                next.correlation,next.shortTerm,next.spectrum,0,1.0)
        }
        fun point() = AnalysisPoint(start,frames,min,max,power/frames,peak,hits,overs,
            correlation,shortTerm,spectrum.map { it/frames })
    }
    private var target = blockFrames.toLong()
    private val buckets = mutableListOf<Bucket>()
    var frames: Long = 0L
        private set
    fun add(count: Int, block: DoubleArray) {
        require(count in 1..blockFrames && block.size == 72)
        if (buckets.lastOrNull()?.frames?.let { it+count > target } != false) {
            if (buckets.size >= maxPoints) {
                val merged = ArrayList<Bucket>(maxPoints/2)
                for (i in buckets.indices step 2) {
                    val first = buckets[i]
                    if (i+1 < buckets.size) first.merge(buckets[i+1])
                    merged += first
                }
                buckets.clear(); buckets.addAll(merged)
                target = Math.multiplyExact(target,2)
            }
            if (buckets.lastOrNull()?.frames?.let { it+count > target } != false) buckets += Bucket(frames)
        }
        buckets.last().add(count.toLong(),block[0],block[1],block[2]*count,block[3],
            block[4].toLong(),block[5].toLong(),block[6].takeIf(Double::isFinite),
            block[7].takeIf(Double::isFinite),block,8,count.toDouble())
        frames += count
    }
    fun points(): List<AnalysisPoint> = buckets.map { it.point() }
}

internal object AudioComparison {
    fun gains(a: AudioAnalysisReport?, b: AudioAnalysisReport?): Pair<Float,Float>? {
        val la = a?.integratedLufs ?: return null
        val lb = b?.integratedLufs ?: return null
        val target = minOf(la,lb)
        return 10.0.pow((target-la)/20).toFloat().coerceIn(0f,1f) to
            10.0.pow((target-lb)/20).toFloat().coerceIn(0f,1f)
    }
}
