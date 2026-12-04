package com.aistudio.mediatool.core.ml

import android.content.Context
import android.net.Uri
import java.io.File
import kotlinx.coroutines.flow.Flow

/** Keeps the stable ONNX waveform path isolated from the experimental MDX LiteRT path. */
class StemEngineRouter(
    context: Context,
    modelFile: File,
    model: StemModelDescriptor,
    taskId: String,
) {
    private val onnxDelegate: AudioSeparator?
    private val mdxDelegate: MdxAudioSeparator?
    private val spectrogramOnnxDelegate: SpectrogramOnnxSeparator?

    init {
        when (model.backend) {
            StemInferenceBackend.WAVEFORM_ONNX -> {
                onnxDelegate = AudioSeparator(context, modelFile, model, taskId)
                mdxDelegate = null
                spectrogramOnnxDelegate = null
            }

            StemInferenceBackend.MDX_LITERT -> {
                onnxDelegate = null
                mdxDelegate = MdxAudioSeparator(context, modelFile, model, taskId)
                spectrogramOnnxDelegate = null
            }

            StemInferenceBackend.SPECTROGRAM_ONNX -> {
                onnxDelegate = null
                mdxDelegate = null
                spectrogramOnnxDelegate = SpectrogramOnnxSeparator(context, modelFile, model, taskId)
            }
        }
    }

    fun cancel() {
        onnxDelegate?.cancel()
        mdxDelegate?.cancel()
        spectrogramOnnxDelegate?.cancel()
    }

    suspend fun separate(inputUri: Uri): Flow<SeparationState> =
        onnxDelegate?.separate(inputUri)
            ?: mdxDelegate?.separate(inputUri)
            ?: checkNotNull(spectrogramOnnxDelegate).separate(inputUri)
}
