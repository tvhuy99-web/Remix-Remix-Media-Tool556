package com.aistudio.mediatool.core.spatial.environment

import android.content.Context
import com.aistudio.mediatool.core.MediaResourceManager
import kotlin.math.ceil

/** Conservative admission guard, not an SDK memory measurement or quality selector. */
internal object EnvironmentQualityAdmission {
    fun estimatedHeadroomBytes(tier: EnvironmentQualityTier, sources: Int): Long {
        require(sources in 1..8)
        // Estimate the candidate capacity, not just active channels.
        // The old engine remains allocated until the native transaction commits.
        val raw = sources * tier.reflectionCapacityChannels * ceil(maxOf(tier.durationSec, 2.5f) * 48000.0).toLong() * 4L
        return 128L * 1024 * 1024 + 4 * raw
    }

    fun requireSwitchMemory(context: Context, tier: EnvironmentQualityTier, sources: Int) {
        val info = MediaResourceManager.memory(context)
        check(MediaResourceManager.canOverlapNative(context) &&
            info.availableBytes - info.thresholdBytes > estimatedHeadroomBytes(tier, sources)) {
            "Không đủ bộ nhớ cho chất lượng đã chọn. Hãy giải phóng RAM và thử lại."
        }
    }
}
