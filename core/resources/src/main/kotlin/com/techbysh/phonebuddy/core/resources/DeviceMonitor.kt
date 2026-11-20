package com.techbysh.phonebuddy.core.resources

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.Configuration
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import android.util.Log
import androidx.core.content.ContextCompat
import com.techbysh.phonebuddy.core.gateway.DeviceStateSource
import com.techbysh.phonebuddy.core.gateway.Residency
import com.techbysh.phonebuddy.core.model.DeviceState
import com.techbysh.phonebuddy.core.model.HardwareProfile
import com.techbysh.phonebuddy.core.model.NetworkQuality
import com.techbysh.phonebuddy.core.model.ThermalStatus
import com.techbysh.phonebuddy.core.storage.AppScope
import com.techbysh.phonebuddy.core.storage.SettingsStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Live device state for the router and the performance panel: thermal status + headroom,
 * battery, memory and network. Also unloads resident models on memory pressure.
 */
@Singleton
class DeviceMonitor @Inject constructor(
    @ApplicationContext private val context: Context,
    @AppScope private val scope: CoroutineScope,
    private val settings: SettingsStore,
    private val residency: Residency,
) : DeviceStateSource {

    private val _state = MutableStateFlow(DeviceState())
    override val state: StateFlow<DeviceState> = _state.asStateFlow()

    private val _profile = MutableStateFlow<HardwareProfile?>(null)
    override val profile: StateFlow<HardwareProfile?> = _profile.asStateFlow()

    private val _probing = MutableStateFlow(false)
    val probing: StateFlow<Boolean> = _probing.asStateFlow()

    private val power = context.getSystemService(PowerManager::class.java)
    private val activity = context.getSystemService(ActivityManager::class.java)
    private var started = false

    override fun residentBudgetBytes(): Long = MemoryBudget.residentBudget(totalRam())

    private fun totalRam(): Long = ActivityManager.MemoryInfo().also { activity.getMemoryInfo(it) }.totalMem

    fun start() {
        if (started) return
        started = true
        scope.launch { loadOrProbe(force = false) }
        registerThermal()
        registerBattery()
        registerNetwork()
        registerMemoryCallbacks()
        scope.launch { pollLoop() }
    }

    suspend fun reprobe() = loadOrProbe(force = true)

    private suspend fun loadOrProbe(force: Boolean) {
        val stored = settings.hardwareProfile.first()
        if (!force && !HardwareProbe.isStale(stored)) {
            _profile.value = stored
            return
        }
        _probing.value = true
        try {
            val p = HardwareProbe(context).probe()
            settings.saveHardwareProfile(p)
            _profile.value = p
        } finally {
            _probing.value = false
        }
    }

    private fun registerThermal() {
        if (Build.VERSION.SDK_INT < 29) return
        _state.update { it.copy(thermal = thermalOf(power.currentThermalStatus)) }
        power.addThermalStatusListener(ContextCompat.getMainExecutor(context)) { status ->
            val t = thermalOf(status)
            _state.update { it.copy(thermal = t) }
            if (t >= ThermalStatus.CRITICAL) {
                Log.w(TAG, "Thermal $t: unloading local models")
                scope.launch { residency.unloadAll() }
            }
        }
    }

    private fun registerBattery() {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, i: Intent) = updateBattery(i)
        }
        ContextCompat.registerReceiver(
            context, receiver, IntentFilter(Intent.ACTION_BATTERY_CHANGED), ContextCompat.RECEIVER_NOT_EXPORTED,
        )?.let(::updateBattery)
    }

    /** Start of the current discharge window: (elapsed ms, battery %). */
    private var drainStart: Pair<Long, Int>? = null

    private fun updateBattery(i: Intent) {
        val level = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = i.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        val plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        val temp = i.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE }?.let { it / 10f }
        if (level < 0 || scale <= 0) return
        val pct = level * 100 / scale
        val now = android.os.SystemClock.elapsedRealtime()
        if (plugged) drainStart = null else if (drainStart == null) drainStart = now to pct
        val drain = drainStart?.let { (t0, p0) ->
            val hours = (now - t0) / 3_600_000.0
            if (hours >= 0.05 && p0 > pct) (p0 - pct) / hours else null
        }
        _state.update { it.copy(batteryPercent = pct, charging = plugged, batteryTempC = temp, drainPercentPerHour = drain) }
    }

    private fun registerNetwork() {
        val cm = context.getSystemService(ConnectivityManager::class.java)
        fun apply(caps: NetworkCapabilities?) {
            val q = when {
                caps == null || !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> NetworkQuality.OFFLINE
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED) -> NetworkQuality.UNMETERED
                else -> NetworkQuality.METERED
            }
            val vpn = caps?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            _state.update { it.copy(network = q, vpn = vpn) }
        }
        apply(cm.getNetworkCapabilities(cm.activeNetwork))
        cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) = apply(caps)
            override fun onLost(network: Network) = apply(null)
        })
    }

    private fun registerMemoryCallbacks() {
        context.registerComponentCallbacks(object : ComponentCallbacks2 {
            @Suppress("DEPRECATION")
            override fun onTrimMemory(level: Int) {
                // Background trim or running-critical: free the big model; it reloads on demand.
                if (level >= ComponentCallbacks2.TRIM_MEMORY_BACKGROUND || level == ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL) {
                    Log.w(TAG, "onTrimMemory($level): unloading local models")
                    scope.launch { residency.unloadAll() }
                }
            }
            override fun onConfigurationChanged(newConfig: Configuration) = Unit
            @Deprecated("Deprecated in Java") override fun onLowMemory() { scope.launch { residency.unloadAll() } }
        })
    }

    private suspend fun pollLoop() {
        while (scope.isActive) {
            val mem = ActivityManager.MemoryInfo().also { activity.getMemoryInfo(it) }
            // Docs: no benefit polling headroom faster than ~1 s; we use POLL_MS.
            val headroom = if (Build.VERSION.SDK_INT >= 30) power.getThermalHeadroom(HEADROOM_FORECAST_S) else Float.NaN
            _state.update {
                it.copy(
                    availableRamBytes = mem.availMem, totalRamBytes = mem.totalMem, lowMemory = mem.lowMemory,
                    thermalHeadroom = headroom,
                )
            }
            delay(POLL_MS)
        }
    }

    private fun thermalOf(s: Int) = ThermalStatus.entries.getOrElse(s) { ThermalStatus.UNKNOWN }

    companion object {
        private const val TAG = "DeviceMonitor"
        const val POLL_MS = 5_000L
        const val HEADROOM_FORECAST_S = 10
    }
}

object MemoryBudget {
    /** Default resident-model budget: 30% of physical RAM. */
    const val FRACTION = 0.30

    fun residentBudget(totalRam: Long): Long = (totalRam * FRACTION).toLong()
}
