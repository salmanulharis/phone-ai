package com.techbysh.phonebuddy.engine.llamacpp

import android.os.Debug
import android.util.Log
import com.techbysh.phonebuddy.core.gateway.EngineUnavailableException
import com.techbysh.phonebuddy.core.gateway.InstalledModels
import com.techbysh.phonebuddy.core.gateway.ModelFormat
import com.techbysh.phonebuddy.core.gateway.ModelSpec
import com.techbysh.phonebuddy.core.gateway.Provider
import com.techbysh.phonebuddy.core.gateway.ProviderFactory
import com.techbysh.phonebuddy.core.gateway.VisionTextEngine
import com.techbysh.phonebuddy.core.model.Backend
import com.techbysh.phonebuddy.core.model.Capability
import com.techbysh.phonebuddy.core.model.ChatMessage
import com.techbysh.phonebuddy.core.model.ChatRequest
import com.techbysh.phonebuddy.core.model.EngineStatus
import com.techbysh.phonebuddy.core.model.Health
import com.techbysh.phonebuddy.core.model.ModelDescriptor
import com.techbysh.phonebuddy.core.model.Part
import com.techbysh.phonebuddy.core.model.ProviderConfig
import com.techbysh.phonebuddy.core.model.ProviderHealth
import com.techbysh.phonebuddy.core.model.ProviderKind
import com.techbysh.phonebuddy.core.model.Role
import com.techbysh.phonebuddy.core.model.TextEvent
import com.techbysh.phonebuddy.core.model.ThinkSplitter
import com.techbysh.phonebuddy.core.model.Tier
import com.techbysh.phonebuddy.core.model.Usage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import kotlin.random.Random

class LlamaProviderFactory @Inject constructor(private val installed: InstalledModels) : ProviderFactory {
    override fun supports(config: ProviderConfig) = config.kind == ProviderKind.LLAMA_CPP
    override fun create(config: ProviderConfig): Provider = LlamaProvider(config, installed)
}

/**
 * Secondary on-device engine: GGUF models through llama.cpp (CPU; OpenCL only when built with
 * -Ppb.llama.opencl=true). Vision via mtmd when the model ships an mmproj file.
 */
