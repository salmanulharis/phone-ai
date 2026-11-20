package com.techbysh.phonebuddy.feature.chat

import android.util.Log
import com.techbysh.phonebuddy.core.gateway.ChatEvent
import com.techbysh.phonebuddy.core.gateway.ChatOrchestrator
import com.techbysh.phonebuddy.core.gateway.PolicySource
import com.techbysh.phonebuddy.core.gateway.RouteRequest
import com.techbysh.phonebuddy.core.gateway.TaskClassifier
import com.techbysh.phonebuddy.core.gateway.TaskKind
import com.techbysh.phonebuddy.core.model.ChatMessage
import com.techbysh.phonebuddy.core.model.ConversationPolicy
import com.techbysh.phonebuddy.core.model.EngineStatus
import com.techbysh.phonebuddy.core.model.PromptFilter
import com.techbysh.phonebuddy.core.model.ModelDescriptor
import com.techbysh.phonebuddy.core.model.Part
import com.techbysh.phonebuddy.core.model.Role
import com.techbysh.phonebuddy.core.model.SamplingParams
import com.techbysh.phonebuddy.core.model.Usage
import com.techbysh.phonebuddy.core.model.estimateTokens
import com.techbysh.phonebuddy.core.storage.AppScope
import com.techbysh.phonebuddy.core.storage.ConversationDao
import com.techbysh.phonebuddy.core.storage.ConversationEntity
import com.techbysh.phonebuddy.core.storage.EncryptedFiles
import com.techbysh.phonebuddy.core.storage.MessageDao
import com.techbysh.phonebuddy.core.storage.MessageEntity
import com.techbysh.phonebuddy.feature.knowledge.Citation
import com.techbysh.phonebuddy.feature.knowledge.KnowledgeService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.first
import com.techbysh.phonebuddy.feature.image.ImageIntent
import com.techbysh.phonebuddy.feature.image.ImageJobService
import com.techbysh.phonebuddy.feature.image.ImageStudio
import com.techbysh.phonebuddy.feature.image.StudioState
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/** Live state of an in-flight answer, shown before it is persisted. */
data class StreamingTurn(
    val messageId: String,
    val text: String = "",
    val reasoning: String = "",
    val model: ModelDescriptor? = null,
    val reasons: List<String> = emptyList(),
)

/**
 * Owns conversations: persists messages (encrypted DB + encrypted image blobs), adds RAG context,
 * runs the orchestrator in the app scope (so generation survives leaving the screen) and records
 * where every answer ran.
 */
