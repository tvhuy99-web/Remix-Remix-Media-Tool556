package com.aistudio.mediatool.core.media

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

/**
 * Cancellation is not completion of an external worker. Even on cancellation,
 * don't allow its owner to remove files or release its exclusive resource lease
 * until the worker's terminal signal. A broken native worker that never signals
 * deliberately retains its lease (the process must be restarted in that case).
 */
internal suspend fun <T> awaitOwnedCompletion(done: Deferred<T>, requestCancel: () -> Unit): T {
    try {
        return done.await()
    } catch (cancelled: CancellationException) {
        if (!done.isCompleted) {
            runCatching { requestCancel() }
            withContext(NonCancellable) { done.join() }
        }
        throw cancelled
    }
}
