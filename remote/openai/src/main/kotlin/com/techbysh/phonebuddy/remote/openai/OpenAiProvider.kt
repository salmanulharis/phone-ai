package com.techbysh.phonebuddy.remote.openai

import com.techbysh.phonebuddy.core.gateway.EmbedKind
import com.techbysh.phonebuddy.core.gateway.EmbeddingEngine
import com.techbysh.phonebuddy.core.gateway.ModelSpec
import com.techbysh.phonebuddy.core.gateway.Provider
import com.techbysh.phonebuddy.core.gateway.ProviderFactory
import com.techbysh.phonebuddy.core.gateway.SecretSource
import com.techbysh.phonebuddy.core.gateway.SttEngine
import com.techbysh.phonebuddy.core.gateway.TtsEngine
import com.techbysh.phonebuddy.core.gateway.VisionTextEngine
import com.techbysh.phonebuddy.core.model.Backend
import com.techbysh.phonebuddy.core.model.Capability
import com.techbysh.phonebuddy.core.model.ChatRequest
import com.techbysh.phonebuddy.core.model.EngineStatus
import com.techbysh.phonebuddy.core.model.Health
import com.techbysh.phonebuddy.core.model.ModelDescriptor
import com.techbysh.phonebuddy.core.model.ProviderConfig
import com.techbysh.phonebuddy.core.model.ProviderHealth
import com.techbysh.phonebuddy.core.model.ProviderKind
import com.techbysh.phonebuddy.core.model.TextEvent
import com.techbysh.phonebuddy.core.model.ThinkSplitter
import com.techbysh.phonebuddy.core.model.Usage
import com.techbysh.phonebuddy.core.network.SecureHttp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

class OpenAiProviderFactory @Inject constructor(private val secrets: SecretSource) : ProviderFactory {
    override fun supports(config: ProviderConfig) = config.kind == ProviderKind.OPENAI_COMPATIBLE
    override fun create(config: ProviderConfig): Provider = OpenAiProvider(config, SecureHttp.clientFor(config), secrets)
}

/**
 * Adapter for any server speaking the OpenAI REST dialect (`/v1/chat/completions`, `/v1/models`,
 * `/v1/embeddings`, `/v1/audio/transcriptions`, `/v1/audio/speech`): OpenAI, Ollama, llama.cpp server, vLLM, LM Studio, OpenRouter…
 * [ProviderConfig.baseUrl] is the API root, e.g. `http://192.168.1.10:11434/v1`.
 */
