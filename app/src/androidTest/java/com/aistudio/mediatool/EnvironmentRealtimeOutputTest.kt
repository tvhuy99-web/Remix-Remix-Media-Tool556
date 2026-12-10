package com.aistudio.mediatool

import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aistudio.mediatool.core.spatial.environment.EnvironmentRealtimeOutput
import com.aistudio.mediatool.core.spatial.environment.OboeEnvironmentOutput
import com.aistudio.mediatool.core.spatial.environment.TrackEnvironmentOutput
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

/** Exercises the actual output stream with silent Float32 PCM; no microphone required. */
@RunWith(AndroidJUnit4::class)
class EnvironmentRealtimeOutputTest {
    private fun report(message: String) {
        InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply {
            putString("spatial_quality", message)
        })
    }

    private fun submitAndDrain(output: EnvironmentRealtimeOutput, frames: Int) {
        val pcm = FloatArray(1024)
        var remaining = frames
        val start = SystemClock.elapsedRealtime()
        var lastProgress = start
        while (remaining > 0) {
            val count = minOf(remaining, 512)
            val n = if (count < 512 || output.readyForBlock()) output.write(pcm, 0, count) else 0
            assertTrue(n in 0..count)
            remaining -= n
            if (n > 0) lastProgress = SystemClock.elapsedRealtime()
            else {
                assertTrue("Output stopped consuming PCM", SystemClock.elapsedRealtime() - lastProgress < 3000)
                Thread.sleep(1)
            }
        }
        val drainStart = SystemClock.elapsedRealtime()
        while (!output.drained()) {
            assertTrue("Output did not drain", SystemClock.elapsedRealtime() - drainStart < 5000)
            Thread.sleep(5)
        }
        if (output is OboeEnvironmentOutput) {
            val stats = LongArray(16)
            output.readStats(stats)
            assertEquals(frames.toLong(), stats[12])
            assertEquals(frames.toLong(), stats[13])
            assertEquals(0L, stats[3])
            assertTrue(stats[14] >= frames.toLong())
            assertTrue(stats[15] in 1L..2L)
            report("aaudio_tested=true;frames=$frames;accepted=${stats[12]};consumed=${stats[13]};drain_method=${stats[15]};callback_underruns=${stats[0]};missing_frames=${stats[1]};xruns=${stats[2]};burst=${stats[5]};queue_target=${stats[4]};hardware_buffer=${stats[6]};performance_mode=${stats[8]};sharing_mode=${stats[9]};elapsed_ms=${SystemClock.elapsedRealtime()-start}")
        } else {
            report("backend=AudioTrack;frames=$frames;drained=true;elapsed_ms=${SystemClock.elapsedRealtime()-start}")
        }
    }

    @Test fun audioTrackFallbackHandlesShortClipAndPartialFinalBlock() {
        for (frames in listOf(37, 16*512+173)) {
            val output = TrackEnvironmentOutput()
            output.use { submitAndDrain(it, frames) }
            output.close() // idempotent
        }
    }

    @Test fun largeBufferPrefillAlsoDrainsShortAndPartialClips() {
        TrackEnvironmentOutput(8192).use { submitAndDrain(it, 37) }
        TrackEnvironmentOutput(8192).use { submitAndDrain(it, 8192 + 173) }
        val strict = InstrumentationRegistry.getArguments().getString("requireAAudio") == "true"
        if (Build.VERSION.SDK_INT >= 27) {
            for (frames in listOf(37, 16384 + 173)) {
                val stream = OboeEnvironmentOutput.tryOpen(16384)
                if (stream == null) {
                    assertFalse("Exact Float32 AAudio required", strict)
                    return
                }
                stream.use {
                    val stats = LongArray(16)
                    it.readStats(stats)
                    assertEquals(16384L, stats[4])
                    submitAndDrain(it, frames)
                }
            }
        }
    }

    @Test fun aaudioCallbackConsumesEveryFrameAndReopens() {
        val strict = InstrumentationRegistry.getArguments().getString("requireAAudio") == "true"
        if (Build.VERSION.SDK_INT < 27) {
            report("aaudio_tested=false;reason=api_below_27")
            assertFalse("AAudio required but unsupported on this API", strict)
            return
        }
        val first = OboeEnvironmentOutput.tryOpen()
        if (first == null) {
            report("aaudio_tested=false;reason=no_exact_float_stream")
            assertFalse("AAudio required but unavailable on this route", strict)
            return
        }
        first.use { submitAndDrain(it, 37) }
        first.close()
        for (frames in listOf(16*512+173, 128*512+11)) {
            val output = checkNotNull(OboeEnvironmentOutput.tryOpen()) { "AAudio could not reopen on the same route" }
            output.use { submitAndDrain(it, frames) }
        }
    }
}
