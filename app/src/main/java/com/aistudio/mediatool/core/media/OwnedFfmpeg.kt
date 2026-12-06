package com.aistudio.mediatool.core.media

import com.arthenica.ffmpegkit.FFmpegKit
import com.arthenica.ffmpegkit.FFmpegSession
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/**
 * For owned regular-file decode/encode sessions. Cancelling the coroutine requests
 * native cancellation, but the workspace and shared offline lease remain owned
 * until FFmpeg's completion callback. No FIFO input/output or global cancel.
 */
internal object OwnedFfmpeg {
    suspend fun execute(command: String, activeId: AtomicLong = AtomicLong(-1L)): FFmpegSession {
        currentCoroutineContext().ensureActive()
        check(activeId.get() == -1L) { "FFmpeg session already active" }
        val done = CompletableDeferred<FFmpegSession>()
        val session = FFmpegKit.executeAsync(command, { completed ->
            done.complete(completed)
        }, null, null)
        val id = session.sessionId
        activeId.set(id)
        try {
            return awaitOwnedCompletion(done) { FFmpegKit.cancel(id) }
        } finally {
            activeId.compareAndSet(id, -1L)
        }
    }
}
