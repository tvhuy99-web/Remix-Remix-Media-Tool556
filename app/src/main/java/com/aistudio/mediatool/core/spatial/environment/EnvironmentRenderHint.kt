package com.aistudio.mediatool.core.spatial.environment

import android.content.Context
import android.os.Build
import android.os.PerformanceHintManager
import android.os.Process
import androidx.annotation.RequiresApi
import java.io.Closeable

/** Owned by the producer only. OS scheduling hint, not a quality knob. */
internal interface EnvironmentRenderHint : Closeable {
    fun report(durationNanos: Long)
    companion object {
        fun open(context: Context, targetNanos: Long, workerIds: IntArray = IntArray(0)): EnvironmentRenderHint? =
            if (Build.VERSION.SDK_INT >= 31) runCatching { Api31.open(context, targetNanos, workerIds) }.getOrNull() else null
    }

    @RequiresApi(31)
    private class Api31(private var session: PerformanceHintManager.Session?) : EnvironmentRenderHint {
        override fun report(durationNanos: Long) {
            val active = session ?: return
            try { active.reportActualWorkDuration(durationNanos.coerceAtLeast(1L)) }
            catch (_: Exception) { close() }
        }

        override fun close() {
            val active = session
            session = null
            if (active != null) runCatching { active.close() }
        }

        companion object {
            fun open(context: Context, targetNanos: Long, workerIds: IntArray): EnvironmentRenderHint? {
                val manager = context.getSystemService(PerformanceHintManager::class.java) ?: return null
                val session = manager.createHintSession(intArrayOf(Process.myTid(), *workerIds), targetNanos) ?: return null
                return Api31(session)
            }
        }
    }
}
