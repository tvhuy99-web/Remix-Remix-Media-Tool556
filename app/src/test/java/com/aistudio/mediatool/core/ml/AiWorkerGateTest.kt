package com.aistudio.mediatool.core.ml

import org.junit.Assert.*
import org.junit.Test

class AiWorkerGateTest {
    @Test fun cancelledWorkerRetainsLeaseUntilCompletion() {
        val gate = AiWorkerGate()
        val first = checkNotNull(gate.tryAcquire("stem", "first"))
        assertNull(gate.tryAcquire("stem", "second"))
        assertNull(gate.tryAcquire("voice", "third"))
        assertTrue(gate.ownsType("stem"))
        assertTrue(gate.release(first))
        val second = checkNotNull(gate.tryAcquire("voice", "second"))
        assertFalse(gate.release(first))
        assertTrue(gate.ownsType("voice"))
        assertTrue(gate.release(second))
    }
}
