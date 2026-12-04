package com.aistudio.mediatool.core.ml

import java.util.Arrays
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * Host-side STFT/iSTFT for spectrogram ONNX stem models (SCNet Small, Mel-Band RoFormer).
 *
 * Matches PyTorch `torch.stft(..., center=True, pad_mode="reflect", return_complex=True)` and
 * `torch.istft(...)` including full Nyquist bin (`nFft / 2 + 1`), optional right zero-padding,
 * periodic Hann or rectangular window, and optional `1/sqrt(nFft)` normalization.
 */
internal class SpectrogramOnnxDsp(private val contract: SpectrogramOnnxContract) {
    private val n = contract.nFft
    private val hop = contract.hopLength
    private val bins = contract.frequencyBins
    private val timeFrames = contract.timeFrames
    private val chunkFrames = contract.chunkFrames
    private val paddedFrames = contract.paddedFrames
    private val halfN = n / 2
    private val olaLength = (timeFrames - 1) * hop + n
    private val normScale = if (contract.normalized) sqrt(n.toDouble()).toFloat() else 1f
    private val invNormScale = 1f / normScale

    private val fft = MixedRadixFft(n)
    private val window = FloatArray(n) { index ->
        when (contract.windowType) {
            SpectrogramWindowType.PERIODIC_HANN ->
                (0.5 * (1.0 - cos(2.0 * PI * index.toDouble() / n.toDouble()))).toFloat()
            SpectrogramWindowType.RECTANGULAR -> 1f
        }
    }
    private val windowSquared = FloatArray(n) { index -> window[index] * window[index] }
    private val paddedChannel = FloatArray(paddedFrames)
    private val fftReal = FloatArray(n)
    private val fftImag = FloatArray(n)
    private val overlapAdd = FloatArray(olaLength)
    private val envelope = FloatArray(olaLength).also { destination ->
        for (frame in 0 until timeFrames) {
            val start = frame * hop
            for (i in 0 until n) destination[start + i] += windowSquared[i]
        }
    }

    fun forward(left: FloatArray, right: FloatArray, destination: FloatArray) {
        require(left.size == chunkFrames && right.size == chunkFrames) {
            "Cần đúng $chunkFrames mẫu cho mỗi kênh"
        }
        require(destination.size == contract.inputTensorElements) {
            "Tensor đầu vào phải có ${contract.inputTensorElements} phần tử"
        }
        channelStft(left, realPlane = 0, imagPlane = 1, destination)
        channelStft(right, realPlane = 2, imagPlane = 3, destination)
    }

    fun applyComplexMask(
        inputSpec: FloatArray,
        mask: FloatArray,
        destination: FloatArray,
    ) {
        require(inputSpec.size == contract.inputTensorElements)
        require(mask.size == contract.inputTensorElements)
        require(destination.size == contract.inputTensorElements)
        val planeSize = bins * timeFrames
        for (channel in 0 until 2) {
            val reOffset = (channel * 2) * planeSize
            val imOffset = (channel * 2 + 1) * planeSize
            for (bin in 0 until bins) {
                val binStart = bin * timeFrames
                if (contract.zeroDcBin && bin == 0) {
                    Arrays.fill(destination, reOffset + binStart, reOffset + binStart + timeFrames, 0f)
                    Arrays.fill(destination, imOffset + binStart, imOffset + binStart + timeFrames, 0f)
                    continue
                }
                for (frame in 0 until timeFrames) {
                    val idx = binStart + frame
                    val inRe = inputSpec[reOffset + idx]
                    val inIm = inputSpec[imOffset + idx]
                    val mRe = mask[reOffset + idx]
                    val mIm = mask[imOffset + idx]
                    val outRe = inRe * mRe - inIm * mIm
                    val outIm = inRe * mIm + inIm * mRe
                    destination[reOffset + idx] = if (outRe.isFinite()) outRe else 0f
                    destination[imOffset + idx] = if (outIm.isFinite()) outIm else 0f
                }
            }
        }
    }

    fun inverseStem(
        source: FloatArray,
        stemIndex: Int,
        left: FloatArray,
        right: FloatArray,
    ) {
        require(stemIndex in 0 until contract.outputStemCount)
        require(left.size == chunkFrames && right.size == chunkFrames)
        val basePlane = stemIndex * 4
        channelIstft(source, realPlane = basePlane, imagPlane = basePlane + 1, left)
        channelIstft(source, realPlane = basePlane + 2, imagPlane = basePlane + 3, right)
    }

    private fun channelStft(
        samples: FloatArray,
        realPlane: Int,
        imagPlane: Int,
        destination: FloatArray,
    ) {
        samples.copyInto(paddedChannel, destinationOffset = 0, startIndex = 0, endIndex = chunkFrames)
        if (paddedFrames > chunkFrames) {
            Arrays.fill(paddedChannel, chunkFrames, paddedFrames, 0f)
        }
        val planeSize = bins * timeFrames
        val reBase = realPlane * planeSize
        val imBase = imagPlane * planeSize

        for (frame in 0 until timeFrames) {
            val sourceStart = frame * hop - halfN
            for (i in 0 until n) {
                fftReal[i] = reflectedSample(paddedChannel, sourceStart + i) * window[i]
                fftImag[i] = 0f
            }
            fft.forward(fftReal, fftImag)
            for (bin in 0 until bins) {
                val outIndex = bin * timeFrames + frame
                destination[reBase + outIndex] = fftReal[bin] * invNormScale
                destination[imBase + outIndex] = fftImag[bin] * invNormScale
            }
        }
    }

    private fun channelIstft(
        source: FloatArray,
        realPlane: Int,
        imagPlane: Int,
        destination: FloatArray,
    ) {
        Arrays.fill(overlapAdd, 0f)
        val planeSize = bins * timeFrames
        val reBase = realPlane * planeSize
        val imBase = imagPlane * planeSize

        for (frame in 0 until timeFrames) {
            Arrays.fill(fftReal, 0f)
            Arrays.fill(fftImag, 0f)
            for (bin in 0 until bins) {
                if (contract.zeroDcBin && bin == 0) continue
                val inIndex = bin * timeFrames + frame
                val re = source[reBase + inIndex]
                val im = source[imBase + inIndex]
                fftReal[bin] = if (re.isFinite()) re * normScale else 0f
                fftImag[bin] = if (im.isFinite()) im * normScale else 0f
            }
            fftImag[0] = 0f
            fftImag[halfN] = 0f
            for (bin in 1 until halfN) {
                fftReal[n - bin] = fftReal[bin]
                fftImag[n - bin] = -fftImag[bin]
            }
            fft.inverse(fftReal, fftImag)
            val start = frame * hop
            for (i in 0 until n) {
                overlapAdd[start + i] += fftReal[i] * window[i]
            }
        }

        for (i in 0 until chunkFrames) {
            val sourceIndex = halfN + i
            val value = overlapAdd[sourceIndex] / (envelope[sourceIndex] + 1e-8f)
            destination[i] = if (value.isFinite()) value else 0f
        }
    }

    private fun reflectedSample(samples: FloatArray, requestedIndex: Int): Float {
        var index = requestedIndex
        val last = samples.lastIndex
        require(last > 0)
        while (index < 0 || index > last) {
            index = if (index < 0) -index else 2 * last - index
        }
        return samples[index]
    }
}
