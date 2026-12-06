package com.aistudio.mediatool.core.spatial.environment

import org.junit.Assert.*
import org.junit.Test

class EnvironmentReflectionPlanTest {
    private val ultra = EnvironmentSimulationOptions(qualityTier=EnvironmentQualityTier.ULTRA_OFFLINE)
    private val high = ultra.copy(qualityTier=EnvironmentQualityTier.HIGH_FIDELITY)

    private fun room(dimensions: RoomDimensions, preset: AcousticMaterialPreset): AcousticEnvironmentConfig {
        val m=preset.toMaterial()
        return AcousticEnvironmentConfig(room=dimensions,surfaces=RoomSurfaceMaterials(m,m,m,m,m,m))
    }

    @Test fun ultraUsesRoomAcousticsWithoutLegacyDurationOrBounceCap() {
        val small=room(RoomDimensions(4f,5f,3f),AcousticMaterialPreset.ACOUSTIC_FOAM)
        val large=room(RoomDimensions(26f,18f,12f),AcousticMaterialPreset.CONCRETE)
        val a=EnvironmentReflectionPlan.resolve(small,ultra)
        val b=EnvironmentReflectionPlan.resolve(large,ultra)
        assertTrue(a.durationSec>=ultra.qualityTier.durationSec)
        assertTrue(b.durationSec>a.durationSec)
        assertTrue(b.durationSec>4f)
        assertTrue(b.numBounces>16)
        assertTrue(b.drainWatchdogSec>b.durationSec)
        assertEquals(b,EnvironmentReflectionPlan.resolve(large,ultra.copy(longRoomIr=true)))
        assertEquals(b,EnvironmentReflectionPlan.resolve(large.copy(listener=ListenerPose(x=2f)),ultra))
    }

    @Test fun otherTiersKeepStandardOrOptIntoSamePhysicalTarget() {
        val large=room(RoomDimensions(26f,18f,12f),AcousticMaterialPreset.CONCRETE)
        val standard=EnvironmentReflectionPlan.resolve(large,high)
        assertEquals(2f,standard.durationSec,0f)
        assertEquals(8,standard.numBounces)
        val extended=EnvironmentReflectionPlan.resolve(large,high.copy(longRoomIr=true))
        assertEquals(EnvironmentReflectionPlan.resolve(large,ultra).durationSec,extended.durationSec,0f)
        assertTrue(extended.numBounces>standard.numBounces)
        val open=room(large.room,AcousticMaterialPreset.OPEN_AIR)
        assertTrue(EnvironmentReflectionPlan.resolve(open,ultra).durationSec<extended.durationSec)
    }

    @Test fun admissionGrowsWithFullRequestedIrNotAClippedEstimate() {
        val short=EnvironmentQualityAdmission.estimatedHeadroomBytes(ultra.qualityTier,8,2.5f)
        val long=EnvironmentQualityAdmission.estimatedHeadroomBytes(ultra.qualityTier,8,12f)
        assertTrue(long>short)
        assertEquals(4L*8*16*456000*4,long-short)
    }
}