@Singleton
class ChatService @Inject constructor(
    private val conversations: ConversationDao,
    private val messages: MessageDao,
    private val files: EncryptedFiles,
    private val orchestrator: ChatOrchestrator,
    private val knowledge: KnowledgeService,
    private val studio: ImageStudio,
    private val imageJobs: ImageJobService,
    private val policy: PolicySource,
    @AppScope private val scope: CoroutineScope,
) {
    private val jobs = ConcurrentHashMap<String, Job>()
    private val _streaming = MutableStateFlow<Map<String, StreamingTurn>>(emptyMap())
    val streaming: StateFlow<Map<String, StreamingTurn>> = _streaming.asStateFlow()

    val all = conversations.observeAll()
    fun observe(id: String) = conversations.observe(id)
    fun observeMessages(id: String) = messages.observe(id)

    suspend fun create(): String {
        val now = System.currentTimeMillis()
        val id = UUID.randomUUID().toString()
        conversations.upsert(ConversationEntity(id, "New chat", now, now))
        return id
    }

    suspend fun update(c: ConversationEntity) = conversations.upsert(c.copy(updatedAt = System.currentTimeMillis()))

    suspend fun delete(id: String) {
        cancel(id)
        messages.list(id).flatMap { it.imagePaths }.forEach { files.delete(it) }
        conversations.delete(id)
    }

    suspend fun image(name: String) = files.read(name)

    fun isBusy(conversationId: String) = jobs[conversationId]?.isActive == true

    fun cancel(conversationId: String) {
        jobs.remove(conversationId)?.cancel()
    }

    /** Adds the user's message and starts an answer. */
    suspend fun send(conversationId: String, text: String, images: List<Pair<String, ByteArray>>, overrideModelId: String?) {
        require(text.isNotBlank() || images.isNotEmpty()) { "Message is empty" }
        check(!isBusy(conversationId)) { "Wait for the current answer or stop it first" }
        PromptFilter.alwaysRefused(text)?.let { throw IllegalArgumentException(it) }
        val names = images.map { files.write(it.second) }
        val now = System.currentTimeMillis()
        messages.upsert(MessageEntity(id = UUID.randomUUID().toString(), conversationId = conversationId, role = Role.USER.name, text = text, imagePaths = names, createdAt = now))
        conversations.get(conversationId)?.let { c ->
            if (c.title == "New chat" && text.isNotBlank()) conversations.upsert(c.copy(title = text.take(48), updatedAt = now))
            else conversations.touch(conversationId, now)
        }
        val imageRequest = if (images.isEmpty() && overrideModelId == null) ImageIntent.extract(text) else null
        if (imageRequest != null) draw(conversationId, imageRequest) else answer(conversationId, overrideModelId, escalateFrom = null)
    }

    /**
     * Chat's image tool: plans the request, queues it, and keeps one assistant message pointing at
     * the best image so far (it updates as checks and refinement run).
     */
    private fun draw(conversationId: String, request: String) {
        val messageId = UUID.randomUUID().toString()
        var sessionId: String? = null
        jobs[conversationId] = scope.launch {
            var msg = MessageEntity(id = messageId, conversationId = conversationId, role = Role.ASSISTANT.name, text = "Planning an image…", createdAt = System.currentTimeMillis())
            messages.upsert(msg)
            try {
                val sid = studio.planNow(request, null, null).also { sessionId = it }
                val planned = studio.session(sid) ?: return@launch
                val plan = planned.plan ?: return@launch
                val info = planned.planInfo
                msg = msg.copy(
                    text = "Image: ${plan.positivePrompt}",
                    modelName = info?.source?.let { "Planned by $it" },
                    tier = info?.tier?.name,
                    routeReasons = listOfNotNull(info?.let { "Plan in ${it.latencyMs} ms" }, info?.note).joinToString("\n").ifEmpty { null },
                )
                messages.upsert(msg)
                studio.generate(sid, check = studio.autoCheck(plan))
                // Mirror the session into the message until it settles (or is dismissed).
                studio.sessions.map { it[sid] }.first { s ->
                    if (s == null) return@first true
                    val checks = s.best?.verdict?.let { v -> " (passes ${v.passed}/${v.constraints.size} checks)" }.orEmpty()
                    val next = msg.copy(
                        imageJobId = s.bestJobId ?: msg.imageJobId,
                        text = "Image: ${plan.positivePrompt}$checks",
                        error = s.message.takeIf { s.state == StudioState.FAILED },
                    )
                    if (next != msg) { msg = next; messages.upsert(msg) }
                    !s.busy
                }
            } catch (e: CancellationException) {
                sessionId?.let(studio::cancel)
                withContext(NonCancellable) { if (msg.imageJobId == null) messages.upsert(msg.copy(error = "Stopped")) }
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Image request failed: ${e.javaClass.simpleName}")
                messages.upsert(msg.copy(error = e.message ?: e.javaClass.simpleName))
            } finally {
                jobs.remove(conversationId)
            }
            conversations.touch(conversationId, System.currentTimeMillis())
        }
    }

    fun imageJob(id: String) = imageJobs.jobs.map { list -> list.firstOrNull { it.id == id } }
    suspend fun imageResult(name: String) = imageJobs.result(name)

    /** Re-answers the last user turn with a stronger model, keeping the same conversation state. */
    fun escalate(conversationId: String, fromModelId: String) = answer(conversationId, null, escalateFrom = fromModelId)

    private fun answer(conversationId: String, overrideModelId: String?, escalateFrom: String?) {
        val messageId = UUID.randomUUID().toString()
        jobs[conversationId] = scope.launch {
            val conv = conversations.get(conversationId) ?: return@launch
            val stored = messages.list(conversationId).filter { it.error == null }
            val lastUser = stored.lastOrNull { it.role == Role.USER.name } ?: return@launch
            // Escalation re-answers the last user turn, so later assistant replies are not part of the context.
            val history = buildHistory(conv, stored.take(stored.indexOf(lastUser) + 1), lastUser)
            val context = if (conv.knowledgeEnabled) runCatching { knowledge.retrieve(lastUser.text) }.getOrNull() else null
            val withContext = if (context != null) {
                listOf(ChatMessage.text(Role.SYSTEM, context.prompt)) + history
            } else history

            val route = RouteRequest(
                kind = if (escalateFrom != null) TaskKind.LONG_REASONING else TaskClassifier.classify(lastUser.text),
                promptTokens = estimateTokens(withContext),
                needsVision = lastUser.imagePaths.isNotEmpty(),
                conversation = ConversationPolicy(conv.privacyLocked, conv.pinnedModelId, conv.allowSwitching),
                userOverrideModelId = overrideModelId,
                escalateFromModelId = escalateFrom,
            )
            _streaming.update { it + (conversationId to StreamingTurn(messageId)) }
            val text = StringBuilder()
            val reasoning = StringBuilder()
            var model: ModelDescriptor? = null
            var reasons = emptyList<String>()
            var usage: Usage? = null
            var status: EngineStatus? = null
            var error: String? = null
            try {
                orchestrator.send(withContext, route, SamplingParams(thinking = conv.thinking)).collect { e ->
                    when (e) {
                        is ChatEvent.Routed -> {
                            model = e.model; reasons = e.reasons; text.clear(); reasoning.clear()
                            _streaming.update { it + (conversationId to StreamingTurn(messageId, model = e.model, reasons = e.reasons)) }
                        }
                        is ChatEvent.Token -> {
                            text.append(e.text)
                            _streaming.update { m -> m + (conversationId to StreamingTurn(messageId, text.toString(), reasoning.toString(), model, reasons)) }
                        }
                        is ChatEvent.Reasoning -> {
                            reasoning.append(e.text)
                            _streaming.update { m -> m + (conversationId to StreamingTurn(messageId, text.toString(), reasoning.toString(), model, reasons)) }
                        }
                        is ChatEvent.ToolCall -> text.append("\n[tool call ${e.name}(${e.argumentsJson})]")
                        is ChatEvent.Completed -> {
                            usage = e.usage; status = e.status
                        }
                        is ChatEvent.Failed -> error = e.message
                        is ChatEvent.Blocked -> error = e.reason
                    }
                }
            } catch (e: CancellationException) {
                error = if (text.isEmpty()) "Stopped" else null
                withContext(NonCancellable) { persist(conversationId, messageId, text, reasoning, model, reasons, usage, status, error, context?.citations, stopped = true) }
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Turn failed: ${e.javaClass.simpleName}")
                error = e.message ?: e.javaClass.simpleName
            } finally {
                _streaming.update { it - conversationId }
                jobs.remove(conversationId)
            }
            persist(conversationId, messageId, text, reasoning, model, reasons, usage, status, error, context?.citations, stopped = false)
        }
    }

    private suspend fun persist(
        conversationId: String, messageId: String, text: StringBuilder, reasoning: StringBuilder, model: ModelDescriptor?, reasons: List<String>,
        usage: Usage?, status: EngineStatus?, error: String?, citations: List<Citation>?, stopped: Boolean,
    ) {
        if (text.isEmpty() && reasoning.isEmpty() && error == null) return
        messages.upsert(
            MessageEntity(
                id = messageId, conversationId = conversationId, role = Role.ASSISTANT.name,
                text = text.toString() + if (stopped && text.isNotEmpty()) " [stopped]" else "",
                reasoning = reasoning.toString().trim().ifEmpty { null },
                createdAt = System.currentTimeMillis(),
                modelId = model?.id, modelName = model?.displayName, tier = (status?.tier ?: model?.tier)?.name,
                backend = status?.actualBackend?.name, ttftMs = usage?.timeToFirstTokenMs, tokensPerSecond = usage?.tokensPerSecond,
                promptTokens = usage?.promptTokens, completionTokens = usage?.completionTokens,
                routeReasons = (reasons + listOfNotNull(status?.note)).joinToString("\n").ifEmpty { null },
                error = error,
                citationsJson = citations?.takeIf { it.isNotEmpty() }?.let { Json.encodeToString(ListSerializer(Citation.serializer()), it) },
            ),
        )
        conversations.touch(conversationId, System.currentTimeMillis())
    }

    /** History for the engine: system prompt + turns; image bytes only for the newest user turn. */
    private suspend fun buildHistory(conv: ConversationEntity, stored: List<MessageEntity>, lastUser: MessageEntity): List<ChatMessage> {
        val out = mutableListOf<ChatMessage>()
        val system = listOfNotNull(
            PromptFilter.CHAT_INSTRUCTION.takeIf { policy.policy.value.chatAdultFilter },
            conv.systemPrompt?.takeIf { it.isNotBlank() },
        )
        if (system.isNotEmpty()) out += ChatMessage.text(Role.SYSTEM, system.joinToString("\n\n"))
        for (m in stored) {
            val role = Role.valueOf(m.role)
            if (role == Role.SYSTEM) continue
            val parts = mutableListOf<Part>()
            if (m === lastUser) {
                m.imagePaths.forEach { n -> files.read(n)?.let { parts += Part.Image(sniffMime(it), it) } }
            } else if (m.imagePaths.isNotEmpty()) {
                parts += Part.Text("[${m.imagePaths.size} image(s) shared earlier]\n")
            }
            if (m.text.isNotEmpty()) parts += Part.Text(m.text.removeSuffix(" [stopped]"))
            if (parts.isNotEmpty()) out += ChatMessage(role, parts)
        }
        return out
    }

    companion object {
        private const val TAG = "ChatService"

        fun sniffMime(b: ByteArray): String = when {
            b.size > 3 && b[0] == 0x89.toByte() && b[1] == 'P'.code.toByte() -> "image/png"
            b.size > 2 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte() -> "image/jpeg"
            b.size > 11 && String(b, 8, 4) == "WEBP" -> "image/webp"
            else -> "image/jpeg"
        }
    }
}
