package com.aistudio.mediatool.core.spatial.environment

import android.content.Context
import com.aistudio.mediatool.core.MediaResourceManager
import kotlin.math.ceil

/** Conservative admission guard, not an SDK memory measurement or quality selector. */
internal object EnvironmentQualityAdmission {
    fun estimatedHeadroomBytes(tier: EnvironmentQualityTier, sources: Int, durationSec: Float = maxOf(tier.durationSec, 2.5f)): Long {
        require(sources in 1..8 && durationSec.isFinite() && durationSec >= tier.durationSec)
        // Estimate the candidate capacity, not just active channels.
        // The old engine remains allocated until the native transaction commits.
        val raw = sources * tier.reflectionCapacityChannels * ceil(durationSec * 48000.0).toLong() * 4L
        return 128L * 1024 * 1024 + 4 * raw
    }

    fun requireSwitchMemory(context: Context, tier: EnvironmentQualityTier, sources: Int, durationSec: Float = maxOf(tier.durationSec, 2.5f)) {
        val info = MediaResourceManager.memory(context)
        check(MediaResourceManager.canOverlapNative(context) &&
            info.availableBytes - info.thresholdBytes > estimatedHeadroomBytes(tier, sources, durationSec)) {
            "Không đủ bộ nhớ cho IR ${durationSec} giây ở chất lượng đã chọn. Không tự rút ngắn đáp ứng phòng."
        }
    }
}
