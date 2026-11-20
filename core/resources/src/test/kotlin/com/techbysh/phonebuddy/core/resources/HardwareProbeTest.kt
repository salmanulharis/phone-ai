package com.techbysh.phonebuddy.core.resources

import com.techbysh.phonebuddy.core.model.DeviceTier
import org.junit.Assert.assertEquals
import org.junit.Test

class HardwareProbeTest {
    private val gib = 1L shl 30

    @Test fun ramDecidesTier() {
        assertEquals(DeviceTier.LOW, HardwareProbe.classify(3 * gib, 20.0))
        assertEquals(DeviceTier.MID, HardwareProbe.classify((5.5 * gib).toLong(), 2.0))
        assertEquals(DeviceTier.HIGH, HardwareProbe.classify(8 * gib, 2.0))
        assertEquals(DeviceTier.FLAGSHIP, HardwareProbe.classify(16 * gib, 2.0))
    }

    @Test fun verySlowCpuDemotesOneTier() {
        assertEquals(DeviceTier.LOW, HardwareProbe.classify((5.5 * gib).toLong(), 0.5))
        assertEquals(DeviceTier.HIGH, HardwareProbe.classify(16 * gib, 0.5))
        assertEquals(DeviceTier.LOW, HardwareProbe.classify(2 * gib, 0.5))
    }

    @Test fun npuVendorBySoc() {
        assertEquals("Qualcomm Hexagon", HardwareProbe.npuVendor("QTI", "SM8650"))
        assertEquals("MediaTek APU", HardwareProbe.npuVendor("Mediatek", "MT6989"))
        assertEquals("Google Tensor TPU", HardwareProbe.npuVendor("Google", "Tensor G4"))
        assertEquals(null, HardwareProbe.npuVendor("Samsung", "Exynos 9611"))
        assertEquals("Samsung NPU", HardwareProbe.npuVendor("Samsung", "Exynos 2400"))
    }
}
