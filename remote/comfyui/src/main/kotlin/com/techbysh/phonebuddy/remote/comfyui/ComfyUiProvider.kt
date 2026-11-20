package com.techbysh.phonebuddy.remote.comfyui

import com.techbysh.phonebuddy.core.gateway.EngineReport
import com.techbysh.phonebuddy.core.gateway.ImageEngine
import com.techbysh.phonebuddy.core.gateway.Provider
import com.techbysh.phonebuddy.core.gateway.ProviderFactory
import com.techbysh.phonebuddy.core.gateway.SecretSource
import com.techbysh.phonebuddy.core.model.Backend
import com.techbysh.phonebuddy.core.model.Capability
import com.techbysh.phonebuddy.core.model.EngineStatus
import com.techbysh.phonebuddy.core.model.Health
import com.techbysh.phonebuddy.core.model.ImageEvent
import com.techbysh.phonebuddy.core.model.ImageMode
import com.techbysh.phonebuddy.core.model.JobSpec
import com.techbysh.phonebuddy.core.model.ModelDescriptor
import com.techbysh.phonebuddy.core.model.ProviderConfig
import com.techbysh.phonebuddy.core.model.ProviderHealth
import com.techbysh.phonebuddy.core.model.ProviderKind
import com.techbysh.phonebuddy.core.model.QualityTier
import com.techbysh.phonebuddy.core.network.SecureHttp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString
import java.io.IOException
import java.util.Locale
import java.util.UUID
import javax.inject.Inject
import kotlin.random.Random

class ComfyUiProviderFactory @Inject constructor(private val secrets: SecretSource) : ProviderFactory {
    override fun supports(config: ProviderConfig) = config.kind == ProviderKind.COMFYUI
    override fun create(config: ProviderConfig): Provider = ComfyUiProvider(config, SecureHttp.clientFor(config), secrets)
}

/**
 * ComfyUI server adapter. Discovers what the server has (nodes, model files, VRAM) and offers
 * checkpoint workflows plus vetted templates ([ComfyTemplates]) that pass validation. Queues
 * API-format graphs on `/prompt` with a client-chosen prompt id, follows progress and previews on
 * `/ws`, checks `/api/jobs/{id}` (or `/history` on older servers) when the socket is quiet, and
 * cancels through `/api/jobs/{id}/cancel` (or the legacy queue delete + targeted interrupt).
 */
