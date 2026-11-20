package com.techbysh.phonebuddy.engine.imagelocal

import com.techbysh.phonebuddy.core.model.HardwareProfile

/**
 * Explains how on-device diffusion runs on this phone. The CPU engine (stable-diffusion.cpp) runs
 * everywhere; GPU/NPU tiers are not bundled yet (see docs/IMAGE_PLAN.md: sd.cpp OpenCL is
 * Adreno-only, its Vulkan path needs Vulkan 1.2, and QNN needs per-SoC proprietary runtimes).
 */
object LocalImageSupport {

    data class Verdict(val summary: String, val npuPossibleLater: Boolean)

    /** Snapdragon SoCs with Hexagon v73+ that Qualcomm AI Hub publishes SD builds for. */
    private val QNN_SOCS = Regex("""(?i)^(SM8550|SM8650|SM8750|SM8850|SM7675|SM8635)""")

    fun check(profile: HardwareProfile?, referenceSeconds: Int?): Verdict {
        val estimate = referenceSeconds?.let { estimateSeconds(profile, it) }
        val speed = estimate?.let { "about $it s per image" } ?: "speed depends on the CPU"
        val qnn = profile != null && (profile.socManufacturer.contains("QTI", true) || profile.socManufacturer.contains("Qualcomm", true)) &&
            QNN_SOCS.containsMatchIn(profile.socModel)
        return Verdict(
            "On-device images run on the CPU ($speed). The chat model is unloaded while an image renders." +
                if (qnn) " This Snapdragon's NPU could be much faster once the QNN runtime is bundled." else "",
            qnn,
        )
    }

    /**
     * Scales the reference-device time by CPU benchmark. Reference: Galaxy M31, measured 41 s
     * with ~3 GFLOPS on our probe. Rough by design; shown as "about".
     */
    fun estimateSeconds(profile: HardwareProfile?, referenceSeconds: Int): Int {
        val gflops = profile?.cpuGflops?.takeIf { it > 0.5 } ?: return referenceSeconds
        return (referenceSeconds * (REFERENCE_GFLOPS / gflops)).toInt().coerceIn(3, referenceSeconds * 4)
    }

    private const val REFERENCE_GFLOPS = 3.0
}
