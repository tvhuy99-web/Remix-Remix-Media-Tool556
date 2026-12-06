package com.aistudio.mediatool.core.ml

object StemModelRegistry {
    const val UVR_MDX_VOC_FT_LITERT_ID = "uvr-mdx-voc-ft-litert-fp16-v1"
    const val MEL_BAND_ROFORMER_INT8_ID = "melband-roformer-kim-int8-v1"
    const val DEMUCS_2_STEM_LITE_ID = "demucs-ht-2stems-lite-v1"
    const val DEMUCS_4_STEM_ID = "demucs-ht-4stems-legacy-v1"
    const val SCNET_SMALL_4_STEM_ID = "scnet-small-4stems-v1"

    private const val MIB = 1024L * 1024L
    private const val GIB = 1024L * MIB

    private val demucsModelSpec = ModelSpec(
        url = "https://huggingface.co/jackjiangxinfa/demucs-onnx/resolve/49fcb820b3fa39937e955dda5cef1ad35dec1f7c/model.onnx?download=true",
        fileName = "demucs-4stems-49fcb820b3fa39937e955dda5cef1ad35dec1f7c.onnx",
        familyPrefix = "demucs-4stems-",
        expectedBytes = 304_330_587L,
        sha256 = "0cf9f378b3a736efacafe09b8c07aafbb3109568c274ffb7b963b540aa1978d2",
    )

    private val uvrMdxVocFtContract = MdxSpectrogramContract(
        nFft = 6_144,
        hopLength = 1_024,
        frequencyBins = 3_072,
        timeFrames = 256,
        overlapRatio = 0.15f,
        compensation = 1.035f,
    )

    private val melBandRoFormerInt8Contract = SpectrogramOnnxContract(
        nFft = 2_048,
        hopLength = 441,
        frequencyBins = 1_025,
        timeFrames = 801,
        chunkFrames = 352_800,
        rightPadFrames = 0,
        windowType = SpectrogramWindowType.PERIODIC_HANN,
        normalized = false,
        zeroDcBin = true,
        outputType = SpectrogramOutputType.COMPLEX_VOCAL_MASK,
        outputStemCount = 1,
    )

    private val scnetSmallContract = SpectrogramOnnxContract(
        nFft = 4_096,
        hopLength = 1_024,
        frequencyBins = 2_049,
        timeFrames = 476,
        chunkFrames = 485_100,
        rightPadFrames = 1_300,
        windowType = SpectrogramWindowType.RECTANGULAR,
        normalized = true,
        zeroDcBin = false,
        outputType = SpectrogramOutputType.DIRECT_STEMS,
        outputStemCount = 4,
    )

    val uvrMdxVocFtLiteRt = StemModelDescriptor(
        id = UVR_MDX_VOC_FT_LITERT_ID,
        displayName = "UVR MDX-Net Voc FT",
        description = "2 stem",
        mode = StemMode.TWO_STEM,
        modelSpec = ModelSpec(
            url = "https://huggingface.co/gyoom-sa/UVR-MDX-LiteRT/resolve/2ea6124ae9a9e83e2c2bc432eb84533d76310a66/UVR-MDX-NET-Voc_FT.fp16acc.tflite?download=true",
            fileName = "UVR-MDX-NET-Voc_FT-2ea6124-fp16acc.tflite",
            familyPrefix = "UVR-MDX-NET-Voc_FT-",
            expectedBytes = 66_848_828L,
            sha256 = "5ef47e3b3bafa14357532c0a3f6c5f18444d94b6efe3fd62b3d13f80051f1e58",
        ),
        sampleRate = 44_100,
        channels = 2,
        chunking = ChunkingSpec(
            frames = uvrMdxVocFtContract.chunkFrames,
            overlapFrames = uvrMdxVocFtContract.overlapFrames,
            edgeFadeFrames = uvrMdxVocFtContract.trimFrames,
            overlapProfile = OverlapProfile.REFERENCE_LINEAR_WINDOW,
        ),
        normalization = AudioNormalization.NONE,
        tensor = TensorContract(
            inputName = "serving_default_args_0:0",
            outputName = "PartitionedCall:0",
            inputLayout = TensorAudioLayout.BATCH_CHANNEL_FRAME,
            outputLayout = TensorSourceLayout.BATCH_SOURCE_CHANNEL_FRAME,
            sourceCount = 2,
        ),
        sources = StemSourceMap(
            vocals = SourceMix(listOf(0)),
            music = SourceMix(listOf(1)),
        ),
        allowedAccelerators = setOf(OnnxAcceleration.CPU),
        deviceRequirements = DeviceRequirements(
            minimumTotalRamBytes = 4L * GIB,
            minimumAvailableRamBytes = 3L * GIB / 2L,
            userFacingSummary = "Cần 1,5 GB RAM trống.",
        ),
        licenseName = "MIT",
        projectUrl = "https://huggingface.co/gyoom-sa/UVR-MDX-LiteRT",
        backend = StemInferenceBackend.MDX_LITERT,
        mdx = uvrMdxVocFtContract,
    )

