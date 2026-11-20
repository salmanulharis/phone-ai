package com.techbysh.phonebuddy.engine.litertlm

import android.content.Context
import android.os.Debug
import android.util.Log
import com.google.ai.edge.litertlm.Content
import com.google.ai.edge.litertlm.Contents
import com.google.ai.edge.litertlm.Conversation
import com.google.ai.edge.litertlm.ConversationConfig
import com.google.ai.edge.litertlm.Engine
import com.google.ai.edge.litertlm.EngineConfig
import com.google.ai.edge.litertlm.ExperimentalApi
import com.google.ai.edge.litertlm.ExperimentalFlags
import com.google.ai.edge.litertlm.Message
import com.google.ai.edge.litertlm.SamplerConfig
import com.google.ai.edge.litertlm.ThinkingConfig
import com.techbysh.phonebuddy.core.gateway.DeviceStateSource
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
import com.techbysh.phonebuddy.core.model.Tier
import com.techbysh.phonebuddy.core.model.Usage
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import javax.inject.Inject
import com.google.ai.edge.litertlm.Backend as LtBackend

class LiteRtLmProviderFactory @Inject constructor(
    @ApplicationContext private val context: Context,
    private val installed: InstalledModels,
    private val device: DeviceStateSource,
) : ProviderFactory {
    override fun supports(config: ProviderConfig) = config.kind == ProviderKind.LITERT_LM
    override fun create(config: ProviderConfig): Provider = LiteRtLmProvider(config, context, installed, device)
}

/**
 * On-device text/vision engine on LiteRT-LM. Requests GPU when OpenCL was verified working and
 * falls back to CPU if GPU initialisation throws. The LiteRT-LM Kotlin API exposes no
 * "backend in use" getter, so the reported backend is the one whose `initialize()` succeeded.
 */