class ComfyUiProvider(
    override val config: ProviderConfig,
    private val http: OkHttpClient,
    private val secrets: SecretSource,
    private val clock: () -> Long = System::currentTimeMillis,
) : Provider, ImageEngine {

    private val root: HttpUrl = config.baseUrl.trimEnd('/').toHttpUrl()
    private val clientId = UUID.randomUUID().toString()
    private val json = ComfyJson.json
    @Volatile private var currentPromptId: String? = null

    override val providerId get() = config.id
    override val capabilities = setOf(Capability.IMAGE_GEN, Capability.UPSCALE, Capability.IMAGE_EDIT, Capability.TEXT_MASK)
    @Volatile override var status: EngineStatus? = null
        private set
    override val image get() = this

    /** What the server offers; cached for [DISCOVERY_TTL_MS] (new server files appear within that time). */
    internal data class Discovery(
        val at: Long,
        val checkpoints: List<String>,
        val upscalers: List<String>,
        val stats: ComfyJson.SystemStats?,
        val templates: List<ComfyTemplates.Status>,
    ) {
        fun template(id: String) = templates.firstOrNull { it.template.id == id && it.available }
    }

    private val discoveryLock = Mutex()
    @Volatile private var discovery: Discovery? = null

    private fun url(path: String, query: Map<String, String> = emptyMap()) =
        root.newBuilder().addPathSegments(path).apply { query.forEach { (k, v) -> addQueryParameter(k, v) } }.build()

    /** Last Authorization value read from the Keystore, for the non-suspending cancel path. Never logged. */
    @Volatile private var authHeader: String? = null

    private suspend fun req(url: HttpUrl) = Request.Builder().url(url).apply {
        authHeader = config.apiKeyAlias?.let { a -> secrets.secret(a)?.let { "Bearer $it" } }
        authHeader?.let { header("Authorization", it) }
    }

    private fun quickReq(url: HttpUrl) = Request.Builder().url(url).apply { authHeader?.let { header("Authorization", it) } }

    internal suspend fun discover(): Discovery = discoveryLock.withLock {
        discovery?.takeIf { clock() - it.at < DISCOVERY_TTL_MS }?.let { return@withLock it }
        val stats = runCatching { ComfyJson.systemStats(getString(url("system_stats"))) }.getOrNull()
        val allCheckpoints = nodeOptions("CheckpointLoaderSimple", "ckpt_name")
        val files = buildMap {
            put("checkpoints", allCheckpoints)
            ComfyTemplates.all.flatMap { t -> t.models.map { it.folder } }.distinct().filter { it != "checkpoints" }
                .forEach { folder -> put(folder, modelFiles(folder)) }
        }
        val nodes = ComfyTemplates.all.flatMap { it.nodes }.toSet().filter { hasNode(it) }.toSet()
        Discovery(
            at = clock(),
            checkpoints = allCheckpoints.filterNot(ComfyTemplates::isAuxiliaryCheckpoint),
            upscalers = nodeOptions("UpscaleModelLoader", "model_name"),
            stats = stats,
            templates = ComfyTemplates.all.map { ComfyTemplates.status(it, nodes, files, stats?.vramTotalGb) },
        ).also { discovery = it }
    }

    override suspend fun listModels(): List<ModelDescriptor> {
        val d = discover() // cached: the registry polls every minute
        val ckptCaps = buildSet {
            add(Capability.IMAGE_GEN)
            if (d.upscalers.isNotEmpty()) add(Capability.UPSCALE)
            if (d.template(ComfyTemplates.SAM3_MASK) != null) add(Capability.TEXT_MASK)
        }
        val templates = d.templates.filter { it.available && Capability.IMAGE_GEN in it.template.capabilities }.map { st ->
            ModelDescriptor(
                id = "comfy:${config.id}:$TEMPLATE_PREFIX${st.template.id}",
                providerId = config.id,
                displayName = "${st.template.title} · ${config.name}",
                tier = config.tier,
                capabilities = st.template.capabilities,
                quality = QualityTier.LARGE,
                contextTokens = Int.MAX_VALUE,
            )
        }
        val checkpoints = d.checkpoints.map { ckpt ->
            ModelDescriptor(
                id = "comfy:${config.id}:$ckpt",
                providerId = config.id,
                displayName = "$ckpt · ${config.name}",
                tier = config.tier,
                capabilities = ckptCaps,
                quality = if (Regex("(?i)xl|sd3|flux").containsMatchIn(ckpt)) QualityTier.LARGE else QualityTier.MEDIUM,
                contextTokens = Int.MAX_VALUE,
            )
        }
        return templates + checkpoints
    }

    override suspend fun healthCheck(): ProviderHealth {
        val t = System.nanoTime()
        return try {
            getString(url("system_stats"))
            ProviderHealth(Health.OK, (System.nanoTime() - t) / 1_000_000)
        } catch (e: IOException) {
            ProviderHealth(Health.DOWN, message = e.message)
        }
    }

    override suspend fun report(): EngineReport {
        val d = discover()
        val gpu = d.stats?.let { s ->
            val vram = s.vramTotalGb?.let { String.format(Locale.US, " · %.1f GB VRAM (%.1f GB free)", it, s.vramFreeGb ?: 0.0) }.orEmpty()
            "GPU: ${s.deviceName ?: "unknown device"}$vram" + s.comfyVersion?.let { " · ComfyUI $it" }.orEmpty()
        } ?: "GPU: unknown (/system_stats unavailable)"
        val lines = listOf(gpu, "Checkpoints: ${d.checkpoints.size} · upscalers: ${d.upscalers.size}") +
            d.templates.map { st -> if (st.available) "✓ ${st.template.title}" else "✗ ${st.template.title}: ${st.reason}" }
        return EngineReport(config.name, lines)
    }

    override suspend fun freeServerMemory() {
        val body = buildJsonObject { put("unload_models", true); put("free_memory", true) }.toString()
        postString(url("free"), body.toRequestBody(JSON))
    }

    /** Model files in a folder (`/models/{folder}`); empty if the folder or endpoint is unknown. */
    private suspend fun modelFiles(folder: String): List<String> =
        runCatching { ComfyJson.stringArray(getString(url("models/$folder"))) }.getOrDefault(emptyList())

    private suspend fun hasNode(node: String): Boolean = runCatching {
        (json.parseToJsonElement(getString(url("object_info/$node"))) as? JsonObject)?.containsKey(node) == true
    }.getOrDefault(false)

    /** Allowed values of a combo input, from /object_info/{node}; empty if the node is missing. */
    private suspend fun nodeOptions(node: String, input: String): List<String> = runCatching {
        ComfyJson.comboOptions(json.parseToJsonElement(getString(url("object_info/$node"))).jsonObject, node, input)
    }.getOrDefault(emptyList())

    override fun cancel() {
        val id = currentPromptId ?: return
        currentPromptId = null
        // Jobs API on current servers; on 404/405 or a network error use the legacy endpoints.
        http.newCall(quickReq(url("api/jobs/$id/cancel")).post(ByteArray(0).toRequestBody(JSON)).build())
            .enqueue(object : okhttp3.Callback {
                override fun onFailure(call: okhttp3.Call, e: IOException) = legacyCancel(id)
                override fun onResponse(call: okhttp3.Call, response: Response) {
                    if (!response.use { it.isSuccessful }) legacyCancel(id)
                }
            })
    }

    /** Drops [id] from the queue if pending; interrupts it only if it is the one running. */
    private fun legacyCancel(id: String) {
        val del = buildJsonObject { put("delete", buildJsonArray { add(JsonPrimitive(id)) }) }.toString()
        http.newCall(quickReq(url("queue")).post(del.toRequestBody(JSON)).build()).enqueue(Ignore)
        val interrupt = buildJsonObject { put("prompt_id", id) }.toString()
        http.newCall(quickReq(url("interrupt")).post(interrupt.toRequestBody(JSON)).build()).enqueue(Ignore)
    }

    override fun submit(spec: JobSpec): Flow<ImageEvent> = callbackFlow {
        spec.validate()?.let { throw IllegalArgumentException(it) }
        val events = Channel<WsEvent>(Channel.UNLIMITED)
        // ComfyUI itself has no auth, but a reverse proxy in front of it may: send the token on the socket too.
        val socket = http.newWebSocket(
            req(root.newBuilder().addPathSegment("ws").addQueryParameter("clientId", clientId).build()).build(),
            Listener(events),
        )
        val job = launch(Dispatchers.IO) {
            try {
                val seed = if (spec.seed < 0) Random.nextLong(0, 1L shl 48) else spec.seed
                val workflow = workflowFor(spec, seed)
                val clientPromptId = UUID.randomUUID().toString()
                currentPromptId = clientPromptId // set before queueing, so a cancel can never miss the job
                val promptId = queuePrompt(workflow, clientPromptId)
                currentPromptId = promptId
                send(ImageEvent.Queued(0))
                followUntilDone(promptId, events) { send(it) }
                val png = fetchResult(promptId)
                val st = EngineStatus(config.tier, Backend.REMOTE, Backend.REMOTE, note = spec.modelId.substringAfter("comfy:${config.id}:", ""))
                status = st
                currentPromptId = null
                send(ImageEvent.Result(png, seed, st))
                close()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                close(e)
            }
        }
        awaitClose {
            if (currentPromptId != null) cancel()
            job.cancel()
            socket.close(1000, null)
        }
    }

    /** The graph for [JobSpec.modelId]: a template ("…:tpl:id") or a checkpoint workflow. */
    private suspend fun workflowFor(spec: JobSpec, seed: Long): JsonObject {
        val d = discover()
        val rest = spec.modelId.substringAfter("comfy:${config.id}:", "")
        if (rest.startsWith(TEMPLATE_PREFIX)) {
            val id = rest.removePrefix(TEMPLATE_PREFIX)
            val st = d.template(id) ?: throw IOException("Template $id is not available on ${config.name}")
            require(spec.mode in st.template.modes) { "${st.template.title} cannot do ${spec.mode.name.lowercase()}" }
            return when (id) {
                ComfyTemplates.FLUX2_KLEIN -> ComfyTemplates.flux2(spec, st.files!!, spec.initImage?.let { upload(it, "init") }, seed)
                else -> throw IOException("Unknown template $id")
            }
        }
        val textMask = spec.mode == ImageMode.INPAINT && spec.mask == null
        val inputs = Workflows.Inputs(
            checkpoint = rest.ifEmpty { d.checkpoints.firstOrNull() ?: throw IOException("No checkpoints installed on the ComfyUI server") },
            initImageName = spec.initImage?.let { upload(it, "init") },
            maskImageName = spec.mask?.let { upload(it, "mask") },
            upscaleModel = if (spec.mode == ImageMode.UPSCALE) d.upscalers.firstOrNull() else null,
            samCheckpoint = if (textMask) d.template(ComfyTemplates.SAM3_MASK)?.files?.get("sam") else null,
            seed = seed,
        )
        return Workflows.build(spec, inputs)
    }

    /** Consumes socket events for [promptId]; asks the server directly when the socket is quiet or closed. */
    private suspend fun followUntilDone(promptId: String, events: Channel<WsEvent>, emit: suspend (ImageEvent) -> Unit) {
        var socketAlive = true
        while (true) {
            val e = if (socketAlive) withTimeoutOrNull(POLL_INTERVAL_MS) { events.receive() } else null
            when (e) {
                is WsEvent.Text -> {
                    val msg = ComfyJson.parseWs(e.text) ?: continue
                    if (msg.promptId != null && msg.promptId != promptId) continue
                    when (msg.type) {
                        "progress" -> emit(ImageEvent.Progress(msg.value ?: 0, msg.max ?: 0))
                        "execution_error" -> throw IOException("ComfyUI error: ${msg.error ?: "execution failed"}")
                        "execution_interrupted" -> throw CancellationException("Interrupted on server")
                        "executing" -> if (msg.nodeIsNull && msg.promptId == promptId) return
                        "execution_success" -> if (msg.promptId == promptId) return
                    }
                }
                is WsEvent.Preview -> emit(ImageEvent.Preview(e.image))
                WsEvent.Closed -> socketAlive = false
                null -> {
                    if (!socketAlive) delay(POLL_INTERVAL_MS)
                    if (finished(promptId)) return
                }
            }
        }
    }

    /** `/api/jobs/{id}` on current servers, else `/history`. Throws on failure or server-side cancel. */
    private suspend fun finished(promptId: String): Boolean {
        when (val job = runCatching { ComfyJson.jobStatus(getString(url("api/jobs/$promptId"))) }.getOrNull()) {
            null -> Unit
            else -> when (job.status) {
                "completed" -> return true
                "failed" -> throw IOException("ComfyUI error: ${job.error ?: "execution failed"}")
                "cancelled" -> throw CancellationException("Cancelled on server")
                "pending", "in_progress" -> return false
            }
        }
        return historyStatus(promptId) != null
    }

    /** Null while pending; throws if the server reports an error. */
    private suspend fun historyStatus(promptId: String): JsonObject? {
        val all = json.parseToJsonElement(getString(url("history/$promptId"))).jsonObject
        val entry = all[promptId] as? JsonObject ?: return null
        val st = entry["status"] as? JsonObject
        if ((st?.get("status_str") as? JsonPrimitive)?.contentOrNull == "error") throw IOException("ComfyUI reported an error")
        return entry.takeIf { (it["outputs"] as? JsonObject)?.isNotEmpty() == true }
    }

    private suspend fun fetchResult(promptId: String): ByteArray {
        val entry = historyStatus(promptId) ?: throw IOException("Result missing from history")
        val img = ComfyJson.firstOutputImage(entry, Workflows.SAVE_NODE) ?: throw IOException("Workflow produced no image")
        return getBytes(url("view", mapOf("filename" to img.filename, "subfolder" to img.subfolder, "type" to img.type)))
    }

    /** Queues with our own prompt id; returns the id the server uses (older servers assign their own). */
    private suspend fun queuePrompt(workflow: JsonObject, promptId: String): String {
        val body = buildJsonObject { put("prompt", workflow); put("client_id", clientId); put("prompt_id", promptId) }.toString()
        val resp = json.parseToJsonElement(postString(url("prompt"), body.toRequestBody(JSON))).jsonObject
        (resp["node_errors"] as? JsonObject)?.takeIf { it.isNotEmpty() }?.let { throw IOException("Workflow rejected: ${it.keys}") }
        return (resp["prompt_id"] as? JsonPrimitive)?.contentOrNull ?: throw IOException("No prompt_id in response")
    }

    private suspend fun upload(bytes: ByteArray, tag: String): String {
        val form = MultipartBody.Builder().setType(MultipartBody.FORM)
            .addFormDataPart("image", "pb_${tag}_${UUID.randomUUID()}.png", bytes.toRequestBody("image/png".toMediaType()))
            .addFormDataPart("type", "input")
            .addFormDataPart("overwrite", "true")
            .build()
        val resp = json.parseToJsonElement(postString(url("upload/image"), form)).jsonObject
        val name = (resp["name"] as? JsonPrimitive)?.contentOrNull ?: throw IOException("Upload failed")
        val sub = (resp["subfolder"] as? JsonPrimitive)?.contentOrNull.orEmpty()
        return if (sub.isEmpty()) name else "$sub/$name"
    }

    private suspend fun getString(u: HttpUrl) = call(req(u).get().build()).decodeToString()
    private suspend fun getBytes(u: HttpUrl) = call(req(u).get().build())
    private suspend fun postString(u: HttpUrl, body: okhttp3.RequestBody) = call(req(u).post(body).build()).decodeToString()

    private suspend fun call(r: Request): ByteArray = withContext(Dispatchers.IO) {
        val c = http.newCall(r)
        try {
            c.execute().use { resp ->
                val bytes = resp.body.bytes()
                if (!resp.isSuccessful) throw IOException("HTTP ${resp.code}: ${bytes.decodeToString().take(300)}")
                bytes
            }
        } catch (e: CancellationException) {
            withContext(NonCancellable) { c.cancel() }
            throw e
        }
    }

    private sealed interface WsEvent {
        data class Text(val text: String) : WsEvent
        class Preview(val image: ByteArray) : WsEvent
        data object Closed : WsEvent
    }

    private class Listener(private val out: Channel<WsEvent>) : WebSocketListener() {
        override fun onMessage(webSocket: WebSocket, text: String) { out.trySend(WsEvent.Text(text)) }
        override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
            ComfyJson.previewImage(bytes.toByteArray())?.let { out.trySend(WsEvent.Preview(it)) }
        }
        override fun onClosed(webSocket: WebSocket, code: Int, reason: String) { out.trySend(WsEvent.Closed) }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) { out.trySend(WsEvent.Closed) }
    }

    private object Ignore : okhttp3.Callback {
        override fun onFailure(call: okhttp3.Call, e: IOException) = Unit
        override fun onResponse(call: okhttp3.Call, response: Response) = response.close()
    }

    companion object {
        private val JSON = "application/json".toMediaType()
        const val POLL_INTERVAL_MS = 1_500L
        const val DISCOVERY_TTL_MS = 2 * 60_000L
        const val TEMPLATE_PREFIX = "tpl:"
    }
}