class LlamaProvider(
    override val config: ProviderConfig,
    private val installed: InstalledModels,
) : Provider, VisionTextEngine {

    override val providerId get() = config.id
    override val capabilities = setOf(Capability.TEXT, Capability.VISION, Capability.STRUCTURED_OUTPUT)
    override val text get() = this

    @Volatile override var status: EngineStatus? = null
        private set

    private val lock = Mutex()
    @Volatile private var session: LlamaSession? = null
    private var loaded: ModelSpec? = null
    private var mmprojLoaded = false

    override suspend fun listModels(): List<ModelDescriptor> =
        installed.installed.value.filter { it.format == ModelFormat.GGUF && Capability.TEXT in it.capabilities }.map {
            ModelDescriptor(
                id = it.id, providerId = config.id, displayName = it.displayName, tier = Tier.ON_DEVICE,
                capabilities = it.capabilities + Capability.STRUCTURED_OUTPUT, quality = it.quality, contextTokens = it.contextTokens, memoryBytes = it.memoryBytes,
            )
        }

    override suspend fun healthCheck() = ProviderHealth(Health.OK)

    override fun modelSpec(modelId: String): ModelSpec {
        val m = installed.installed.value.firstOrNull { it.id == modelId } ?: throw EngineUnavailableException("Model $modelId is not installed")
        return ModelSpec(modelId, m.path, Backend.CPU, m.contextTokens, visionEnabled = m.mmprojPath != null)
    }

    override suspend fun load(spec: ModelSpec): Unit = lock.withLock {
        if (session != null && loaded == spec) return@withLock
        closeLocked()
        withContext(Dispatchers.IO) {
            val path = spec.path ?: throw EngineUnavailableException("No model path")
            val mmproj = if (spec.visionEnabled) installed.installed.value.firstOrNull { it.id == spec.modelId }?.mmprojPath else null
            val pss = Debug.getPss()
            val s = try {
                LlamaSession.open(path, mmproj, spec.contextTokens, embeddings = false)
            } catch (e: IllegalStateException) {
                throw EngineUnavailableException(e.message ?: "llama.cpp load failed", e)
            }
            session = s
            loaded = spec
            mmprojLoaded = s.hasVision
            val mem = (Debug.getPss() - pss).coerceAtLeast(0) * 1024L
            status = EngineStatus(Tier.ON_DEVICE, Backend.CPU, Backend.CPU, mem, if (mmproj != null && !s.hasVision) "Vision projector failed to load" else null)
            Log.i(TAG, "Loaded ${spec.modelId} (vision=${s.hasVision}) pssDelta=${mem shr 20}MiB")
        }
    }

    override suspend fun unload() = lock.withLock { closeLocked() }

    private fun closeLocked() {
        session?.close()
        session = null
        loaded = null
    }

    override fun cancel() {
        session?.cancel()
    }

    override fun stream(request: ChatRequest): Flow<TextEvent> = callbackFlow {
        val s = session ?: throw EngineUnavailableException("No model loaded")
        val images = request.messages.lastOrNull { it.role == Role.USER }?.parts?.filterIsInstance<Part.Image>().orEmpty()
        if (images.isNotEmpty() && !mmprojLoaded) throw EngineUnavailableException("This model cannot read images")
        val base = buildPrompt(s, request.messages, imagesInLastTurn = images.size)
        // llama_chat_apply_template cannot pass enable_thinking=false; do what such templates do
        // in that case and pre-fill an empty think block so the model answers directly.
        val prompt = if (!request.params.thinking && s.templateSupportsThinking) "$base<think>\n\n</think>\n\n" else base
        val p = request.params
        val job = launch(Dispatchers.IO) {
            val start = System.nanoTime()
            var first = 0L
            val splitter = ThinkSplitter()
            try {
                val stats = s.generate(
                    prompt, images.map { it.bytes }, p.maxTokens, p.temperature, p.topP, p.topK,
                    (p.seed ?: Random.nextLong()).toInt(), request.responseFormat?.grammar,
                ) { bytes ->
                    if (first == 0L) first = System.nanoTime()
                    // Blocking send keeps native generation in lock-step with the collector;
                    // a closed channel (collector cancelled) stops generation.
                    try {
                        runBlocking { splitter.feed(bytes.decodeToString()).forEach { send(it) } }
                        true
                    } catch (e: Exception) {
                        false
                    }
                }
                splitter.finish().forEach { send(it) }
                val decodeSec = stats.decodeMicros / 1e6
                val usage = Usage(
                    promptTokens = stats.promptTokens,
                    completionTokens = stats.generatedTokens,
                    timeToFirstTokenMs = if (first > 0) (first - start) / 1_000_000 else null,
                    tokensPerSecond = if (decodeSec > 0.05) stats.generatedTokens / decodeSec else null,
                    totalMs = (System.nanoTime() - start) / 1_000_000,
                )
                send(TextEvent.Stats(usage, status ?: EngineStatus(Tier.ON_DEVICE, Backend.CPU, Backend.CPU)))
                close()
            } catch (e: Exception) {
                close(e)
            }
        }
        awaitClose {
            s.cancel()
            job.cancel()
        }
    }

    /** Applies the model's chat template (falls back to ChatML); images get media markers in the last user turn. */
    private fun buildPrompt(s: LlamaSession, messages: List<ChatMessage>, imagesInLastTurn: Int): String {
        val marker = if (imagesInLastTurn > 0) LlamaNative.nativeMediaMarker() else ""
        val lastUser = messages.indexOfLast { it.role == Role.USER }
        val roles = messages.map { roleName(it.role) }.toTypedArray()
        val contents = messages.mapIndexed { i, m ->
            if (i == lastUser && imagesInLastTurn > 0) marker.repeat(imagesInLastTurn) + "\n" + m.text
            else m.text + if (m.hasImages) " [image omitted]" else ""
        }.toTypedArray()
        return s.formatChat(roles, contents) ?: chatMl(roles, contents)
    }

    private fun roleName(r: Role) = when (r) {
        Role.SYSTEM -> "system"; Role.USER -> "user"; Role.ASSISTANT -> "assistant"; Role.TOOL -> "tool"
    }

    override fun close() {
        session?.close()
        session = null
    }

    companion object {
        private const val TAG = "LlamaProvider"

        fun chatMl(roles: Array<String>, contents: Array<String>): String = buildString {
            roles.indices.forEach { append("<|im_start|>").append(roles[it]).append('\n').append(contents[it]).append("<|im_end|>\n") }
            append("<|im_start|>assistant\n")
        }
    }
}
