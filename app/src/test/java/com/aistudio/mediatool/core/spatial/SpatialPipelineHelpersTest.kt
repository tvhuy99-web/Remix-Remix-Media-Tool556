package com.aistudio.mediatool.core.spatial

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test

class SpatialPipelineHelpersTest {
    @Test
    fun speedPitchFilterReturnsNullForNeutralSettings() {
        assertNull(SoundstageExporter.buildSpeedPitchAudioFilter(SoundstageConfig()))
    }

    @Test
    fun speedPitchFilterBuildsValidChainForSlowedAndNightcore() {
        val slowed = SoundstageExporter.buildSpeedPitchAudioFilter(
            SoundstageConfig(playbackSpeed = 0.80f, pitchSemitones = -2.0f),
        )
        assertNotNull(slowed)
        assertTrue(slowed!!.contains("asetrate="))
        assertTrue(slowed.contains("aresample=48000"))

        val nightcore = SoundstageExporter.buildSpeedPitchAudioFilter(
            SoundstageConfig(playbackSpeed = 1.25f, pitchSemitones = 3.0f),
        )
        assertNotNull(nightcore)
        assertTrue(nightcore!!.contains("asetrate="))
        assertTrue(nightcore.contains("aresample=48000"))
    }

    @Test
    fun headTrackingWrapsAnglesAcross180BoundaryAndClampsPitch() {
        assertEquals(0f, HeadTrackingController.wrapAngleDeg(0f), 1e-4f)
        assertEquals(-170f, HeadTrackingController.wrapAngleDeg(190f), 1e-4f)
        assertEquals(170f, HeadTrackingController.wrapAngleDeg(-190f), 1e-4f)
        assertEquals(0f, HeadTrackingController.wrapAngleDeg(Float.NaN), 1e-4f)
        assertEquals(45f, HeadTrackingController.clampPitchDeg(72f), 1e-4f)
        assertEquals(-45f, HeadTrackingController.clampPitchDeg(-90f), 1e-4f)
    }

    @Test
    fun brirWavValidationAcceptsSupportedFormatsAndRejectsCorruptFiles() {
        val valid4ch = createTempWav(channels = 4, sampleRate = 48_000, bitsPerSample = 16, audioFormat = 1, frames = 64)
        val valid14ch = createTempWav(channels = 14, sampleRate = 48_000, bitsPerSample = 16, audioFormat = 1, frames = 32)
        val valid16chFloat = createTempWav(channels = 16, sampleRate = 48_000, bitsPerSample = 32, audioFormat = 3, frames = 16)
        val invalidChannels = createTempWav(channels = 6, sampleRate = 48_000, bitsPerSample = 16, audioFormat = 1, frames = 32)
        val invalidHeader = File.createTempFile("bad_brir", ".wav").apply {
            writeBytes(ByteArray(128) { 0x42 })
        }

        try {
            BrirRoomStore.validateWavFile(valid4ch)
            BrirRoomStore.validateWavFile(valid14ch)
            BrirRoomStore.validateWavFile(valid16chFloat)

            try {
                BrirRoomStore.validateWavFile(invalidChannels)
                fail("Expected 6-channel BRIR to be rejected")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message.orEmpty().contains("Số kênh"))
            }

            try {
                BrirRoomStore.validateWavFile(invalidHeader)
                fail("Expected non-RIFF file to be rejected")
            } catch (expected: IllegalArgumentException) {
                assertTrue(expected.message.orEmpty().contains("RIFF/WAVE"))
            }
        } finally {
            valid4ch.delete()
            valid14ch.delete()
            valid16chFloat.delete()
            invalidChannels.delete()
            invalidHeader.delete()
        }
    }

    @Test
    fun presetSerializationPreservesLayerLoopFlag() {
        val cfg = SoundstageConfig(
            mode = SoundstageMode.MULTI_LAYER,
            layerPoses = mapOf(
                SoundstageLayer.VOCALS to LayerSpatialPose(azimuthDeg = 10f, loop = true),
                SoundstageLayer.DRUMS to LayerSpatialPose(azimuthDeg = -20f, loop = false),
            ),
        )
        val preset = SavedSoundstagePreset.fromConfig(id = "p1", name = "Loop Test", config = cfg)
        val roundTrip = SoundstagePresetStore.fromJsonArray(SoundstagePresetStore.toJsonArray(listOf(preset))).first()
        val applied = roundTrip.applyTo(SoundstageConfig())
        assertTrue(applied.poseFor(SoundstageLayer.VOCALS).loop)
        assertTrue(!applied.poseFor(SoundstageLayer.DRUMS).loop)
    }

    private fun createTempWav(
        channels: Int,
        sampleRate: Int,
        bitsPerSample: Int,
        audioFormat: Int,
        frames: Int,
    ): File {
        val bytesPerSample = bitsPerSample / 8
        val dataSize = frames * channels * bytesPerSample
        val bb = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        bb.put("RIFF".toByteArray(Charsets.US_ASCII))
        bb.putInt(36 + dataSize)
        bb.put("WAVE".toByteArray(Charsets.US_ASCII))
        bb.put("fmt ".toByteArray(Charsets.US_ASCII))
        bb.putInt(16)
        bb.putShort(audioFormat.toShort())
        bb.putShort(channels.toShort())
        bb.putInt(sampleRate)
        bb.putInt(sampleRate * channels * bytesPerSample)
        bb.putShort((channels * bytesPerSample).toShort())
        bb.putShort(bitsPerSample.toShort())
        bb.put("data".toByteArray(Charsets.US_ASCII))
        bb.putInt(dataSize)
        return File.createTempFile("test_brir_${channels}ch", ".wav").apply {
            writeBytes(bb.array())
        }
    }
}
