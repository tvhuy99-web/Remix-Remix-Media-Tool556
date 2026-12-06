package com.aistudio.mediatool.core.ml

/** Process-wide lease for the two non-spatial AI foreground services.
 * A cancelling worker owns its lease until the Job has COMPLETED, not merely cancelled.
 */
internal class AiWorkerGate {
    data class Lease(val type: String, val taskId: String)
    private var owner: Lease? = null

    @Synchronized fun tryAcquire(type: String, taskId: String): Lease? {
        if (owner != null) return null
        return Lease(type, taskId).also { owner = it }
    }

    @Synchronized fun ownsType(type: String): Boolean = owner?.type == type
    @Synchronized fun isBusy(): Boolean = owner != null

    @Synchronized fun release(lease: Lease): Boolean {
        if (owner != lease) return false
        owner = null
        return true
    }

    companion object {
        val shared = AiWorkerGate()
    }
}