class OpenAiProvider(
    override val config: ProviderConfig,
    private val http: OkHttpClient,
    private val secrets: SecretSource,
) : Provider, VisionTextEngine, EmbeddingEngine, SttEngine, TtsEngine {

    private val root: HttpUrl = config.baseUrl.trimEnd('/').toHttpUrl()
    private val inFlight = ConcurrentHashMap.newKeySet<Call>()
    private val jsonType = "application/json".toMediaType()

    override val providerId get() = config.id
    override val capabilities = setOf(
        Capability.TEXT, Capability.VISION, Capability.TOOLS, Capability.EMBEDDING, Capability.STT, Capability.TTS,
        Capability.STRUCTURED_OUTPUT,
    )
    @Volatile override var status: EngineStatus? = null
        private set
    @Volatile override var dimensions: Int? = null
        private set

    override val text get() = this
    override val embedding get() = this
    override val stt get() = this
    override val tts get() = this

    override fun modelSpec(modelId: String) = ModelSpec(modelId, preferredBackend = Backend.REMOTE)

    private fun url(path: String) = root.newBuilder().addPathSegments(path).build()

    private suspend fun request(path: String) = Request.Builder().url(url(path)).apply {
        config.apiKeyAlias?.let { alias -> secrets.secret(alias)?.let { header("Authorization", "Bearer $it") } }
    }

    // ---------- Provider ----------

    override suspend fun listModels(): List<ModelDescriptor> {
        val ids = (runCatching { OpenAiWire.parseModelIds(get("models")) }.getOrDefault(emptyList()) + config.extraModels)
            .distinct()
        return ids.map { id ->
            ModelDescriptor(
                id = id,
                providerId = config.id,
                displayName = "$id · ${config.name}",
                tier = config.tier,
                capabilities = OpenAiWire.capabilitiesFor(id),
                quality = OpenAiWire.qualityFor(id, config.tier),
                contextTokens = DEFAULT_REMOTE_CONTEXT,
            )
        }
    }

    override suspend fun healthCheck(): ProviderHealth {
        val start = System.nanoTime()
        return try {
            get("models")
            ProviderHealth(Health.OK, (System.nanoTime() - start) / 1_000_000)
        } catch (e: IOException) {
            ProviderHealth(Health.DOWN, message = e.message)
        }
    }

    override fun close() {
        cancel()
    }

    // ---------- Text ----------

    override suspend fun load(spec: ModelSpec) = Unit // Remote: nothing to load.
    override suspend fun unload() = Unit

    override fun cancel() {
        inFlight.forEach { it.cancel() }
    }

    override fun stream(request: ChatRequest): Flow<TextEvent> = callbackFlow {
        val body = OpenAiWire.chatBody(request, stream = true).toString().toRequestBody(jsonType)
        val call = http.newCall(request("chat/completions").header("Accept", "text/event-stream").post(body).build())
        inFlight += call
        val job = launch(Dispatchers.IO) {
            val start = System.nanoTime()
            var firstTokenAt = 0L
            var promptTokens: Int? = null
            var completionTokens: Int? = null
            val tools = sortedMapOf<Int, Triple<String?, String?, StringBuilder>>()
            val splitter = ThinkSplitter() // some servers inline <think> blocks in content
            try {
                call.execute().use { resp ->
                    if (!resp.isSuccessful) throw IOException(OpenAiWire.errorMessage(resp.code, resp.body.string()))
                    val source = resp.body.source()
                    while (true) {
                        val line = source.readUtf8Line() ?: break
                        if (!line.startsWith("data:")) continue
                        val data = line.removePrefix("data:").trim()
                        if (data == "[DONE]") break
                        if (data.isEmpty()) continue
                        val chunk = OpenAiWire.parseChunk(data)
                        chunk.error?.let { throw IOException(it) }
                        chunk.reasoning?.takeIf { it.isNotEmpty() }?.let {
                            if (firstTokenAt == 0L) firstTokenAt = System.nanoTime()
                            send(TextEvent.Reasoning(it))
                        }
                        chunk.content?.takeIf { it.isNotEmpty() }?.let {
                            if (firstTokenAt == 0L) firstTokenAt = System.nanoTime()
                            splitter.feed(it).forEach { e -> send(e) }
                        }
                        for (d in chunk.toolDeltas) {
                            val cur = tools.getOrPut(d.index) { Triple(null, null, StringBuilder()) }
                            tools[d.index] = Triple(d.id ?: cur.first, d.name ?: cur.second, cur.third.append(d.arguments.orEmpty()))
                        }
                        chunk.promptTokens?.let { promptTokens = it }
                        chunk.completionTokens?.let { completionTokens = it }
                    }
                }
                splitter.finish().forEach { send(it) }
                tools.forEach { (i, t) -> send(TextEvent.ToolCall(t.first ?: "call_$i", t.second.orEmpty(), t.third.toString())) }
                val end = System.nanoTime()
                val genSeconds = if (firstTokenAt > 0) (end - firstTokenAt) / 1e9 else 0.0
                val usage = Usage(
                    promptTokens = promptTokens,
                    completionTokens = completionTokens,
                    timeToFirstTokenMs = if (firstTokenAt > 0) (firstTokenAt - start) / 1_000_000 else null,
                    tokensPerSecond = completionTokens?.takeIf { genSeconds > 0.05 }?.let { it / genSeconds },
                    totalMs = (end - start) / 1_000_000,
                )
                val st = EngineStatus(config.tier, Backend.REMOTE, Backend.REMOTE)
                status = st
                send(TextEvent.Stats(usage, st))
                close()
            } catch (e: Exception) {
                close(e)
            }
        }
        awaitClose {
            call.cancel()
            job.cancel()
            inFlight -= call
        }
    }

    // ---------- Embeddings ----------

    override suspend fun embed(texts: List<String>, modelId: String, kind: EmbedKind): List<FloatArray> {
        if (texts.isEmpty()) return emptyList()
        val body = buildJsonObject {
            put("model", modelId)
            put("input", buildJsonArray { texts.forEach { add(kotlinx.serialization.json.JsonPrimitive(it)) } })
        }
        val result = OpenAiWire.parseEmbeddings(post("embeddings", body.toString()))
        dimensions = result.firstOrNull()?.size
        return result
    }

    // ---------- Speech ----------

    override suspend fun transcribe(audio: ByteArray, mimeType: String, language: String?): String {
        val ext = when {
            "wav" in mimeType -> "wav"; "mp4" in mimeType || "m4a" in mimeType -> "m4a"; "ogg" in mimeType -> "ogg"; else -> "bin"
        }
        val form = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("model", config.sttModel ?: "whisper-1")
            .addFormDataPart("file", "audio.$ext", audio.toRequestBody(mimeType.toMediaType()))
            .apply { language?.let { addFormDataPart("language", it) } }
            .build()
        return OpenAiWire.parseTranscript(execute(request("audio/transcriptions").post(form).build()).string())
    }

    override suspend fun speak(text: String, voice: String?): ByteArray {
        val body = buildJsonObject {
            put("model", config.ttsModel ?: "tts-1"); put("input", text); put("voice", voice ?: "alloy"); put("response_format", "wav")
        }
        return execute(request("audio/speech").post(body.toString().toRequestBody(jsonType)).build()).bytes()
    }

    override fun stopSpeaking() = Unit // Playback is owned by the caller.

    // ---------- HTTP helpers ----------

    private suspend fun get(path: String): String = execute(request(path).get().build()).string()

    private suspend fun post(path: String, json: String): String =
        execute(request(path).post(json.toRequestBody(jsonType)).build()).string()

    private class Body(private val bytes: ByteArray) {
        fun string() = bytes.decodeToString()
        fun bytes() = bytes
    }

    private suspend fun execute(req: Request): Body = withContext(Dispatchers.IO) {
        val call = http.newCall(req)
        inFlight += call
        try {
            suspendCancellableCoroutine { cont ->
                cont.invokeOnCancellation { call.cancel() }
                call.enqueue(object : Callback {
                    override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)
                    override fun onResponse(call: Call, response: Response) {
                        response.use {
                            val bytes = try { it.body.bytes() } catch (e: IOException) { cont.resumeWithException(e); return }
                            if (it.isSuccessful) cont.resume(Body(bytes))
                            else cont.resumeWithException(IOException(OpenAiWire.errorMessage(it.code, bytes.decodeToString())))
                        }
                    }
                })
            }
        } finally {
            inFlight -= call
        }
    }

    companion object {
        const val DEFAULT_REMOTE_CONTEXT = 32_768
    }
}
