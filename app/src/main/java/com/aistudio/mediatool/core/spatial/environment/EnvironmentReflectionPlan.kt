package com.aistudio.mediatool.core.spatial.environment

import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.sqrt

/**
 * A geometry/material-derived allocation target, not a measured RT60 or an
 * infinite impulse response. Eyring diffuse-field estimate for each SDK band,
 * using room boundary absorption (open surfaces absorb almost all energy).
 * Ignore air loss for a conservative long tail. Internal obstacles are still
 * ray traced; this estimate cannot guarantee decay in every coupled cavity.
 * Target -80 dB energy decay plus one room diagonal of flight time.
 * No user-facing maximum duration and no fallback to a shorter response.
 */
internal data class EnvironmentReflectionPlan(val durationSec: Float, val numBounces: Int) {
    val capacitySec: Float get() = maxOf(2.5f, durationSec)
    // Diagnostic watchdog, not a truncation/fade. Room tail is drained by SDK state.
    val drainWatchdogSec: Int get() = maxOf(30, ceil(durationSec.toDouble()*2+10).toInt())

    companion object {
        fun resolve(config: AcousticEnvironmentConfig, options: EnvironmentSimulationOptions): EnvironmentReflectionPlan {
            val tier = options.qualityTier
            if (!tier.fullConvolution && !options.longRoomIr)
                return EnvironmentReflectionPlan(tier.durationSec, tier.numBounces)
            val d = config.room.sanitized()
            val x = d.widthX.toDouble(); val y = d.lengthY.toDouble(); val z = d.heightZ.toDouble()
            val volume = x*y*z
            val areas = doubleArrayOf(x*y,x*y,x*z,x*z,y*z,y*z)
            val s = config.surfaces
            val mats = listOf(s.floor,s.ceiling,s.frontWall,s.backWall,s.leftWall,s.rightWall).map { it.sanitized() }
            val surface = areas.sum()
            val alpha = (0..2).minOf { band ->
                mats.indices.sumOf { i ->
                    val m = mats[i]
                    areas[i] * when(band) { 0 -> m.absorptionLow.toDouble(); 1 -> m.absorptionMid.toDouble(); else -> m.absorptionHigh.toDouble() }
                } / surface
            }
            require(alpha.isFinite() && alpha > 0 && alpha < 1 && volume.isFinite() && volume > 0) {
                "Thông số âm học của phòng không hợp lệ."
            }
            val loss = -ln(1-alpha)
            val rt60 = 0.161*volume/(surface*loss)
            val diagonal = sqrt(x*x+y*y+z*z)
            val naturalDuration = rt60*4.0/3.0 + diagonal/340.0
            val duration = maxOf(tier.durationSec.toDouble(), ceil(naturalDuration))
            val meanFreePath = 4*volume/surface
            // Do not leave the old 12/16 bounce cap to truncate the longer IR.
            // A margin on the diffuse-field mean is not a guarantee of ray convergence.
            val bounces = maxOf(tier.numBounces.toDouble(),
                ceil(maxOf(8*ln(10.0)/loss, 340.0*naturalDuration/meanFreePath)*1.25))
            require(duration.isFinite() && duration*48000 <= Int.MAX_VALUE/32.0 &&
                bounces.isFinite() && bounces <= Int.MAX_VALUE.toDouble()) {
                "Phòng yêu cầu đáp ứng xung vượt khả năng biểu diễn của engine."
            }
            return EnvironmentReflectionPlan(duration.toFloat(),bounces.toInt())
        }
    }
}
