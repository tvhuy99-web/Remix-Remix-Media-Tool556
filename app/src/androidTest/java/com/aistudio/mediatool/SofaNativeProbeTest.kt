package com.aistudio.mediatool

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.aistudio.mediatool.core.spatial.SofaNativeProbe
import java.io.File
import java.io.RandomAccessFile
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class SofaNativeProbeTest {
    @Test fun sdkDefaultRendersDirectAndAmbisonicWithoutFallback() {
        for (rate in SofaNativeProbe.rates) {
            assertNull("Default HRTF probe failed at $rate", SofaNativeProbe.checkRate(null, rate, rate == 48_000))
        }
    }

    @Test fun bogusHdfContainerIsRejectedBySdk() {
        val file = File.createTempFile("invalid-sofa", ".sofa",
            InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)
        try {
            RandomAccessFile(file, "rw").use {
                it.setLength(2048)
                it.write(byteArrayOf(0x89.toByte(), 0x48, 0x44, 0x46, 0x0d, 0x0a, 0x1a, 0x0a))
            }
            assertNotNull(SofaNativeProbe.checkRate(file, 48_000, true))
        } finally { file.delete() }
    }
}
