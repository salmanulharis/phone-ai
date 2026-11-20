package com.techbysh.phonebuddy.engine.embedding

import com.techbysh.phonebuddy.core.gateway.EmbedKind
import com.techbysh.phonebuddy.core.gateway.EmbeddingEngine
import com.techbysh.phonebuddy.core.gateway.EngineUnavailableException
import com.techbysh.phonebuddy.core.gateway.InstalledModel
import com.techbysh.phonebuddy.core.gateway.InstalledModels
import com.techbysh.phonebuddy.core.gateway.PriorityScheduler
import com.techbysh.phonebuddy.core.gateway.ProviderRegistry
import com.techbysh.phonebuddy.core.gateway.WorkPriority
import com.techbysh.phonebuddy.core.model.Backend
import com.techbysh.phonebuddy.core.model.Capability
import com.techbysh.phonebuddy.core.model.EngineStatus
import com.techbysh.phonebuddy.core.model.Tier
import com.techbysh.phonebuddy.core.storage.SettingsStore
import com.techbysh.phonebuddy.engine.llamacpp.LlamaSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import javax.inject.Singleton

/** Which embedder the knowledge base uses. Remote only when the user picked it explicitly. */
data class EmbedderChoice(val providerId: String?, val modelId: String) {
    val isLocal get() = providerId == null
    /** Stored with each document so a model change triggers re-indexing. */
    val key get() = (providerId ?: "local") + ":" + modelId
}

/** On-device sentence embeddings from a GGUF embedding model via llama.cpp. */
class LocalLlamaEmbedder(private val model: InstalledModel) : EmbeddingEngine, AutoCloseable {
    override val providerId = "local-embedding"
    override val capabilities = setOf(Capability.EMBEDDING)
    @Volatile override var dimensions: Int? = null
        private set
    override val status = EngineStatus(Tier.ON_DEVICE, Backend.CPU, Backend.CPU, model.memoryBytes)

    private val session by lazy { LlamaSession.open(model.path, null, model.contextTokens, embeddings = true) }

    override suspend fun embed(texts: List<String>, modelId: String, kind: EmbedKind): List<FloatArray> = withContext(Dispatchers.IO) {
        val prefix = if (kind == EmbedKind.QUERY) model.queryPrefix else model.documentPrefix
        texts.map { session.embed(prefix + it) }.also { r -> r.firstOrNull()?.let { dimensions = it.size } }
    }

    override fun close() = session.close()
}

@Singleton
class EmbeddingService @Inject constructor(
    private val installed: InstalledModels,
    private val registry: ProviderRegistry,
    private val settings: SettingsStore,
    private val scheduler: PriorityScheduler,
) {
    private val mutex = Mutex()
    private var local: LocalLlamaEmbedder? = null

    suspend fun choice(): EmbedderChoice? {
        val provider = settings.string(KEY_PROVIDER).first()
        val model = settings.string(KEY_MODEL).first()
        if (provider != null && model != null) return EmbedderChoice(provider, model)
        val localModel = installed.installed.value.firstOrNull { Capability.EMBEDDING in it.capabilities && it.id == model }
            ?: installed.installed.value.firstOrNull { Capability.EMBEDDING in it.capabilities }
        return localModel?.let { EmbedderChoice(null, it.id) }
    }

    suspend fun choose(choice: EmbedderChoice) {
        settings.setString(KEY_PROVIDER, choice.providerId)
        settings.setString(KEY_MODEL, choice.modelId)
    }

    /** Embeds in [WorkPriority.INDEXING] (documents) or [WorkPriority.INTERACTIVE_CHAT] (queries). */
    suspend fun embed(texts: List<String>, kind: EmbedKind): Pair<EmbedderChoice, List<FloatArray>> {
        val c = choice() ?: throw EngineUnavailableException("Install an embedding model (Models tab) or choose a remote embedder")
        val priority = if (kind == EmbedKind.QUERY) WorkPriority.INTERACTIVE_CHAT else WorkPriority.INDEXING
        val vectors = scheduler.run(priority) { engineFor(c).embed(texts, c.modelId, kind) }
        return c to vectors
    }

    private suspend fun engineFor(c: EmbedderChoice): EmbeddingEngine {
        if (!c.isLocal) {
            return registry.provider(c.providerId!!)?.embedding
                ?: throw EngineUnavailableException("Embedding provider ${c.providerId} is not available")
        }
        return mutex.withLock {
            local?.takeIf { currentId == c.modelId } ?: run {
                local?.close()
                val m = installed.installed.value.firstOrNull { it.id == c.modelId }
                    ?: throw EngineUnavailableException("Embedding model ${c.modelId} is not installed")
                LocalLlamaEmbedder(m).also { local = it; currentId = m.id }
            }
        }
    }

    private var currentId: String? = null

    /** Frees the local embedder (memory pressure). */
    suspend fun release() = mutex.withLock {
        local?.close()
        local = null
        currentId = null
    }

    private companion object {
        const val KEY_PROVIDER = "embed_provider"
        const val KEY_MODEL = "embed_model"
    }
}
