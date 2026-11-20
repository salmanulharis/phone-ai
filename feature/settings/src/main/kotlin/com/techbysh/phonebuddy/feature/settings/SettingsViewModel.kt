package com.techbysh.phonebuddy.feature.settings

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.techbysh.phonebuddy.core.gateway.ChatOrchestrator
import com.techbysh.phonebuddy.core.gateway.ProviderRegistry
import com.techbysh.phonebuddy.core.model.Capability
import com.techbysh.phonebuddy.core.model.EngineStatus
import com.techbysh.phonebuddy.core.model.ProviderConfig
import com.techbysh.phonebuddy.core.model.ProviderKind
import com.techbysh.phonebuddy.core.model.Tier
import com.techbysh.phonebuddy.core.model.UserPolicy
import com.techbysh.phonebuddy.core.modelmanager.ModelManager
import com.techbysh.phonebuddy.core.network.SecureHttp
import com.techbysh.phonebuddy.core.resources.DeviceMonitor
import com.techbysh.phonebuddy.core.storage.SecretStore
import com.techbysh.phonebuddy.core.storage.SettingsStore
import com.techbysh.phonebuddy.engine.embedding.EmbedderChoice
import com.techbysh.phonebuddy.engine.embedding.EmbeddingService
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import javax.inject.Inject

/** Form state for adding/editing a remote provider. */
data class ProviderDraft(
    val id: String? = null,
    val kind: ProviderKind = ProviderKind.OPENAI_COMPATIBLE,
    val name: String = "",
    val tier: Tier = Tier.PERSONAL,
    val baseUrl: String = "",
    val apiKey: String = "",
    val hasStoredKey: Boolean = false,
    val allowInsecureLan: Boolean = false,
    val certPins: String = "",
    val extraModels: String = "",
    val centsPerMillion: String = "",
    val sttModel: String = "",
    val ttsModel: String = "",
) {
    companion object {
        val presets = listOf(
            "Ollama on my network" to ProviderDraft(name = "Ollama", baseUrl = "http://192.168.1.10:11434/v1", allowInsecureLan = true),
            "llama.cpp server" to ProviderDraft(name = "llama.cpp server", baseUrl = "http://192.168.1.10:8080/v1", allowInsecureLan = true),
            "vLLM / LM Studio" to ProviderDraft(name = "vLLM", baseUrl = "http://192.168.1.10:8000/v1", allowInsecureLan = true),
            "OpenAI" to ProviderDraft(name = "OpenAI", tier = Tier.CLOUD, baseUrl = "https://api.openai.com/v1", sttModel = "whisper-1", ttsModel = "tts-1"),
            "OpenRouter" to ProviderDraft(name = "OpenRouter", tier = Tier.CLOUD, baseUrl = "https://openrouter.ai/api/v1"),
            "ComfyUI server" to ProviderDraft(kind = ProviderKind.COMFYUI, name = "ComfyUI", baseUrl = "http://192.168.1.10:8188", allowInsecureLan = true),
        )
    }
}

data class LoadedModelInfo(val modelId: String, val status: EngineStatus?)

