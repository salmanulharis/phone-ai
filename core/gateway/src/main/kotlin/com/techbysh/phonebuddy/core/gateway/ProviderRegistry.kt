package com.techbysh.phonebuddy.core.gateway

import com.techbysh.phonebuddy.core.model.Health
import com.techbysh.phonebuddy.core.model.ProviderConfig
import com.techbysh.phonebuddy.core.model.ProviderHealth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Builds [Provider]s from configs, keeps their model lists and health, and exposes everything
 * the router needs as [candidates].
 */
class ProviderRegistry(
    private val factories: Set<ProviderFactory>,
    private val configSource: ProviderConfigSource,
    private val installedModels: InstalledModels,
    private val scope: CoroutineScope,
    private val log: (String) -> Unit = {},
) {
    private val mutex = Mutex()
    private val _providers = MutableStateFlow<Map<String, Provider>>(emptyMap())
    val providers: StateFlow<Map<String, Provider>> = _providers.asStateFlow()

    private val _health = MutableStateFlow<Map<String, ProviderHealth>>(emptyMap())
    val health: StateFlow<Map<String, ProviderHealth>> = _health.asStateFlow()

    private val _candidates = MutableStateFlow<List<Candidate>>(emptyList())
    val candidates: StateFlow<List<Candidate>> = _candidates.asStateFlow()

    /** Model id → provider id, for routing a decision back to an engine. */
    private val owners = MutableStateFlow<Map<String, String>>(emptyMap())

    /** Ids of local models currently resident; set by [Residency]. */
    val loadedModelIds = MutableStateFlow<Set<String>>(emptySet())

    fun start() {
        scope.launch {
            combine(configSource.configs, installedModels.installed) { configs, _ -> configs }
                .collect { configs -> rebuild(configs) }
        }
        scope.launch { loadedModelIds.collect { refreshLoadedFlags() } }
        // Re-check health so a PC that wakes up (or goes away) is noticed without user action.
        scope.launch {
            while (true) {
                delay(HEALTH_INTERVAL_MS)
                refresh()
            }
        }
    }

    fun provider(id: String): Provider? = _providers.value[id]

    fun providerForModel(modelId: String): Provider? = owners.value[modelId]?.let { provider(it) }

    suspend fun refresh() {
        val current = _providers.value.values.toList()
        val results = coroutineScope {
            current.map { p -> async { p to probe(p) } }.awaitAll()
        }
        _health.value = results.associate { (p, r) -> p.config.id to r.first }
        val all = mutableListOf<Candidate>()
        val owner = mutableMapOf<String, String>()
        val loaded = loadedModelIds.value
        for ((p, r) in results) {
            for (m in r.second) {
                // First provider wins on id collisions so routing stays deterministic.
                if (owner.putIfAbsent(m.id, p.config.id) == null) {
                    all += Candidate(m, r.first.health, m.id in loaded)
                }
            }
        }
        owners.value = owner
        _candidates.value = all
    }

    private suspend fun probe(p: Provider): Pair<ProviderHealth, List<com.techbysh.phonebuddy.core.model.ModelDescriptor>> =
        try {
            val health = withTimeoutOrNull(HEALTH_TIMEOUT_MS) { p.healthCheck() }
                ?: ProviderHealth(Health.DOWN, message = "Timed out")
            val models = if (health.health == Health.DOWN) emptyList() else p.listModels()
            health to models
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            log("Provider ${p.config.id} check failed: ${e.javaClass.simpleName}")
            ProviderHealth(Health.DOWN, message = e.message ?: e.javaClass.simpleName) to emptyList()
        }

    private suspend fun rebuild(configs: List<ProviderConfig>) {
        mutex.withLock {
            val old = _providers.value
            val next = mutableMapOf<String, Provider>()
            for (c in configs.filter { it.enabled }) {
                val existing = old[c.id]
                next[c.id] = if (existing != null && existing.config == c) {
                    existing
                } else {
                    existing?.close()
                    val factory = factories.firstOrNull { it.supports(c) } ?: continue
                    factory.create(c)
                }
            }
            old.filterKeys { it !in next }.values.forEach { it.close() }
            _providers.value = next
        }
        refresh()
    }

    private fun refreshLoadedFlags() {
        val loaded = loadedModelIds.value
        _candidates.update { list -> list.map { it.copy(loaded = it.model.id in loaded) } }
    }

    companion object {
        const val HEALTH_TIMEOUT_MS = 5_000L
        const val HEALTH_INTERVAL_MS = 60_000L
    }
}
