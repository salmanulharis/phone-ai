package com.techbysh.phonebuddy.core.gateway

import com.techbysh.phonebuddy.core.model.ChatMessage
import com.techbysh.phonebuddy.core.model.ChatRequest
import com.techbysh.phonebuddy.core.model.EngineStatus
import com.techbysh.phonebuddy.core.model.ModelDescriptor
import com.techbysh.phonebuddy.core.model.SamplingParams
import com.techbysh.phonebuddy.core.model.StructuredOutput
import com.techbysh.phonebuddy.core.model.TextEvent
import com.techbysh.phonebuddy.core.model.Tier
import com.techbysh.phonebuddy.core.model.Usage
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow

sealed interface ChatEvent {
    data class Routed(val model: ModelDescriptor, val reasons: List<String>) : ChatEvent
    data class Token(val text: String) : ChatEvent
    data class Reasoning(val text: String) : ChatEvent
    data class ToolCall(val id: String, val name: String, val argumentsJson: String) : ChatEvent
    data class Completed(val model: ModelDescriptor, val usage: Usage, val status: EngineStatus) : ChatEvent
    data class Failed(val message: String, val canEscalate: Boolean) : ChatEvent
    data class Blocked(val reason: String) : ChatEvent
}

/**
 * Runs one assistant turn: route → (load local model) → stream. On an engine error before any
 * token was produced it falls back once to the next eligible model, when the conversation allows.
 */
class ChatOrchestrator(
    private val router: Router,
    private val registry: ProviderRegistry,
    private val residency: Residency,
    private val scheduler: PriorityScheduler,
    private val policy: PolicySource,
    private val device: DeviceStateSource,
    private val log: (String) -> Unit = {},
) {
    private val _lastCompleted = MutableStateFlow<ChatEvent.Completed?>(null)

    /** Most recent finished turn (model, usage, actual backend) for the performance panel. */
    val lastCompleted: StateFlow<ChatEvent.Completed?> = _lastCompleted.asStateFlow()

    fun send(
        history: List<ChatMessage>,
        route: RouteRequest,
        params: SamplingParams = SamplingParams(),
        format: StructuredOutput? = null,
    ): Flow<ChatEvent> = flow {
        val decision = router.route(route, context())
        if (decision is RouteDecision.Blocked) {
            emit(ChatEvent.Blocked(decision.reason))
            return@flow
        }
        decision as RouteDecision.Selected
        val canSwitch = route.userOverrideModelId == null &&
            (route.conversation.pinnedModelId == null || route.conversation.allowSwitching)
        val attempts = listOf(decision.model) + if (canSwitch) decision.alternatives.take(1) else emptyList()

        for ((i, model) in attempts.withIndex()) {
            val reasons = if (i == 0) decision.reasons else listOf("Fallback after an error on ${attempts[0].displayName}")
            emit(ChatEvent.Routed(model, reasons))
            val outcome = runOn(model, history, params, format)
            if (outcome == null) return@flow
            val last = i == attempts.lastIndex
            if (outcome.producedOutput || last) {
                emit(ChatEvent.Failed(outcome.message, canEscalate = canSwitch && decision.alternatives.isNotEmpty()))
                return@flow
            }
        }
    }

    private class Failure(val message: String, val producedOutput: Boolean)

    /** Returns null on success, or the failure. */
    private suspend fun FlowCollector<ChatEvent>.runOn(
        model: ModelDescriptor,
        history: List<ChatMessage>,
        params: SamplingParams,
        format: StructuredOutput?,
    ): Failure? {
        val provider = registry.providerForModel(model.id)
            ?: return Failure("Provider for ${model.displayName} is gone", false)
        val engine = provider.text ?: return Failure("${provider.config.name} has no text engine", false)
        var produced = false
        return try {
            scheduler.run(WorkPriority.INTERACTIVE_CHAT) {
                if (model.tier == Tier.ON_DEVICE) residency.ensureLoaded(provider.modelSpec(model.id), engine)
                engine.stream(ChatRequest(model.id, history, params, responseFormat = format)).collect { e ->
                    when (e) {
                        is TextEvent.Token -> { produced = true; emit(ChatEvent.Token(e.text)) }
                        is TextEvent.Reasoning -> { produced = true; emit(ChatEvent.Reasoning(e.text)) }
                        is TextEvent.ToolCall -> { produced = true; emit(ChatEvent.ToolCall(e.id, e.name, e.argumentsJson)) }
                        is TextEvent.Stats -> {
                            recordSpend(provider, e.usage)
                            val done = ChatEvent.Completed(model, e.usage, e.status)
                            _lastCompleted.value = done
                            emit(done)
                        }
                    }
                }
            }
            null
        } catch (e: CancellationException) {
            engine.cancel()
            throw e
        } catch (e: Exception) {
            log("Engine error on ${model.id}: ${e.javaClass.simpleName}")
            Failure(e.message ?: e.javaClass.simpleName, produced)
        }
    }

    private suspend fun recordSpend(provider: Provider, usage: Usage) {
        val price = provider.config.centsPerMillionTokens
        if (provider.config.tier != Tier.CLOUD || price <= 0) return
        val tokens = (usage.promptTokens ?: 0) + (usage.completionTokens ?: 0)
        val cents = ((tokens.toLong() * price + 999_999) / 1_000_000).toInt()
        if (cents > 0) policy.recordCloudSpend(cents)
    }

    fun context(): RouteContext {
        val profile = device.profile.value
        return RouteContext(
            policy = policy.policy.value,
            device = device.state.value,
            deviceTier = profile?.deviceTier ?: com.techbysh.phonebuddy.core.model.DeviceTier.MID,
            localMemoryBudgetBytes = device.residentBudgetBytes(),
            candidates = registry.candidates.value,
        )
    }
}
