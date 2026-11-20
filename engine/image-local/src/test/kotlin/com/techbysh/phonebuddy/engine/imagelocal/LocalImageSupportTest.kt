package com.techbysh.phonebuddy.engine.imagelocal

import com.techbysh.phonebuddy.core.model.DeviceTier
import com.techbysh.phonebuddy.core.model.HardwareProfile
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LocalImageSupportTest {
    private fun profile(mfr: String, soc: String, gflops: Double = 3.0) = HardwareProfile(
        "fp", "m", "model", mfr, soc, 36, listOf("arm64-v8a"), 8L shl 30, 0, 8, false, null, null, "3.2", null, gflops,
        DeviceTier.HIGH, 0,
    )

    @Test fun snapdragon8Gen3MentionsNpu() {
        val v = LocalImageSupport.check(profile("QTI", "SM8650"), 41)
        assertTrue(v.npuPossibleLater)
        assertTrue(v.summary.contains("NPU"))
    }

    @Test fun exynosRunsOnCpuWithEstimate() {
        val v = LocalImageSupport.check(profile("Samsung", "Exynos 9611"), 41)
        assertFalse(v.npuPossibleLater)
        assertTrue(v.summary.contains("about 41 s"))
    }

    @Test fun estimateScalesWithCpuSpeedAndIsBounded() {
        assertEquals(20, LocalImageSupport.estimateSeconds(profile("x", "y", 6.0), 40))
        assertEquals(160, LocalImageSupport.estimateSeconds(profile("x", "y", 0.6), 40)) // capped at 4x
        assertEquals(40, LocalImageSupport.estimateSeconds(null, 40))
    }

    @Test fun fitSizeKeepsAspectOnLatentGrid() {
        assertEquals(512 to 512, LocalSdProvider.fitSize(1024, 1024, 512))
        assertEquals(512 to 288, LocalSdProvider.fitSize(1920, 1080, 512))
        assertEquals(384 to 512, LocalSdProvider.fitSize(768, 1024, 512))
    }

    @Test fun samplerTableMatchesSdCppOrder() {
        assertEquals(1, LocalSdProvider.SAMPLERS.indexOf("euler_a"))
        assertEquals(9, LocalSdProvider.SAMPLERS.indexOf("lcm"))
        assertEquals(21, LocalSdProvider.SAMPLERS.size) // SAMPLE_METHOD_COUNT
    }
}
