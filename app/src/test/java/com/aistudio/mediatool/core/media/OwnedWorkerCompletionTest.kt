package com.aistudio.mediatool.core.media

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class OwnedWorkerCompletionTest {
    @Test fun cancellationRetainsOwnershipUntilExternalWorkerStops() = runBlocking {
        val done = CompletableDeferred<Int>()
        val requested = CompletableDeferred<Unit>()
        var released = false
        val job = async(start = CoroutineStart.UNDISPATCHED) {
            try {
                awaitOwnedCompletion(done) { requested.complete(Unit) }
            } finally { released = true }
        }
        try {
            job.cancel()
            withTimeout(5_000) { requested.await() }
            assertFalse(released)
            assertFalse(job.isCompleted)
        } finally {
            done.complete(7)
            withTimeout(5_000) { job.cancelAndJoin() }
        }
        assertTrue(released)
        assertTrue(job.isCancelled)
    }

    @Test fun successfulCompletionDoesNotRequestCancellation() = runBlocking {
        val done = CompletableDeferred(42)
        assertEquals(42, awaitOwnedCompletion(done) { fail("unexpected cancellation") })
    }
}
