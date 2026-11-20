package com.techbysh.phonebuddy.core.resources

import android.app.ActivityManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.StatFs
import android.util.Log
import com.techbysh.phonebuddy.core.model.DeviceTier
import com.techbysh.phonebuddy.core.model.HardwareProfile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext

internal object OpenClProbe {
    private val loaded = runCatching { System.loadLibrary("pb_probe") }.isSuccess

    @JvmStatic private external fun nativeProbe(): String?

    /** "<device> | <OpenCL version>" if an OpenCL GPU device can actually be enumerated. */
    fun probe(): String? = if (loaded) runCatching { nativeProbe() }.getOrNull() else null
}

/**
 * First-run / post-OS-update capability probe (~5 s, dominated by the CPU micro-benchmark).
 * Re-run when [HardwareProfile.fingerprint] no longer matches [Build.FINGERPRINT].
 */
class HardwareProbe(private val context: Context) {

    suspend fun probe(): HardwareProfile = withContext(Dispatchers.Default) {
        val am = context.getSystemService(ActivityManager::class.java)
        val mem = ActivityManager.MemoryInfo().also { am.getMemoryInfo(it) }
        val socMfr = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MANUFACTURER else Build.HARDWARE
        val socModel = if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else Build.BOARD
        val openCl = OpenClProbe.probe()
        val gflops = CpuBenchmark.run(BENCH_MILLIS)
        val stat = StatFs(context.filesDir.absolutePath)
        HardwareProfile(
            fingerprint = Build.FINGERPRINT,
            manufacturer = Build.MANUFACTURER,
            model = Build.MODEL,
            socManufacturer = socMfr,
            socModel = socModel,
            sdkInt = Build.VERSION.SDK_INT,
            abis = Build.SUPPORTED_ABIS.toList(),
            totalRamBytes = mem.totalMem,
            freeStorageBytes = stat.availableBytes,
            cpuCores = Runtime.getRuntime().availableProcessors(),
            openClWorks = openCl != null,
            openClDevice = openCl,
            vulkanLevel = vulkanLevel(),
            glesVersion = am.deviceConfigurationInfo.glEsVersion,
            npuVendor = npuVendor(socMfr, socModel),
            cpuGflops = gflops,
            deviceTier = classify(mem.totalMem, gflops),
            probedAtMillis = System.currentTimeMillis(),
        ).also { Log.i(TAG, "Probe: ${it.socModel}, ${it.totalRamBytes shr 20} MiB, OpenCL=${it.openClDevice}, ${"%.1f".format(it.cpuGflops)} GFLOPS, tier=${it.deviceTier}") }
    }

    private fun vulkanLevel(): Int? {
        val pm = context.packageManager
        return (1 downTo 0).firstOrNull { pm.hasSystemFeature(PackageManager.FEATURE_VULKAN_HARDWARE_LEVEL, it) }
    }

    companion object {
        private const val TAG = "HardwareProbe"
        const val BENCH_MILLIS = 4_000L

        fun isStale(profile: HardwareProfile?) = profile == null || profile.fingerprint != Build.FINGERPRINT

        /** NPU family by SoC vendor. Presence of a vendor SDK runtime is checked per engine at load time. */
        fun npuVendor(socManufacturer: String, socModel: String): String? {
            val m = socManufacturer.lowercase()
            return when {
                "qti" in m || "qualcomm" in m -> "Qualcomm Hexagon"
                "mediatek" in m -> "MediaTek APU"
                "google" in m -> "Google Tensor TPU"
                ("samsung" in m || socModel.startsWith("Exynos", true) || socModel.startsWith("s5e", true)) &&
                    EXYNOS_WITHOUT_NPU.none { socModel.contains(it, true) } -> "Samsung NPU"
                else -> null
            }
        }

        // Exynos parts that predate the integrated NPU.
        private val EXYNOS_WITHOUT_NPU = listOf("7884", "7885", "7904", "9609", "9610", "9611", "850", "8895", "9810")

        /**
         * RAM decides the tier (it bounds which models fit); the CPU score only demotes clearly
         * slow devices, because a JVM micro-benchmark is noisy (debuggable builds, background load).
         */
        fun classify(totalRam: Long, gflops: Double): DeviceTier {
            val gib = totalRam / (1L shl 30).toDouble()
            val byRam = when {
                gib < 3.5 -> DeviceTier.LOW
                gib < 7.5 -> DeviceTier.MID
                gib < 11.5 -> DeviceTier.HIGH
                else -> DeviceTier.FLAGSHIP
            }
            return if (gflops < SLOW_GFLOPS && byRam > DeviceTier.LOW) DeviceTier.entries[byRam.ordinal - 1] else byRam
        }

        private const val SLOW_GFLOPS = 1.0
    }
}

/** Multi-threaded float matmul; returns sustained GFLOPS across all cores. */
internal object CpuBenchmark {
    private const val N = 128

    /** Warm-up window, then the best of the remaining ~1 s windows (robust to transient load). */
    suspend fun run(millis: Long): Double {
        val windows = (millis / WINDOW_MS).coerceAtLeast(2)
        window(WINDOW_MS / 2) // JIT warm-up, discarded
        return (1 until windows).maxOf { window(WINDOW_MS) }
    }

    private suspend fun window(millis: Long): Double = coroutineScope {
        val threads = Runtime.getRuntime().availableProcessors()
        val deadline = System.nanoTime() + millis * 1_000_000
        val start = System.nanoTime()
        val ops = (0 until threads).map {
            async(Dispatchers.Default) {
                val a = FloatArray(N * N) { i -> (i % 7) * 0.5f }
                val b = FloatArray(N * N) { i -> (i % 5) * 0.25f }
                val c = FloatArray(N * N)
                var flops = 0L
                while (System.nanoTime() < deadline) {
                    for (i in 0 until N) for (k in 0 until N) {
                        val aik = a[i * N + k]
                        val row = k * N
                        val out = i * N
                        for (j in 0 until N) c[out + j] += aik * b[row + j]
                    }
                    flops += 2L * N * N * N
                }
                if (c[0] == Float.MIN_VALUE) Log.v("bench", "") // keep result live
                flops
            }
        }.awaitAll().sum()
        ops / ((System.nanoTime() - start) / 1e9) / 1e9
    }

    private const val WINDOW_MS = 1_000L
}