    val melBandRoFormerInt8 = StemModelDescriptor(
        id = MEL_BAND_ROFORMER_INT8_ID,
        displayName = "Mel-Band RoFormer",
        description = "2 stem",
        mode = StemMode.TWO_STEM,
        modelSpec = ModelSpec(
            url = "https://huggingface.co/redbaty/ytm-vocal-separator/resolve/d9d3f27d58c4f9c0286a07ed541b18ceaa91f107/sep-all-int8.onnx?download=true",
            fileName = "melband-roformer-kim-d9d3f27-int8.onnx",
            familyPrefix = "melband-roformer-kim-",
            expectedBytes = 235_623_148L,
            sha256 = "e9570dac2ae14382c99357a547a6739777a029ad7f2b5f6e6bc22e9b0e7b2580",
        ),
        sampleRate = 44_100,
        channels = 2,
        chunking = ChunkingSpec(
            frames = melBandRoFormerInt8Contract.chunkFrames,
            overlapFrames = 176_400,
            edgeFadeFrames = 35_280,
            overlapProfile = OverlapProfile.REFERENCE_LINEAR_WINDOW,
        ),
        normalization = AudioNormalization.NONE,
        tensor = TensorContract(
            inputName = "spec",
            outputName = "mask",
            inputLayout = TensorAudioLayout.BATCH_CHANNEL_FRAME,
            outputLayout = TensorSourceLayout.BATCH_SOURCE_CHANNEL_FRAME,
            sourceCount = 2,
        ),
        sources = StemSourceMap(
            vocals = SourceMix(listOf(0)),
            music = SourceMix(listOf(1)),
        ),
        allowedAccelerators = setOf(OnnxAcceleration.CPU),
        deviceRequirements = DeviceRequirements(
            minimumTotalRamBytes = 6L * GIB,
            minimumAvailableRamBytes = 3L * GIB / 2L,
            userFacingSummary = "Cần thiết bị 6 GB RAM và khoảng 1,5 GB RAM trống.",
        ),
        licenseName = "MIT",
        projectUrl = "https://huggingface.co/redbaty/ytm-vocal-separator",
        backend = StemInferenceBackend.SPECTROGRAM_ONNX,
        spectrogramOnnx = melBandRoFormerInt8Contract,
    )

    val demucsTwoStemLite = StemModelDescriptor(
        id = DEMUCS_2_STEM_LITE_ID,
        displayName = "Demucs",
        description = "2 stem",
        mode = StemMode.TWO_STEM,
        modelSpec = demucsModelSpec,
        sampleRate = 44_100,
        channels = 2,
        chunking = ChunkingSpec(
            frames = 343_980,
            overlapFrames = 85_995,
            edgeFadeFrames = 85_995,
            overlapProfile = OverlapProfile.COMPLEMENTARY_SINE,
        ),
        normalization = AudioNormalization.GLOBAL_MONO_MEAN_STD,
        tensor = TensorContract(
            inputName = "input",
            outputName = "output",
            inputLayout = TensorAudioLayout.BATCH_CHANNEL_FRAME,
            outputLayout = TensorSourceLayout.BATCH_SOURCE_CHANNEL_FRAME,
            sourceCount = 4,
        ),
        sources = StemSourceMap(
            vocals = SourceMix(listOf(3)),
            music = SourceMix(listOf(0, 1, 2)),
        ),
        allowedAccelerators = setOf(OnnxAcceleration.CPU),
        deviceRequirements = DeviceRequirements(
            minimumTotalRamBytes = 8L * GIB,
            minimumAvailableRamBytes = 5L * GIB / 2L,
            userFacingSummary = "Cần thiết bị 8 GB RAM và khoảng 2,5 GB RAM trống.",
        ),
        licenseName = "Apache-2.0",
        projectUrl = "https://huggingface.co/jackjiangxinfa/demucs-onnx",
    )

