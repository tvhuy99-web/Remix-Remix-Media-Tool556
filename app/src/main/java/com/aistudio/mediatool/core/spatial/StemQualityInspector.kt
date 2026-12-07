package com.aistudio.mediatool.core.spatial

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt
import kotlin.math.log10
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Read-only, bounded-memory inspection of the exact 48 kHz stereo PCM used
 * by both renderers. A negative correlation is a diagnostic, not proof of a
 * defect. Never align, normalize, invert or otherwise modify separated stems. */
internal object StemQualityInspector {
    private const val BLOCK = 4096
    private const val DEFAULT_RATE = 48000
    data class Track(val frames: Long, val peak: Double, val rms: Double, val stereoCorrelation: Double?)
    data class PairPhase(val first: Int, val second: Int, val correlation: Double?)
    data class Lag(val frames: Int, val correlation: Double)
    data class Reconstruction(val frames: Long, val relativeRmsError: Double?, val correlation: Double?,
                              val gainDeltaDb: Double?, val lags: List<Lag>)
    data class Report(val tracks: List<Track>, val pairs: List<PairPhase>, val mixPeak: Double,
                      val reconstruction: Reconstruction?, val referenceUnavailable: String?, val sampleRate: Int = DEFAULT_RATE) {
        val durationSpreadFrames get() = tracks.maxOf { it.frames } - tracks.minOf { it.frames }
        val silentTracks get() = tracks.count { it.rms < 1e-8 }
        // A global sum-vs-reference lag only; never attribute it to one stem.
        val stableLagFrames: Int? get() {
            val lags = reconstruction?.lags.orEmpty()
            return if (lags.size >= 2 && lags.maxOf { it.frames } - lags.minOf { it.frames } <= 2)
                lags.map { it.frames }.sorted()[lags.size / 2] else null
        }
    }

    private fun corr(dot: Double, a: Double, b: Double): Double? =
        if (a > 1e-20 && b > 1e-20) (dot / sqrt(a * b)).coerceIn(-1.0, 1.0) else null

    private class Reader(val file: File) : java.io.Closeable {
        val frames = file.length() / 8L
        private val bytes = ByteArray(BLOCK * 8)
        private val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        private val raf: RandomAccessFile
        init {
            require(file.isFile && frames > 0 && file.length() % 8L == 0L) { "PCM lớp âm thanh không hợp lệ." }
            raf = RandomAccessFile(file, "r")
        }
        fun read(pos: Long, count: Int, out: FloatArray) {
            out.fill(0f)
            val n = minOf(count.toLong(), (frames - pos).coerceAtLeast(0L)).toInt()
            if (n == 0) return
            raf.seek(pos * 8L)
            raf.readFully(bytes, 0, n * 8)
            buf.position(0)
            repeat(n * 2) { i ->
                val sample = buf.float
                require(sample.isFinite()) { "PCM lớp âm thanh chứa mẫu NaN hoặc vô hạn." }
                out[i] = sample
            }
        }
        override fun close() = raf.close()
    }

    suspend fun inspect(stems: List<File>, reference: File? = null, referenceUnavailable: String? = null, sampleRate: Int = DEFAULT_RATE): Report {
        require(stems.size in 1..6)
        val readers = mutableListOf<Reader>()
        try {
            stems.forEach { readers.add(Reader(it)) }
            val ref = reference?.let { Reader(it).also(readers::add) }
            val n = stems.size
            val lengths = readers.take(n).map { it.frames }
            val max = maxOf(lengths.max(), ref?.frames ?: 0L)
            val blocks = Array(n) { FloatArray(BLOCK * 2) }
            val referenceBlock = FloatArray(BLOCK * 2)
            val left = DoubleArray(n)
            val right = DoubleArray(n)
            val lr = DoubleArray(n)
            val peak = DoubleArray(n)
            val pairs = Array(n) { DoubleArray(n) }
            var mixPeak = 0.0
            var mixEnergy = 0.0
            var referenceEnergy = 0.0
            var error = 0.0
            var dot = 0.0
            var pos = 0L
            while (pos < max) {
                currentCoroutineContext().ensureActive()
                val count = minOf(BLOCK.toLong(), max - pos).toInt()
                for (j in 0 until n) readers[j].read(pos, count, blocks[j])
                ref?.read(pos, count, referenceBlock)
                for (i in 0 until count) {
                    for (j in 0 until n) {
                        val l = blocks[j][2*i].toDouble()
                        val r = blocks[j][2*i+1].toDouble()
                        left[j] += l*l
                        right[j] += r*r
                        lr[j] += l*r
                        peak[j] = maxOf(peak[j], abs(l), abs(r))
                    }
                    for (ch in 0..1) {
                        val index = i*2+ch
                        var sum = 0.0
                        for (j in 0 until n) {
                            val sample = blocks[j][index].toDouble()
                            sum += sample
                            for (k in j+1 until n) pairs[j][k] += sample * blocks[k][index]
                        }
                        mixPeak = maxOf(mixPeak, abs(sum))
                        mixEnergy += sum * sum
                        if (ref != null) {
                            val original = referenceBlock[index].toDouble()
                            referenceEnergy += original * original
                            dot += sum * original
                            val d = sum - original
                            error += d*d
                        }
                    }
                }
                pos += count
            }
            val tracks = lengths.indices.map { j ->
                Track(lengths[j], peak[j], sqrt((left[j]+right[j])/(2.0*lengths[j])),
                    corr(lr[j], left[j], right[j]))
            }
            val phase = buildList {
                for (j in 0 until n) for (k in j+1 until n)
                    add(PairPhase(j, k, corr(pairs[j][k], left[j]+right[j], left[k]+right[k])))
            }
            val reconstruction = ref?.let {
                Reconstruction(it.frames, if (referenceEnergy > 1e-20) sqrt(error/referenceEnergy) else null,
                    corr(dot, mixEnergy, referenceEnergy),
                    if (mixEnergy > 1e-20 && referenceEnergy > 1e-20) 10.0*log10(mixEnergy/referenceEnergy) else null,
                    measureLags(stems, it.file, minOf(lengths.max(), it.frames), sampleRate))
            }
            return Report(tracks, phase, mixPeak, reconstruction, referenceUnavailable, sampleRate)
        } finally { readers.forEach { runCatching { it.close() } } }
    }

