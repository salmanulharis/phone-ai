package com.techbysh.phonebuddy.core.storage

import android.content.Context
import android.util.Base64
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.techbysh.phonebuddy.core.gateway.PolicySource
import com.techbysh.phonebuddy.core.gateway.ProviderConfigSource
import com.techbysh.phonebuddy.core.gateway.SecretSource
import com.techbysh.phonebuddy.core.model.HardwareProfile
import com.techbysh.phonebuddy.core.model.ProviderConfig
import com.techbysh.phonebuddy.core.model.UserPolicy
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.time.YearMonth

private val Context.settings: DataStore<Preferences> by preferencesDataStore("settings")
private val Context.secrets: DataStore<Preferences> by preferencesDataStore("secrets")

/**
 * Non-secret settings (providers, policy, hardware profile) as JSON in DataStore.
 * Values are not sensitive; secrets live in [SecretStore].
 */
class SettingsStore(private val context: Context, scope: CoroutineScope) : ProviderConfigSource, PolicySource {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true }
    private val store get() = context.settings

    private fun <T> flowOf(key: Preferences.Key<String>, ser: KSerializer<T>, default: T): Flow<T> =
        store.data.map { p -> p[key]?.let { runCatching { json.decodeFromString(ser, it) }.getOrNull() } ?: default }

    private suspend fun <T> write(key: Preferences.Key<String>, ser: KSerializer<T>, value: T) {
        store.edit { it[key] = json.encodeToString(ser, value) }
    }

    // Providers
    private val providerList = ListSerializer(ProviderConfig.serializer())
    override val configs: Flow<List<ProviderConfig>> = flowOf(PROVIDERS, providerList, emptyList())
    val providerConfigs: StateFlow<List<ProviderConfig>> = configs.stateIn(scope, SharingStarted.Eagerly, emptyList())

    suspend fun upsertProvider(config: ProviderConfig) {
        val list = configs.first().filter { it.id != config.id } + config
        write(PROVIDERS, providerList, list)
    }

    suspend fun deleteProvider(id: String) {
        write(PROVIDERS, providerList, configs.first().filter { it.id != id })
    }

    /** Adds built-in providers that are missing (never overwrites user edits). */
    suspend fun ensureProviders(defaults: List<ProviderConfig>) {
        val current = configs.first()
        val missing = defaults.filter { d -> current.none { it.id == d.id } }
        if (missing.isNotEmpty()) write(PROVIDERS, providerList, current + missing)
    }

    // Policy
    override val policy: StateFlow<UserPolicy> =
        flowOf(POLICY, UserPolicy.serializer(), UserPolicy()).map(::rollMonth).stateIn(scope, SharingStarted.Eagerly, UserPolicy())

    private val spendMonth = stringPreferencesKey("spend_month")

    private suspend fun rollMonth(p: UserPolicy): UserPolicy {
        val now = YearMonth.now().toString()
        val stored = store.data.first()[spendMonth]
        return if (stored == now) p else p.copy(spentThisMonthCents = 0)
    }

    suspend fun updatePolicy(transform: (UserPolicy) -> UserPolicy) {
        store.edit { prefs ->
            val now = YearMonth.now().toString()
            var cur = prefs[POLICY]?.let { runCatching { json.decodeFromString(UserPolicy.serializer(), it) }.getOrNull() } ?: UserPolicy()
            if (prefs[spendMonth] != now) cur = cur.copy(spentThisMonthCents = 0)
            prefs[spendMonth] = now
            prefs[POLICY] = json.encodeToString(UserPolicy.serializer(), transform(cur))
        }
    }

    override suspend fun recordCloudSpend(cents: Int): Unit = updatePolicy { it.copy(spentThisMonthCents = it.spentThisMonthCents + cents) }

    // Hardware profile
    val hardwareProfile: Flow<HardwareProfile?> = store.data.map { p ->
        p[PROFILE]?.let { runCatching { json.decodeFromString(HardwareProfile.serializer(), it) }.getOrNull() }
    }

    suspend fun saveHardwareProfile(profile: HardwareProfile) {
        write(PROFILE, HardwareProfile.serializer(), profile)
    }

    // Misc string settings (selected embedding provider, catalog URL…)
    fun string(key: String): Flow<String?> = store.data.map { it[stringPreferencesKey("s_$key")] }
    suspend fun setString(key: String, value: String?) {
        store.edit { if (value == null) it.remove(stringPreferencesKey("s_$key")) else it[stringPreferencesKey("s_$key")] = value }
    }

    private companion object {
        val PROVIDERS = stringPreferencesKey("providers")
        val POLICY = stringPreferencesKey("policy")
        val PROFILE = stringPreferencesKey("hardware_profile")
    }
}

/** API keys, encrypted with the Keystore before they reach DataStore. Never log values. */
class SecretStore(private val context: Context, private val cipher: KeystoreCipher = KeystoreCipher()) : SecretSource {

    override suspend fun secret(alias: String): String? = withContext(Dispatchers.IO) {
        val enc = context.secrets.data.first()[stringPreferencesKey(alias)] ?: return@withContext null
        runCatching { cipher.decrypt(Base64.decode(enc, Base64.NO_WRAP)).decodeToString() }.getOrNull()
    }

    suspend fun put(alias: String, value: String) {
        val enc = withContext(Dispatchers.IO) { Base64.encodeToString(cipher.encrypt(value.encodeToByteArray()), Base64.NO_WRAP) }
        context.secrets.edit { it[stringPreferencesKey(alias)] = enc }
    }

    suspend fun remove(alias: String) {
        context.secrets.edit { it.remove(stringPreferencesKey(alias)) }
    }

    suspend fun has(alias: String): Boolean = context.secrets.data.first().contains(stringPreferencesKey(alias))
}