    val demucsFourStem = StemModelDescriptor(
        id = DEMUCS_4_STEM_ID,
        displayName = "Demucs",
        description = "4 stem",
        mode = StemMode.FOUR_STEM,
        modelSpec = demucsModelSpec,
        sampleRate = 44_100,
        channels = 2,
        chunking = ChunkingSpec(
            frames = 343_980,
            overlapFrames = 85_995,
            edgeFadeFrames = 85_995,
            overlapProfile = OverlapProfile.COMPLEMENTARY_SINE,
        ),
        normalization = AudioNormalization.GLOBAL_MONO_MEAN_STD,
        tensor = TensorContract(
            inputName = "input",
            outputName = "output",
            inputLayout = TensorAudioLayout.BATCH_CHANNEL_FRAME,
            outputLayout = TensorSourceLayout.BATCH_SOURCE_CHANNEL_FRAME,
            sourceCount = 4,
        ),
        sources = StemSourceMap(
            vocals = SourceMix(listOf(3)),
            music = SourceMix(listOf(0, 1, 2)),
            drums = SourceMix(listOf(0)),
            bass = SourceMix(listOf(1)),
            other = SourceMix(listOf(2)),
        ),
        allowedAccelerators = setOf(OnnxAcceleration.CPU),
        deviceRequirements = DeviceRequirements(
            minimumTotalRamBytes = 8L * GIB,
            minimumAvailableRamBytes = 5L * GIB / 2L,
            userFacingSummary = "Cần thiết bị 8 GB RAM và khoảng 2,5 GB RAM trống.",
        ),
        licenseName = "Apache-2.0",
        projectUrl = "https://huggingface.co/jackjiangxinfa/demucs-onnx",
    )

    val scnetSmallFourStem = StemModelDescriptor(
        id = SCNET_SMALL_4_STEM_ID,
        displayName = "SCNet Small",
        description = "4 stem",
        mode = StemMode.FOUR_STEM,
        modelSpec = ModelSpec(
            url = "https://huggingface.co/Healthykid/scnet-small-onnx/resolve/8b5c0b04596657ea37474640c688c87b47ab1af7/scnet_small_T476_f16w.onnx?download=true",
            fileName = "scnet-small-8b5c0b0-T476-f16w.onnx",
            familyPrefix = "scnet-small-",
            expectedBytes = 22_970_286L,
            sha256 = "26027c926d6f7043875dd0c0d41bf0220857121680a9b4c1c3a09fe7f6b17113",
        ),
        sampleRate = 44_100,
        channels = 2,
        chunking = ChunkingSpec(
            frames = scnetSmallContract.chunkFrames,
            overlapFrames = 121_275,
            edgeFadeFrames = 48_510,
            overlapProfile = OverlapProfile.REFERENCE_LINEAR_WINDOW,
        ),
        normalization = AudioNormalization.NONE,
        tensor = TensorContract(
            inputName = "spec",
            outputName = "out",
            inputLayout = TensorAudioLayout.BATCH_CHANNEL_FRAME,
            outputLayout = TensorSourceLayout.BATCH_SOURCE_CHANNEL_FRAME,
            sourceCount = 4,
        ),
        sources = StemSourceMap(
            vocals = SourceMix(listOf(3)),
            music = SourceMix(listOf(0, 1, 2)),
            drums = SourceMix(listOf(0)),
            bass = SourceMix(listOf(1)),
            other = SourceMix(listOf(2)),
        ),
        allowedAccelerators = setOf(OnnxAcceleration.CPU),
        deviceRequirements = DeviceRequirements(
            minimumTotalRamBytes = 4L * GIB,
            // Preserve the previous runtime preflight floor until measured SCNet peak RSS supports lowering it.
            minimumAvailableRamBytes = 1_600L * MIB,
            userFacingSummary = "Cần thiết bị 4 GB RAM và khoảng 1.600 MiB RAM trống.",
        ),
        licenseName = "MIT",
        projectUrl = "https://huggingface.co/Healthykid/scnet-small-onnx",
        backend = StemInferenceBackend.SPECTROGRAM_ONNX,
        spectrogramOnnx = scnetSmallContract,
    )

    val all: List<StemModelDescriptor> = listOf(
        uvrMdxVocFtLiteRt,
        melBandRoFormerInt8,
        demucsTwoStemLite,
        demucsFourStem,
        scnetSmallFourStem,
    )

    fun modelsFor(mode: StemMode): List<StemModelDescriptor> = all.filter { it.mode == mode }

    fun find(id: String?): StemModelDescriptor? = all.firstOrNull { it.id == id }

    fun findByFileName(fileName: String): StemModelDescriptor? =
        all.firstOrNull { it.modelSpec.fileName == fileName }

    fun resolve(mode: StemMode, preferredId: String?): StemModelDescriptor =
        find(preferredId)?.takeIf { it.mode == mode }
            ?: modelsFor(mode).firstOrNull()
            ?: error("Không có model ${mode.stemCount} stem")
}
