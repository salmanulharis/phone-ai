package com.techbysh.phonebuddy.core.model

import kotlinx.serialization.Serializable

/** Mirrors PowerManager.THERMAL_STATUS_* (0..6). */
enum class ThermalStatus { NONE, LIGHT, MODERATE, SEVERE, CRITICAL, EMERGENCY, SHUTDOWN, UNKNOWN }

enum class NetworkQuality { OFFLINE, METERED, UNMETERED }

data class DeviceState(
    val thermal: ThermalStatus = ThermalStatus.UNKNOWN,
    /** PowerManager.getThermalHeadroom: 1.0 = throttling starts; NaN when unsupported. */
    val thermalHeadroom: Float = Float.NaN,
    val batteryPercent: Int = 100,
    val charging: Boolean = false,
    val batteryTempC: Float? = null,
    /** Battery %/hour since the app started discharging; null until measurable. */
    val drainPercentPerHour: Double? = null,
    val availableRamBytes: Long = Long.MAX_VALUE,
    val totalRamBytes: Long = Long.MAX_VALUE,
    val lowMemory: Boolean = false,
    val network: NetworkQuality = NetworkQuality.UNMETERED,
    /** Reachable LAN/VPN (personal compute). Set by provider health checks. */
    val vpn: Boolean = false,
) {
    val isHot: Boolean
        get() = thermal >= ThermalStatus.SEVERE && thermal != ThermalStatus.UNKNOWN ||
            (!thermalHeadroom.isNaN() && thermalHeadroom >= HOT_HEADROOM)
    val isBatteryLow: Boolean get() = batteryPercent < 20 && !charging

    companion object {
        /** Step down before the OS throttles (1.0 = SEVERE). */
        const val HOT_HEADROOM = 0.85f
    }
}

/** Result of the first-run / post-OS-update capability probe. */
@Serializable
data class HardwareProfile(
    val fingerprint: String,
    val manufacturer: String,
    val model: String,
    val socManufacturer: String,
    val socModel: String,
    val sdkInt: Int,
    val abis: List<String>,
    val totalRamBytes: Long,
    val freeStorageBytes: Long,
    val cpuCores: Int,
    val openClWorks: Boolean,
    val openClDevice: String?,
    val vulkanLevel: Int?,
    val glesVersion: String,
    val npuVendor: String?,
    val cpuGflops: Double,
    val deviceTier: DeviceTier,
    val probedAtMillis: Long,
)
