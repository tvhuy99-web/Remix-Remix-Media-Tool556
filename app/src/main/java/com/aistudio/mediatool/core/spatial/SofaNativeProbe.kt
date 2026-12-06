package com.aistudio.mediatool.core.spatial

import android.content.Context
import com.aistudio.mediatool.core.MediaResourceManager
import java.io.File
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** Version must be incremented whenever the admission policy or packaged SDK changes. */
internal object SofaNativeProbe {
    const val VERSION = 2 // adds isolated degree-3 binaural decoder probes
    val rates = listOf(44_100, 48_000, 96_000)
    private val loaded by lazy { System.loadLibrary("mediatool_spatial"); true }

    fun checkRate(file: File?, rate: Int, ambisonics: Boolean): String? {
        check(loaded)
        require(rate in rates)
        return MediaResourceManager.createNativeSession {
            nativeValidate(file?.absolutePath, rate, ambisonics)
        }
    }

    suspend fun validate(context: Context, file: File) {
        SofaFileChecks.requireContainer(file)
        val lease = MediaResourceManager.acquireOffline(context, "sofa_validation")
        try {
            val memory = MediaResourceManager.memory(context)
            // Conservative admission estimate, not a bound on SDK/HDF5 decompression.
            val margin = maxOf(192L * 1024 * 1024, file.length() * 8)
            require(MediaResourceManager.canOverlapNative(context) &&
                memory.availableBytes - memory.thresholdBytes > margin) {
                "Không đủ RAM trống để kiểm tra HRTF ở chất lượng đầy đủ. Hãy đóng tác vụ nặng rồi thử lại."
            }
            for (rate in rates) {
                currentCoroutineContext().ensureActive()
                val error = checkRate(file, rate, ambisonics = rate == 48_000)
                require(error == null) {
                    "Steam Audio không chấp nhận HRTF ở ${rate / 1000.0} kHz: $error. Cần SOFA SimpleFreeFieldHRIR tương thích."
                }
            }
            currentCoroutineContext().ensureActive()
        } finally { lease.close() }
    }

    private external fun nativeValidate(path: String?, rate: Int, ambisonics: Boolean): String?
}