    // Diagnostic lag estimate from three independent broadband windows. Positive
    // means the reconstructed mix is late. Ambiguous/repetitive/silent windows
    // deliberately return no result. Full-resolution refinement is integer only.
    private suspend fun measureLags(stems: List<File>, reference: File, overlap: Long, sampleRate: Int): List<Lag> {
        val rate = sampleRate.coerceIn(8_000, 192_000)
        val margin = rate / 4
        val step = (rate / 2_000).coerceAtLeast(1)
        val size = (rate / 10).coerceAtLeast(step * 4)
        val span = size + margin*2
        if (overlap < span.toLong()*3) return emptyList()
        fun read(file: File, start: Long, count: Int): FloatArray {
            val result = FloatArray(count*2)
            Reader(file).use { r ->
                val tmp = FloatArray(BLOCK*2)
                var done = 0
                while (done < count) {
                    val take = minOf(BLOCK, count-done)
                    r.read(start+done, take, tmp)
                    tmp.copyInto(result, done*2, 0, take*2)
                    done += take
                }
            }
            return result
        }
        fun average(pcm: FloatArray): DoubleArray {
            val out = DoubleArray(pcm.size/step)
            for (i in 0 until pcm.size/2/step) for (ch in 0..1) {
                var sum = 0.0
                for (j in 0 until step) sum += pcm[(i*step+j)*2+ch]
                out[i*2+ch] = sum/step
            }
            return out
        }
        fun score(a: DoubleArray,b: DoubleArray, start: Int): Double? {
            var dot = 0.0; var ea = 0.0; var eb = 0.0
            for (i in a.indices) {
                val x = a[i]; val y = b[start*2+i]
                dot += x*y; ea += x*x; eb += y*y
            }
            return corr(dot,ea,eb)
        }
        val results = mutableListOf<Lag>()
        for (fraction in listOf(1L,2L,3L)) {
            currentCoroutineContext().ensureActive()
            val start = (overlap-span)*fraction/4
            val original = read(reference, start+margin, size)
            val sum = FloatArray(span*2)
            stems.forEach { file ->
                val pcm = read(file,start,span)
                for (i in sum.indices) sum[i] += pcm[i]
            }
            val a = average(original); val b = average(sum)
            val coarse = DoubleArray(2*margin/step+1) { i -> score(a,b,i) ?: 0.0 }
            val best = coarse.indices.maxByOrNull { abs(coarse[it]) }!!
            val second = coarse.indices.filter { abs(it-best)>3 }.maxOfOrNull { abs(coarse[it]) } ?: 0.0
            if (abs(coarse[best]) < .70 || abs(coarse[best])-second < .03) continue
            val fullA = DoubleArray(original.size) { original[it].toDouble() }
            val fullB = DoubleArray(sum.size) { sum[it].toDouble() }
            val lo = maxOf(0,best*step-step)
            val hi = minOf(2*margin,best*step+step)
            var chosen = lo
            var value = 0.0
            for (i in lo..hi) {
                val v = score(fullA,fullB,i) ?: 0.0
                if (abs(v)>abs(value)) { chosen=i; value=v }
            }
            if (abs(value)>=.70) results.add(Lag(chosen-margin,value))
        }
        return results
    }
}
