package com.aistudio.mediatool.core.ml

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SpectrogramOnnxDspTest {
    @Test
    fun complexMaskInPlaceMatchesSeparateDestination() {
        val contract = SpectrogramOnnxContract(
            nFft = 8, hopLength = 2, frequencyBins = 5, timeFrames = 5,
            chunkFrames = 8, windowType = SpectrogramWindowType.PERIODIC_HANN,
            normalized = false, zeroDcBin = true,
            outputType = SpectrogramOutputType.COMPLEX_VOCAL_MASK, outputStemCount = 1,
        )
        val dsp = SpectrogramOnnxDsp(contract)
        val input = FloatArray(contract.inputTensorElements) { (it % 11 - 5) / 8f }
        val mask = FloatArray(input.size) { (it % 7 - 3) / 4f }
        val separate = FloatArray(input.size)
        dsp.applyComplexMask(input, mask, separate)
        val inplace = input.copyOf()
        dsp.applyComplexMask(inplace, mask, inplace)
        org.junit.Assert.assertArrayEquals(separate, inplace, 0f)
    }

    @Test
    fun periodicHannUnnormalizedRoundTripPreservesSignal() {
        val contract = SpectrogramOnnxContract(
            nFft = 16,
            hopLength = 4,
            frequencyBins = 9,
            timeFrames = 17,
            chunkFrames = 64,
            rightPadFrames = 0,
            windowType = SpectrogramWindowType.PERIODIC_HANN,
            normalized = false,
            zeroDcBin = false,
            outputType = SpectrogramOutputType.COMPLEX_VOCAL_MASK,
            outputStemCount = 1,
        )
        val left = FloatArray(contract.chunkFrames) { i ->
            (0.4 * sin(2.0 * PI * i / 16.0) + 0.15 * cos(2.0 * PI * 3.0 * i / 16.0)).toFloat()
        }
        val right = FloatArray(contract.chunkFrames) { i ->
            (0.3 * cos(2.0 * PI * 2.0 * i / 16.0) - 0.1 * sin(2.0 * PI * 5.0 * i / 16.0)).toFloat()
        }
        val spec = FloatArray(contract.inputTensorElements)
        val restoredLeft = FloatArray(contract.chunkFrames)
        val restoredRight = FloatArray(contract.chunkFrames)

        val dsp = SpectrogramOnnxDsp(contract)
        dsp.forward(left, right, spec)
        dsp.inverseStem(spec, stemIndex = 0, left = restoredLeft, right = restoredRight)

        assertMaxErrorBelow(restoredLeft, left, 3e-4f)
        assertMaxErrorBelow(restoredRight, right, 3e-4f)
    }

    @Test
    fun rectangularNormalizedWithRightPaddingRoundTripPreservesSignal() {
        val contract = SpectrogramOnnxContract(
            nFft = 16,
            hopLength = 4,
            frequencyBins = 9,
            timeFrames = 18,
            chunkFrames = 63,
            rightPadFrames = 5,
            windowType = SpectrogramWindowType.RECTANGULAR,
            normalized = true,
            zeroDcBin = false,
            outputType = SpectrogramOutputType.DIRECT_STEMS,
            outputStemCount = 1,
        )
        val left = FloatArray(contract.chunkFrames) { i ->
            (0.35 * sin(2.0 * PI * i / 12.0) + 0.05).toFloat()
        }
        val right = FloatArray(contract.chunkFrames) { i ->
            (0.25 * cos(2.0 * PI * i / 10.0) - 0.05).toFloat()
        }
        val spec = FloatArray(contract.inputTensorElements)
        val restoredLeft = FloatArray(contract.chunkFrames)
        val restoredRight = FloatArray(contract.chunkFrames)

        val dsp = SpectrogramOnnxDsp(contract)
        dsp.forward(left, right, spec)
        dsp.inverseStem(spec, stemIndex = 0, left = restoredLeft, right = restoredRight)

        assertMaxErrorBelow(restoredLeft, left, 3e-4f)
        assertMaxErrorBelow(restoredRight, right, 3e-4f)
    }

    @Test
    fun complexMaskZeroesDcWhenConfigured() {
        val contract = SpectrogramOnnxContract(
            nFft = 16,
            hopLength = 4,
            frequencyBins = 9,
            timeFrames = 5,
            chunkFrames = 16,
            rightPadFrames = 0,
            windowType = SpectrogramWindowType.PERIODIC_HANN,
            normalized = false,
            zeroDcBin = true,
            outputType = SpectrogramOutputType.COMPLEX_VOCAL_MASK,
            outputStemCount = 1,
        )
        val input = FloatArray(contract.inputTensorElements) { 2f }
        val mask = FloatArray(contract.inputTensorElements)
        val planeSize = contract.frequencyBins * contract.timeFrames
        // Identity mask (1 + 0i) for left and right channels
        for (i in 0 until planeSize) {
            mask[i] = 1f
            mask[2 * planeSize + i] = 1f
        }
        val out = FloatArray(contract.inputTensorElements)
        SpectrogramOnnxDsp(contract).applyComplexMask(input, mask, out)

        // DC bin (bin 0) should be zeroed on all 4 planes
        for (plane in 0 until 4) {
            for (frame in 0 until contract.timeFrames) {
                assertEquals(0f, out[plane * planeSize + frame], 0f)
            }
        }
        // Non-DC bins should equal input (2 + 2i) * (1 + 0i) = (2 + 2i)
        assertEquals(2f, out[contract.timeFrames], 1e-6f)
        assertEquals(2f, out[planeSize + contract.timeFrames], 1e-6f)
    }

    private fun assertMaxErrorBelow(actual: FloatArray, expected: FloatArray, threshold: Float) {
        val maxError = actual.indices.maxOf { index -> abs(actual[index] - expected[index]) }
        assertTrue("max error $maxError exceeds $threshold", maxError <= threshold)
    }
}
