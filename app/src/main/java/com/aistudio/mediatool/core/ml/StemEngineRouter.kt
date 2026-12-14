package com.aistudio.mediatool.core.ml

import android.content.Context
import android.media.MediaMetadataRetriever
import com.aistudio.mediatool.core.MediaResourceManager
import com.aistudio.mediatool.core.SpatialStorageBudget
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import android.net.Uri
import java.io.File
import kotlinx.coroutines.flow.Flow

/** Keeps the stable ONNX waveform path isolated from the experimental MDX LiteRT path. */
class StemEngineRouter(
    context: Context,
    private val modelFile: File,
    private val model: StemModelDescriptor,
    taskId: String,
) {
    private val appContext = context.applicationContext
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

    suspend fun separate(inputUri: Uri, spatial: SpatialStemPcm? = null): Flow<SeparationState> {
        val work = flow {
            // Both the service and the spatial screen enter the same admission path,
            // after waiting for other heavy operations to release their workspace.
            val durationMs = MediaMetadataRetriever().let { retriever ->
                try {
                    retriever.setDataSource(appContext, inputUri)
                    retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull()
                } finally { retriever.release() }
            } ?: error("Không đọc được thời lượng tệp nguồn")
            require(durationMs in 1L..10_800_000L) { "Tệp âm thanh không hợp lệ hoặc dài quá 3 giờ" }
            val estimate = StemPreflight.estimate(durationMs, model)
            val info = MediaResourceManager.memory(appContext)
            require(info.totalBytes >= model.deviceRequirements.minimumTotalRamBytes) { "Thiết bị không đủ RAM cho ${model.displayName}" }
            require(!info.lowMemory && info.availableBytes >= maxOf(estimate.recommendedRamBytes,info.thresholdBytes)) {
                "Không đủ RAM trống cho ${model.displayName}. Hãy giải phóng bộ nhớ rồi thử lại."
            }
            SpatialStorageBudget.requireFree(appContext.cacheDir, estimate.recommendedFreeBytes, "tách nhạc AI")
            require(ModelDownloader(appContext).isModelFileValid(modelFile, model.modelSpec)) {
                "Model AI không đúng dung lượng hoặc SHA-256; hãy tải lại model"
            }
            emitAll(onnxDelegate?.separate(inputUri, spatial)
                ?: mdxDelegate?.separate(inputUri, spatial)
                ?: checkNotNull(spectrogramOnnxDelegate).separate(inputUri, spatial))
        }.flowOn(Dispatchers.IO)
        return MediaResourceManager.coordinateOffline(appContext, "stem_${model.id}", work)
    }
}