class LiteRtLmProvider(
    override val config: ProviderConfig,
    private val context: Context,
    private val installed: InstalledModels,
    private val device: DeviceStateSource,
) : Provider, VisionTextEngine {

    override val providerId get() = config.id
    override val capabilities = setOf(Capability.TEXT, Capability.VISION)
    override val text get() = this

    @Volatile override var status: EngineStatus? = null
        private set

    private val lock = Mutex()
    private var engine: Engine? = null
    private var loadedSpec: ModelSpec? = null
    private var conversation: Conversation? = null
    /** History the cached [conversation] already contains (including the model's last reply). */
    private var conversationHistory: List<ChatMessage> = emptyList()
    private var conversationParams: com.techbysh.phonebuddy.core.model.SamplingParams? = null

    override suspend fun listModels(): List<ModelDescriptor> =
        installed.installed.value.filter { it.format == ModelFormat.LITERTLM }.map {
            ModelDescriptor(
                id = it.id, providerId = config.id, displayName = it.displayName, tier = Tier.ON_DEVICE,
                capabilities = it.capabilities, quality = it.quality, contextTokens = it.contextTokens,
                memoryBytes = it.memoryBytes,
            )
        }

    override suspend fun healthCheck() = ProviderHealth(Health.OK)

    override fun modelSpec(modelId: String): ModelSpec {
        val m = installed.installed.value.firstOrNull { it.id == modelId }
            ?: throw EngineUnavailableException("Model $modelId is not installed")
        val gpu = device.profile.value?.openClWorks == true
        return ModelSpec(
            modelId = modelId, path = m.path,
            preferredBackend = if (gpu) Backend.GPU else Backend.CPU,
            contextTokens = m.contextTokens, visionEnabled = Capability.VISION in m.capabilities,
        )
    }

    @OptIn(ExperimentalApi::class)
    override suspend fun load(spec: ModelSpec) = lock.withLock {
        if (engine != null && loadedSpec == spec) return@withLock
        closeLocked()
        withContext(Dispatchers.IO) {
            val path = spec.path ?: throw EngineUnavailableException("No model path")
            ExperimentalFlags.enableBenchmark = true
            val pssBefore = Debug.getPss()
            val attempts = if (spec.preferredBackend == Backend.GPU) listOf(Backend.GPU, Backend.CPU) else listOf(Backend.CPU)
            var lastError: Throwable? = null
            var gpuNote: String? = null
            for (b in attempts) {
                val cfg = EngineConfig(
                    modelPath = path,
                    backend = b.toLiteRt(),
                    visionBackend = if (spec.visionEnabled) b.toLiteRt() else null,
                    maxNumTokens = spec.contextTokens,
                    cacheDir = context.cacheDir.path,
                )
                val e = Engine(cfg)
                try {
                    e.initialize()
                    engine = e
                    loadedSpec = spec
                    val mem = (Debug.getPss() - pssBefore).coerceAtLeast(0) * 1024L
                    status = EngineStatus(Tier.ON_DEVICE, spec.preferredBackend, b, mem, gpuNote)
                    Log.i(TAG, "Loaded ${spec.modelId}: requested=${spec.preferredBackend} actual=$b pssDelta=${mem shr 20}MiB")
                    return@withContext
                } catch (t: Throwable) {
                    if (t is CancellationException) throw t
                    runCatching { e.close() }
                    lastError = t
                    if (b == Backend.GPU) {
                        gpuNote = "GPU init failed (${t.javaClass.simpleName}); fell back to CPU"
                        Log.w(TAG, gpuNote)
                    }
                }
            }
            throw EngineUnavailableException("Could not load ${spec.modelId}: ${lastError?.message}", lastError)
        }
    }

    override suspend fun unload() = lock.withLock { closeLocked() }

    private fun closeLocked() {
        conversation?.let { runCatching { it.close() } }
        conversation = null
        conversationHistory = emptyList()
        engine?.let { runCatching { it.close() } }
        engine = null
        loadedSpec = null
    }

    override fun cancel() {
        conversation?.let { runCatching { it.cancelProcess() } }
    }

    @OptIn(ExperimentalApi::class)
    override fun stream(request: ChatRequest): Flow<TextEvent> = flow {
        val last = request.messages.lastOrNull { it.role == Role.USER } ?: throw IllegalArgumentException("No user message")
        val conv = lock.withLock { conversationFor(request) }
        val start = System.nanoTime()
        var first = 0L
        val reply = StringBuilder()
        try {
            conv.sendMessageAsync(
                Message.user(contentsOf(last)),
                maxOutputToken = request.params.maxTokens,
                thinkingConfig = ThinkingConfig(enableThinking = request.params.thinking),
            ).collect { m ->
                // Reasoning models stream their thoughts in channels and the answer in contents.
                val thought = m.channels.values.joinToString("")
                val piece = textOf(m)
                if ((thought.isNotEmpty() || piece.isNotEmpty()) && first == 0L) first = System.nanoTime()
                if (thought.isNotEmpty()) emit(TextEvent.Reasoning(thought))
                if (piece.isNotEmpty()) {
                    reply.append(piece)
                    emit(TextEvent.Token(piece))
                }
            }
        } catch (e: CancellationException) {
            runCatching { conv.cancelProcess() }
            lock.withLock { invalidateConversation(conv) }
            throw e
        } catch (e: Exception) {
            lock.withLock { invalidateConversation(conv) }
            throw e
        }
        lock.withLock {
            if (conversation === conv) conversationHistory = request.messages + ChatMessage.text(Role.ASSISTANT, reply.toString())
        }
        val end = System.nanoTime()
        val bench = runCatching { conv.getBenchmarkInfo() }.getOrNull()
        val usage = Usage(
            promptTokens = bench?.lastPrefillTokenCount,
            completionTokens = bench?.lastDecodeTokenCount,
            timeToFirstTokenMs = if (first > 0) (first - start) / 1_000_000 else null,
            tokensPerSecond = bench?.lastDecodeTokensPerSecond,
            totalMs = (end - start) / 1_000_000,
        )
        emit(TextEvent.Stats(usage, status ?: EngineStatus(Tier.ON_DEVICE, Backend.UNKNOWN, Backend.UNKNOWN)))
    }.flowOn(Dispatchers.IO)

    /**
     * Reuses the live conversation when [request] extends exactly what it already holds (saves a
     * full prefill per turn); otherwise rebuilds it from history. Caller holds [lock].
     */
    private fun conversationFor(request: ChatRequest): Conversation {
        val e = engine ?: throw EngineUnavailableException("No model loaded")
        val history = request.messages
        val cached = conversation
        if (cached != null && cached.isAlive && conversationParams == request.params &&
            history.size == conversationHistory.size + 1 && sameTurns(history.dropLast(1), conversationHistory)
        ) return cached

        invalidateConversation(cached)
        val prior = history.dropLast(1)
        val system = prior.filter { it.role == Role.SYSTEM }.joinToString("\n") { it.text }
        val initial = prior.filter { it.role == Role.USER || it.role == Role.ASSISTANT }.map {
            if (it.role == Role.USER) Message.user(contentsOf(it)) else Message.model(Contents.of(it.text))
        }
        val p = request.params
        val conv = e.createConversation(
            ConversationConfig(
                systemInstruction = system.takeIf { it.isNotBlank() }?.let { Contents.of(it) },
                initialMessages = initial,
                samplerConfig = SamplerConfig(
                    topK = p.topK, topP = p.topP.toDouble(), temperature = p.temperature.toDouble(), seed = (p.seed ?: 0L).toInt(),
                ),
            ),
        )
        conversation = conv
        conversationParams = p
        conversationHistory = prior
        return conv
    }

    private fun invalidateConversation(conv: Conversation?) {
        if (conv == null) return
        runCatching { conv.close() }
        if (conversation === conv) {
            conversation = null
            conversationHistory = emptyList()
        }
    }

    private fun sameTurns(a: List<ChatMessage>, b: List<ChatMessage>) =
        a.size == b.size && a.indices.all { a[it].role == b[it].role && a[it].text == b[it].text && a[it].hasImages == b[it].hasImages }

    private fun contentsOf(m: ChatMessage): Contents = Contents.of(
        m.parts.map { p ->
            when (p) {
                is Part.Text -> Content.Text(p.text)
                is Part.Image -> Content.ImageBytes(p.bytes)
            }
        },
    )

    private fun textOf(m: Message): String =
        m.contents.contents.filterIsInstance<Content.Text>().joinToString("") { it.text }

    private fun Backend.toLiteRt(): LtBackend = when (this) {
        Backend.GPU -> LtBackend.GPU()
        Backend.NPU -> LtBackend.NPU(context.applicationInfo.nativeLibraryDir)
        else -> LtBackend.CPU()
    }

    override fun close() {
        cancel()
    }

    companion object {
        private const val TAG = "LiteRtLm"
    }
}
