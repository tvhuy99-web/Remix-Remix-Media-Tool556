package com.aistudio.mediatool.core.spatial

import android.content.Context
import com.aistudio.mediatool.core.MediaResourceManager
import com.aistudio.mediatool.core.MediaCachePins
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/** Raw handles never escape this worker-owned, synchronous native scope. */
internal object HrtfTrialNative {
    private val loaded by lazy { System.loadLibrary("mediatool_spatial"); true }

    fun renderBatch(file: File?, specs: List<HrtfTrialSpec>, checkCancellation: () -> Unit = {}): List<FloatArray> {
        require(specs.size in 1..HrtfTrialSignals.MAX_BATCH)
        check(loaded)
        checkCancellation()
        val handle = MediaResourceManager.createNativeSession { nativeCreate(file?.absolutePath) }
        check(handle != 0L) { "Không nạp được HRTF đã chọn cho bài nghe thử; không dùng bộ mặc định thay thế." }
        val registration = MediaResourceManager.registerNativeSession()
        try {
            return specs.map { spec ->
                checkCancellation()
                val input = HrtfTrialSignals.generate(spec.stimulus, spec.seed)
                val block = HrtfTrialSignals.BLOCK
                val capacity = ((input.size + block - 1) / block + HrtfTrialSignals.MAX_TAIL_BLOCKS) * block * 2
                val out = FloatArray(capacity)
                val count = nativeRender(handle, input, out, spec.direction.azimuth, spec.direction.elevation)
                check(count in 2..capacity && count % 2 == 0) { "Render HRTF hoặc xả đuôi HRIR thất bại." }
                checkCancellation()
                out.copyOf(count)
            }
        } finally {
            try { nativeDestroy(handle) } finally { registration.close() }
        }
    }

    private external fun nativeCreate(path: String?): Long
    private external fun nativeRender(handle: Long, input: FloatArray, output: FloatArray, azimuth: Float, elevation: Float): Int
    private external fun nativeDestroy(handle: Long)
}

/** Standalone dry localization renderer. Null candidate means Steam Audio Default,
 * not the OpenAL default HRTF used by other modes. No production settings change.
 */
internal class HrtfTrialEngine(context: Context) {
    private val app = context.applicationContext
    private val library = HrtfLibrary(app)

    data class Clip(val spec: HrtfTrialSpec, val stereo: FloatArray)

    suspend fun prepare(candidateId: String?, specs: List<HrtfTrialSpec>): List<Clip> =
        withContext(Dispatchers.IO) {
            require(specs.size in 1..HrtfTrialSignals.MAX_BATCH)
            val raw = renderRaw(candidateId, specs)
            specs.zip(HrtfTrialSignals.matchLevels(raw)).map { (spec, data) -> Clip(spec, data) }
        }

    /** The pair uses identical mono source, seed and direction, with common RMS
     * target. Only one HRTF is loaded at a time; the raw clips are not persisted.
     */
    suspend fun preparePair(candidateA: String?, candidateB: String?, spec: HrtfTrialSpec): Pair<Clip, Clip> =
        withContext(Dispatchers.IO) {
            require(candidateA != candidateB)
            val a = renderRaw(candidateA, listOf(spec)).single()
            val b = renderRaw(candidateB, listOf(spec)).single()
            val matched = HrtfTrialSignals.matchLevels(listOf(a, b))
            // Equal playback duration prevents trailing padding length from revealing
            // which candidate was chosen; preserve all actual HRIR samples.
            val length = maxOf(matched[0].size, matched[1].size)
            Clip(spec, matched[0].copyOf(length)) to Clip(spec, matched[1].copyOf(length))
        }

    /**
     * Render the same direction/seed for every candidate, then match the whole
     * group to a common level and duration. Only one native HRTF is live at once.
     * Keep at most nine bounded clips; nothing is written to disk.
     */
    suspend fun prepareGroup(candidateIds: List<String?>, spec: HrtfTrialSpec): List<Clip> =
        withContext(Dispatchers.IO) {
            require(candidateIds.size in 2..9 && candidateIds.distinct().size == candidateIds.size)
            val raw = candidateIds.map { renderRaw(it, listOf(spec)).single() }
            val matched = HrtfTrialSignals.matchLevels(raw)
            val length = matched.maxOf { it.size }
            matched.map { Clip(spec, if (it.size == length) it else it.copyOf(length)) }
        }

    private suspend fun renderRaw(candidateId: String?, specs: List<HrtfTrialSpec>): List<FloatArray> {
        // Verify before taking the offline lease: revalidation can itself acquire it.
        val file = candidateId?.let { File(library.verifyForUse(it).path) }
        file?.let(MediaCachePins::pin)
        try {
            HrtfSelection.requireUsable(file?.absolutePath)
            val lease = MediaResourceManager.acquireOffline(app, "hrtf_trial_render")
            try {
            val info = MediaResourceManager.memory(app)
            val margin = maxOf(128L * 1024 * 1024, (file?.length() ?: 0L) * 8) +
                specs.size * 3L * 1024 * 1024
            require(MediaResourceManager.canOverlapNative(app) && info.availableBytes - info.thresholdBytes > margin) {
                "Không đủ RAM để chuẩn bị âm thử HRTF. Không giảm chất lượng hoặc đổi HRTF."
            }
            val coroutine = currentCoroutineContext()
            return HrtfTrialNative.renderBatch(file, specs) { coroutine.ensureActive() }
            } finally { lease.close() }
        } finally { file?.let(MediaCachePins::unpin) }
    }
}
