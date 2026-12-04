package com.aistudio.mediatool.core.ml

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Test

class StemModelRegistryTest {
    @Test
    fun twoStemDefaultsToUvrMdx() {
        assertSame(
            StemModelRegistry.uvrMdxVocFtLiteRt,
            StemModelRegistry.resolve(StemMode.TWO_STEM, null),
        )
    }

    @Test
    fun twoStemIncludesUvrMelBandRoFormerAndDemucs() {
        assertEquals(
            listOf(
                StemModelRegistry.UVR_MDX_VOC_FT_LITERT_ID,
                StemModelRegistry.MEL_BAND_ROFORMER_INT8_ID,
                StemModelRegistry.DEMUCS_2_STEM_LITE_ID,
            ),
            StemModelRegistry.modelsFor(StemMode.TWO_STEM).map { it.id },
        )
    }

    @Test
    fun fourStemIncludesDemucsAndScNetSmall() {
        assertEquals(
            listOf(
                StemModelRegistry.DEMUCS_4_STEM_ID,
                StemModelRegistry.SCNET_SMALL_4_STEM_ID,
            ),
            StemModelRegistry.modelsFor(StemMode.FOUR_STEM).map { it.id },
        )
    }

    @Test
    fun uvrMdxContractMatchesPinnedLiteRtGraph() {
        val model = StemModelRegistry.uvrMdxVocFtLiteRt
        val mdx = requireNotNull(model.mdx)
        assertEquals(StemInferenceBackend.MDX_LITERT, model.backend)
        assertEquals(44_100, model.sampleRate)
        assertEquals(6_144, mdx.nFft)
        assertEquals(1_024, mdx.hopLength)
        assertEquals(3_072, mdx.frequencyBins)
        assertEquals(256, mdx.timeFrames)
        assertEquals(261_120, mdx.chunkFrames)
        assertEquals(3_072, mdx.trimFrames)
        assertEquals(254_976, mdx.generatedFrames)
        assertEquals(216_730, mdx.strideFrames)
        assertEquals(38_246, mdx.overlapFrames)
        assertEquals(1.035f, mdx.compensation, 1e-6f)
        assertEquals(3_145_728, mdx.tensorElements)
        assertEquals(66_848_828L, model.modelSpec.expectedBytes)
        assertEquals(
            "5ef47e3b3bafa14357532c0a3f6c5f18444d94b6efe3fd62b3d13f80051f1e58",
            model.modelSpec.sha256,
        )
    }

    @Test
    fun melBandRoFormerInt8ContractMatchesPinnedOnnxGraph() {
        val model = StemModelRegistry.melBandRoFormerInt8
        val spec = requireNotNull(model.spectrogramOnnx)
        assertEquals(StemInferenceBackend.SPECTROGRAM_ONNX, model.backend)
        assertEquals(StemMode.TWO_STEM, model.mode)
        assertEquals(2_048, spec.nFft)
        assertEquals(441, spec.hopLength)
        assertEquals(1_025, spec.frequencyBins)
        assertEquals(801, spec.timeFrames)
        assertEquals(352_800, spec.chunkFrames)
        assertEquals(SpectrogramWindowType.PERIODIC_HANN, spec.windowType)
        assertEquals(SpectrogramOutputType.COMPLEX_VOCAL_MASK, spec.outputType)
        assertEquals(235_623_148L, model.modelSpec.expectedBytes)
        assertEquals(
            "e9570dac2ae14382c99357a547a6739777a029ad7f2b5f6e6bc22e9b0e7b2580",
            model.modelSpec.sha256,
        )
    }

    @Test
    fun scnetSmallContractMatchesPinnedOnnxGraph() {
        val model = StemModelRegistry.scnetSmallFourStem
        val spec = requireNotNull(model.spectrogramOnnx)
        assertEquals(StemInferenceBackend.SPECTROGRAM_ONNX, model.backend)
        assertEquals(StemMode.FOUR_STEM, model.mode)
        assertEquals(4_096, spec.nFft)
        assertEquals(1_024, spec.hopLength)
        assertEquals(2_049, spec.frequencyBins)
        assertEquals(476, spec.timeFrames)
        assertEquals(485_100, spec.chunkFrames)
        assertEquals(1_300, spec.rightPadFrames)
        assertEquals(486_400, spec.paddedFrames)
        assertEquals(SpectrogramWindowType.RECTANGULAR, spec.windowType)
        assertEquals(SpectrogramOutputType.DIRECT_STEMS, spec.outputType)
        assertEquals(4, spec.outputStemCount)
        assertEquals(22_970_286L, model.modelSpec.expectedBytes)
        assertEquals(
            "26027c926d6f7043875dd0c0d41bf0220857121680a9b4c1c3a09fe7f6b17113",
            model.modelSpec.sha256,
        )
    }

    @Test
    fun demucsUsesCpuProviderOnly() {
        val twoStem = StemModelRegistry.demucsTwoStemLite
        val fourStem = StemModelRegistry.demucsFourStem

        assertEquals(StemMode.TWO_STEM, twoStem.mode)
        assertEquals(fourStem.modelSpec, twoStem.modelSpec)
        listOf(twoStem, fourStem).forEach { model ->
            assertEquals(setOf(OnnxAcceleration.CPU), model.allowedAccelerators)
            assertFalse(OnnxAcceleration.XNNPACK in model.allowedAccelerators)
        }
        assertEquals(listOf(3), twoStem.sources.vocals.sourceIndices)
        assertEquals(listOf(0, 1, 2), twoStem.sources.music.sourceIndices)
    }

    @Test
    fun removedStoredChoiceFallsBackToUvr() {
        assertSame(
            StemModelRegistry.uvrMdxVocFtLiteRt,
            StemModelRegistry.resolve(StemMode.TWO_STEM, "melband-roformer-kj-vocals-v1"),
        )
    }
}