@HiltViewModel
class SettingsViewModel @Inject constructor(
    private val settings: SettingsStore,
    private val secrets: SecretStore,
    private val registry: ProviderRegistry,
    private val monitor: DeviceMonitor,
    private val orchestrator: ChatOrchestrator,
    private val embeddings: EmbeddingService,
    private val models: ModelManager,
) : ViewModel() {
    val providers = settings.providerConfigs
    val health = registry.health
    val candidates = registry.candidates
    val policy: StateFlow<UserPolicy> = settings.policy
    val device = monitor.state
    val profile = monitor.profile
    val probing = monitor.probing
    val lastRun = orchestrator.lastCompleted
    val message = MutableStateFlow<String?>(null)
    val embedder = MutableStateFlow<EmbedderChoice?>(null)
    val catalogUrl = MutableStateFlow("")

    val loaded: StateFlow<LoadedModelInfo?> = combine(registry.loadedModelIds, registry.providers) { ids, _ ->
        ids.firstOrNull()?.let { id -> LoadedModelInfo(id, registry.providerForModel(id)?.text?.status) }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), null)

    /** Local embedding models plus remote embedding-capable models, for the embedder picker. */
    val embedderOptions = combine(models.installed, registry.candidates) { installed, cands ->
        installed.filter { Capability.EMBEDDING in it.capabilities }.map { EmbedderChoice(null, it.id) to "${it.displayName} (on device)" } +
            cands.filter { Capability.EMBEDDING in it.model.capabilities && it.model.tier != Tier.ON_DEVICE }
                .map { EmbedderChoice(it.model.providerId, it.model.id) to "${it.model.displayName} (${it.model.tier.label} — text leaves the device)" }
    }.stateIn(viewModelScope, SharingStarted.WhileSubscribed(5_000), emptyList())

    init {
        viewModelScope.launch {
            embedder.value = embeddings.choice()
            catalogUrl.value = settings.string(ModelManager.CATALOG_URL_KEY).first().orEmpty()
        }
    }

    suspend fun draftFor(c: ProviderConfig) = ProviderDraft(
        id = c.id, kind = c.kind, name = c.name, tier = c.tier, baseUrl = c.baseUrl,
        hasStoredKey = c.apiKeyAlias?.let { secrets.has(it) } == true, allowInsecureLan = c.allowInsecureLan,
        certPins = c.certPins.joinToString(", "), extraModels = c.extraModels.joinToString(", "),
        centsPerMillion = c.centsPerMillionTokens.takeIf { it > 0 }?.toString().orEmpty(),
        sttModel = c.sttModel.orEmpty(), ttsModel = c.ttsModel.orEmpty(),
    )

    /** Validates and saves; returns an error message or null. */
    suspend fun save(d: ProviderDraft): String? {
        if (d.name.isBlank()) return "Name is required"
        withContext(Dispatchers.IO) { SecureHttp.validateBaseUrl(d.baseUrl.trim(), d.allowInsecureLan) }?.let { return it }
        val pins = d.certPins.split(',').map { it.trim() }.filter { it.isNotEmpty() }
        if (pins.any { !it.startsWith("sha256/") }) return "Certificate pins must look like sha256/BASE64"
        val id = d.id ?: (d.name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-').take(24) + "-" + UUID.randomUUID().toString().take(6))
        val alias = "provider_$id"
        if (d.apiKey.isNotBlank()) secrets.put(alias, d.apiKey.trim())
        settings.upsertProvider(
            ProviderConfig(
                id = id, kind = d.kind, name = d.name.trim(), tier = d.tier, baseUrl = d.baseUrl.trim().trimEnd('/'),
                apiKeyAlias = if (d.apiKey.isNotBlank() || d.hasStoredKey) alias else null,
                allowInsecureLan = d.allowInsecureLan, certPins = pins,
                extraModels = d.extraModels.split(',').map { it.trim() }.filter { it.isNotEmpty() },
                centsPerMillionTokens = d.centsPerMillion.toIntOrNull() ?: 0,
                sttModel = d.sttModel.ifBlank { null }, ttsModel = d.ttsModel.ifBlank { null },
            ),
        )
        return null
    }

    fun delete(c: ProviderConfig) = viewModelScope.launch {
        c.apiKeyAlias?.let { secrets.remove(it) }
        settings.deleteProvider(c.id)
    }

    fun setEnabled(c: ProviderConfig, enabled: Boolean) = viewModelScope.launch { settings.upsertProvider(c.copy(enabled = enabled)) }

    fun refresh() = viewModelScope.launch { registry.refresh() }

    fun updatePolicy(transform: (UserPolicy) -> UserPolicy) = viewModelScope.launch { settings.updatePolicy(transform) }

    fun reprobe() = viewModelScope.launch { monitor.reprobe() }

    fun chooseEmbedder(c: EmbedderChoice) = viewModelScope.launch {
        embeddings.choose(c)
        embedder.value = c
        message.value = "Existing documents keep their old embeddings; re-add them to search with the new model."
    }

    fun saveCatalogUrl() = viewModelScope.launch {
        val url = catalogUrl.value.trim()
        if (url.isNotEmpty() && !url.startsWith("https://")) { message.value = "Catalog URL must be HTTPS"; return@launch }
        settings.setString(ModelManager.CATALOG_URL_KEY, url.ifEmpty { null })
        models.refreshCatalog().onFailure { message.value = "Catalog update failed: ${it.message}" }
    }
}
