package com.aistudio.mediatool.core.spatial

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SoundstageConfigTest {
    @Test fun discreteSurroundUsesFullBandByDefaultWithoutChangingStereoOrBrir() {
        val cfg = SoundstageConfig(preserveBass = true)
        assertTrue(cfg.effectivePreserveBass())
        assertFalse(cfg.effectivePreserveBass(true))
        assertTrue(cfg.copy(surroundPreserveBass = true).effectivePreserveBass(true))
        assertTrue(cfg.copy(mode = SoundstageMode.BRIR_ROOM).effectivePreserveBass(true))
        assertTrue(cfg.copy(mode = SoundstageMode.MULTI_LAYER).effectivePreserveBass(true))
    }

    @Test fun brirFullBandChoiceIsIndependentOfOtherModes() {
        val legacy = SoundstageConfig(mode = SoundstageMode.BRIR_ROOM, preserveBass = true)
        assertTrue(legacy.effectivePreserveBass())
        val original = legacy.copy(brirPreserveBass = false).normalized()
        assertFalse(original.effectivePreserveBass())
        assertTrue(original.copy(mode = SoundstageMode.FULL_MIX).effectivePreserveBass())
        assertFalse(original.copy(mode = SoundstageMode.FULL_MIX, preserveBass = false).effectivePreserveBass())
        assertTrue(original.copy(brirPreserveBass = true, preserveBass = false).effectivePreserveBass())
        assertFalse(legacy.copy(preserveBass = false).effectivePreserveBass())
    }

    @Test
    fun normalizedClampsAllRangesAndReplacesNonFiniteValues() {
        val raw = SoundstageConfig(
            widthPercent = Float.NaN,
            elevationDeg = 120f,
            azimuthDeg = -250f,
            distanceM = 0.1f,
            roomWet = 2.5f,
            brirWet = 2.0f,
            customSofaPath = "   ",
        ).normalized()

        assertEquals(100f, raw.widthPercent, 0f)
        assertEquals(90f, raw.elevationDeg, 0f)
        assertEquals(-180f, raw.azimuthDeg, 0f)
        assertEquals(0.8f, raw.distanceM, 0f)
        assertEquals(1f, raw.roomWet, 0f)
        assertEquals(1f, raw.brirWet, 0f)
        assertEquals(1f, SoundstageConfig(brirWet = Float.NaN).normalized().brirWet, 0f)
        assertNull(raw.customSofaPath)
    }

    @Test
    fun virtualSpeakerHalfAngleScalesWithWidthPercent() {
        assertEquals(0f, SoundstageConfig(widthPercent = 0f).virtualSpeakerHalfAngleDeg(), 1e-4f)
        assertEquals(48f, SoundstageConfig(widthPercent = 100f).virtualSpeakerHalfAngleDeg(), 1e-4f)
        assertEquals(72f, SoundstageConfig(widthPercent = 150f).virtualSpeakerHalfAngleDeg(), 1e-4f)
    }

    @Suppress("DEPRECATION")
    @Test
    fun obsoleteHoaSelectionCannotChangeOpenAlConfigurationOrClaimActiveOrder() {
        val standard = SoundstageConfig()
        val legacyMaximum = standard.copy(hoaOrder = HoaOrder.ORDER_3)
        assertEquals(standard.normalized(), legacyMaximum.normalized())
        assertEquals(standard.diagnosticFields(), legacyMaximum.diagnosticFields())
        assertTrue("hoa_order" !in legacyMaximum.diagnosticFields())
    }

    @Test
    fun layerPosesAreNormalizedAndProvideAcousticDefaults() {
        val cfg = SoundstageConfig(
            layerPoses = mapOf(
                SoundstageLayer.VOCALS to LayerSpatialPose(
                    elevationDeg = 60f,
                    azimuthDeg = -120f,
                    distanceM = 10f,
                    gainDb = 30f,
                ),
            ),
        ).normalized()
        val vocal = cfg.poseFor(SoundstageLayer.VOCALS)
        assertEquals(60f, vocal.elevationDeg, 0f)
        assertEquals(-120f, vocal.azimuthDeg, 0f)
        assertEquals(5.0f, vocal.distanceM, 0f)
        assertEquals(6f, vocal.gainDb, 0f)
        assertEquals(2.0f, cfg.poseFor(SoundstageLayer.DRUMS).distanceM, 0f)
        assertTrue("hoa_order" !in cfg.diagnosticFields())
    }

    @Test
    fun bundledBrirPresetsMapToValidAssetFilenames() {
        assertEquals(BundledBrirPreset.NONE, BundledBrirPreset.fromName(null))
        assertEquals("wdr_control_room_ku100.wav", BundledBrirPreset.WDR_CONTROL_ROOM.assetFileName)
        assertEquals("binaural_listening_room.wav", BundledBrirPreset.BINAURAL_LISTENING_ROOM.assetFileName)
        assertEquals("ku100_anechoic_stereo.wav", BundledBrirPreset.KU100_STUDIO.assetFileName)
        assertEquals("fabian_studio_stereo.wav", BundledBrirPreset.FABIAN_STUDIO.assetFileName)
    }

    @Test
    fun openAlExtendedParamsClampAndDefaultSafely() {
        val raw = SoundstageConfig(
            sourceRadiusM = 5.0f,
            reverbDecayScale = 0.1f,
            reverbBrightness = 3.0f,
            motionMode = SoundstageMotionMode.ORBIT_360,
            motionSpeedHz = 2.0f,
            layerPoses = mapOf(
                SoundstageLayer.VOCALS to LayerSpatialPose(reverbSend = -1.0f),
            ),
        ).normalized()

        assertEquals(1.5f, raw.sourceRadiusM, 0f)
        assertEquals(0.4f, raw.reverbDecayScale, 0f)
        assertEquals(1.5f, raw.reverbBrightness, 0f)
        assertEquals(0.35f, raw.motionSpeedHz, 0f)
        assertEquals(0f, raw.poseFor(SoundstageLayer.VOCALS).reverbSend, 0f)
        assertEquals(0.25f, raw.poseFor(SoundstageLayer.BASS).reverbSend, 0f)
        assertEquals(AcousticRoomPreset.CLUB_STAGE, AcousticRoomPreset.fromName("CLUB_STAGE"))
        assertEquals(SoundstageMotionMode.HEAD_TRACKING, SoundstageMotionMode.fromName("HEAD_TRACKING"))
    }

    @Test
    fun quickPresetsAndAuxEffectClampCleanly() {
        val base = SoundstageConfig(mode = SoundstageMode.MULTI_LAYER, headphoneEqPreset = HeadphoneEqPreset.HARMAN_BALANCED)
        val live = SoundstageQuickPreset.LIVE_STAGE.applyTo(base)
        assertEquals(SoundstageMode.MULTI_LAYER, live.mode)
        assertEquals(HeadphoneEqPreset.HARMAN_BALANCED, live.headphoneEqPreset)
        assertEquals(AcousticRoomPreset.CLUB_STAGE, live.roomPreset)
        assertEquals(SpatialAuxEffect.CHORUS, live.auxEffect)

        val orbit = SoundstageQuickPreset.ORBIT_8D.applyTo(base)
        assertEquals(SoundstageMotionMode.ORBIT_360, orbit.motionMode)

        val clamped = SoundstageConfig(externalization = 5f, auxEffectMix = 2f).normalized()
        assertEquals(1f, clamped.externalization, 0f)
        assertEquals(0.8f, clamped.auxEffectMix, 0f)
    }

    @Test
    fun slowedReverbAndNightcorePresetsConfigureSpeedPitchAndTone() {
        val base = SoundstageConfig()
        val slowed = SoundstageQuickPreset.SLOWED_REVERB.applyTo(base)
        assertEquals(0.85f, slowed.playbackSpeed, 1e-4f)
        assertEquals(-2.0f, slowed.pitchSemitones, 1e-4f)
        assertEquals(2.5f, slowed.bassBoostDb, 1e-4f)
        assertTrue(slowed.pitchFactor() in 0.88f..0.90f)

        val nightcore = SoundstageQuickPreset.NIGHTCORE.applyTo(base)
        assertEquals(1.22f, nightcore.playbackSpeed, 1e-4f)
        assertEquals(3.0f, nightcore.pitchSemitones, 1e-4f)
        assertTrue(nightcore.pitchFactor() > 1.18f)

        val toneEq = HeadphoneEqParser.resolveWithTone(HeadphoneEqPreset.OFF, null, 4f, 2f)
        assertEquals(2, toneEq.bands.size)
        assertTrue(toneEq.preampDb < 0f)
    }

    @Test
    fun speakerPositionPresetsCoverFull360AndOverhead() {
        val overhead = SpeakerPositionPreset.OVERHEAD.toPose()
        assertEquals(80f, overhead.elevationDeg, 0f)
        val rear = SpeakerPositionPreset.REAR.toPose()
        assertEquals(180f, rear.azimuthDeg, 0f)
        val clamped = LayerSpatialPose(elevationDeg = 120f, azimuthDeg = -250f, loop = true).normalized()
        assertEquals(90f, clamped.elevationDeg, 0f)
        assertEquals(-180f, clamped.azimuthDeg, 0f)
        assertTrue(clamped.loop)
    }

    @Test
    fun presetExportAndImportRoundTripPreservesAllSettings() {
        val original = SavedSoundstagePreset(
            id = "user_test",
            name = "Phòng riêng của tôi",
            config = SoundstageQuickPreset.SLOWED_REVERB.applyTo(SoundstageConfig()),
        )
        val json = SoundstagePresetStore.exportToJson(original)
        val imported = SoundstagePresetStore.importFromJson(json)
        assertEquals("Phòng riêng của tôi", imported.name)
        assertEquals(0.85f, imported.config.playbackSpeed, 1e-4f)
        assertEquals(-2.0f, imported.config.pitchSemitones, 1e-4f)
        assertEquals(2.5f, imported.config.bassBoostDb, 1e-4f)
        assertEquals(AcousticRoomPreset.CONCERT_HALL, imported.config.roomPreset)
    }

    @Test
    fun brirRoomModeAndLibraryRoundTripWorkCleanly() {
        assertEquals(SoundstageMode.BRIR_ROOM, SoundstageMode.fromName("BRIR_ROOM"))
        val defaults = BrirRoomStore.defaultRooms()
        assertEquals(11, defaults.size)
        assertEquals("air_aula_carolina_cathedral.wav", BundledBrirPreset.AULA_CAROLINA_CATHEDRAL.assetFileName)
        val roundTripped = BrirRoomStore.fromJsonArray(BrirRoomStore.toJsonArray(defaults))
        assertEquals(defaults, roundTripped)
        assertEquals(SoundstageExportFormat.FLAC, SoundstageExportFormat.fromName("FLAC"))
        assertEquals("flac", SoundstageExportFormat.FLAC.ext)
    }
}
