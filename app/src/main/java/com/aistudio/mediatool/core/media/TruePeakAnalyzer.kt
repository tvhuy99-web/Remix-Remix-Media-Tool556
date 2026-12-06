package com.aistudio.mediatool.core.media

import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.ReturnCode
import kotlinx.coroutines.suspendCancellableCoroutine
import java.io.File
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

internal object TruePeakAnalyzer {
    suspend fun measure(file: File): Double = suspendCancellableCoroutine { continuation ->
        val id = AtomicLong(-1)
        continuation.invokeOnCancellation {
            val sessionId = id.get()
            if (sessionId >= 0) FFmpegKit.cancel(sessionId)
        }
        val command = "-hide_banner -nostats -i ${MixRenderPlan.quoted(file.absolutePath)} " +
            "-map 0:a:0 -vn -sn -dn -af \"loudnorm=I=-16:LRA=11:TP=-1:print_format=json\" -f null -"
        try {
            val session = FFmpegKit.executeAsync(command) { completed ->
                if (continuation.isActive) {
                    val peak = if (ReturnCode.isSuccess(completed.returnCode))
                        TruePeakLimiter.parseMeasuredPeak(completed.allLogsAsString.orEmpty()) else null
                    if (peak != null) continuation.resume(peak)
                    else continuation.resumeWithException(IllegalStateException("Không đo được true peak của tệp đầu ra"))
                }
            }
            id.set(session.sessionId)
            if (!continuation.isActive) FFmpegKit.cancel(session.sessionId)
        } catch (error: Exception) {
            if (continuation.isActive) continuation.resumeWithException(error)
        }
    }
}
