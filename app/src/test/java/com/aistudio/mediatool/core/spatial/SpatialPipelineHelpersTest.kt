package com.aistudio.mediatool.core.spatial

import com.aistudio.mediatool.core.media.AudioOutputFormat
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
        assertTrue(slowed!!.startsWith("aresample=48000,asetrate="))
        assertTrue(slowed.contains("aresample=48000"))

        val nightcore = SoundstageExporter.buildSpeedPitchAudioFilter(
            SoundstageConfig(playbackSpeed = 1.25f, pitchSemitones = 3.0f),
        )
        assertNotNull(nightcore)
        assertTrue(nightcore!!.startsWith("aresample=48000,asetrate="))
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
    fun headTrackingQuaternionWorksFlatAndUprightWithoutGimbalLock() {
        fun axisAngleQuat(ax: Double, ay: Double, az: Double, deg: Double): FloatArray {
            val rad = Math.toRadians(deg) * 0.5
            val s = kotlin.math.sin(rad)
            val c = kotlin.math.cos(rad)
            return floatArrayOf(c.toFloat(), (ax * s).toFloat(), (ay * s).toFloat(), (az * s).toFloat())
        }

        fun mulQuat(a: FloatArray, b: FloatArray): FloatArray = floatArrayOf(
            a[0] * b[0] - a[1] * b[1] - a[2] * b[2] - a[3] * b[3],
            a[0] * b[1] + a[1] * b[0] + a[2] * b[3] - a[3] * b[2],
            a[0] * b[2] - a[1] * b[3] + a[2] * b[0] + a[3] * b[1],
            a[0] * b[3] + a[1] * b[2] - a[2] * b[1] + a[3] * b[0],
        )

        // 1. Upright portrait phone (90 deg around X): previously gimbal-locked with getOrientation()
        val refUpright = axisAngleQuat(1.0, 0.0, 0.0, 90.0)
        val refFwd = FloatArray(3)
        val refRight = FloatArray(3)
        HeadTrackingController.computeHorizontalReferenceBasis(refUpright, refFwd, refRight)

        // Turn right 90 deg (clockwise around world +Z = -90 deg right-hand rule)
        val currTurnRight = mulQuat(axisAngleQuat(0.0, 0.0, 1.0, -90.0), refUpright)
        val (yawR, pitchR) = HeadTrackingController.computeRelativeYawPitchDeg(refUpright, refFwd, refRight, currTurnRight)
        assertEquals(90f, yawR, 0.5f)
        assertEquals(0f, pitchR, 0.5f)

        // Tilt up 30 deg around world +X
        val currPitchUp = mulQuat(axisAngleQuat(1.0, 0.0, 0.0, 30.0), refUpright)
        val (yawU, pitchU) = HeadTrackingController.computeRelativeYawPitchDeg(refUpright, refFwd, refRight, currPitchUp)
        assertEquals(0f, yawU, 0.5f)
        assertEquals(30f, pitchU, 0.5f)

        // 2. Phone flat on table (identity): turn left 60 deg (+60 deg around world +Z)
        val refFlat = floatArrayOf(1f, 0f, 0f, 0f)
        HeadTrackingController.computeHorizontalReferenceBasis(refFlat, refFwd, refRight)
        val currFlatLeft = axisAngleQuat(0.0, 0.0, 1.0, 60.0)
        val (yawL, pitchL) = HeadTrackingController.computeRelativeYawPitchDeg(refFlat, refFwd, refRight, currFlatLeft)
        assertEquals(-60f, yawL, 0.5f)
        assertEquals(0f, pitchL, 0.5f)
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
    fun brirRejectsTruncatedDataInvalidFloatAndExtremeSampleRate() {
        val truncated = createTempWav(4, 48000, 16, 1, 64).apply {
            java.io.RandomAccessFile(this, "rw").use { it.setLength(it.length() - 2) }
        }
        val invalidFloat = createTempWav(4, 48000, 16, 3, 64)
        val extremeRate = createTempWav(4, 384000, 16, 1, 64)
        try {
            for (file in listOf(truncated, invalidFloat, extremeRate)) {
                try {
                    BrirRoomStore.validateWavFile(file)
                    fail("Expected malformed BRIR to be rejected")
                } catch (_: IllegalArgumentException) {
                    // Expected.
                }
            }
        } finally {
            listOf(truncated, invalidFloat, extremeRate).forEach { it.delete() }
        }
    }

    @Test
    fun finalExportChainProtectsPeaksAfterTempoAndDithersLossless() {
        val speed = SoundstageExporter.buildSpeedPitchAudioFilter(SoundstageConfig(playbackSpeed = 0.8f))
        val wav = SpatialExportFilters.finalChain(speed, AudioOutputFormat.WAV24)
        assertTrue(wav.startsWith(speed!! + ","))
        assertTrue(wav.contains("aresample=192000,alimiter="))
        assertTrue(wav.contains("level=0:latency=1"))
        assertTrue(wav.endsWith(SpatialExportFilters.DITHER_24))
        assertTrue(!SpatialExportFilters.finalChain(null, AudioOutputFormat.MP3).contains("dither_method"))
        assertEquals("-c:a pcm_s24le", SpatialExportFilters.codecArgs(SoundstageExportFormat.WAV, AudioOutputFormat.WAV24, 192000))
        assertTrue(SpatialExportFilters.finalChain(null, AudioOutputFormat.WAV16).endsWith(SpatialExportFilters.DITHER_16))
        assertTrue(!SpatialExportFilters.finalChain(null, AudioOutputFormat.WAV_FLOAT32).contains("dither_method"))
        assertEquals(AudioOutputFormat.WAV_FLOAT32, SpatialExportFilters.resolveFormat(SoundstageExportFormat.DEFAULT, AudioOutputFormat.WAV_FLOAT32))
        assertEquals(AudioOutputFormat.FLAC24, SpatialExportFilters.resolveFormat(SoundstageExportFormat.DEFAULT, AudioOutputFormat.FLAC_AUTO))
        assertEquals(AudioOutputFormat.WAV24, SpatialExportFilters.resolveFormat(SoundstageExportFormat.WAV, AudioOutputFormat.WAV16))
        assertEquals("-c:a libmp3lame -b:a 320k", SpatialExportFilters.codecArgs(SoundstageExportFormat.MP3_320, AudioOutputFormat.MP3, 128000))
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
        val preset = SavedSoundstagePreset(id = "p1", name = "Loop Test", config = cfg)
        val roundTrip = SoundstagePresetStore.importFromJson(SoundstagePresetStore.exportToJson(preset))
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
