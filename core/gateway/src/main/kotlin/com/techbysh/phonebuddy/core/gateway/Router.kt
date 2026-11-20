package com.techbysh.phonebuddy.core.gateway

import com.techbysh.phonebuddy.core.model.Capability
import com.techbysh.phonebuddy.core.model.ConversationPolicy
import com.techbysh.phonebuddy.core.model.DeviceState
import com.techbysh.phonebuddy.core.model.DeviceTier
import com.techbysh.phonebuddy.core.model.Health
import com.techbysh.phonebuddy.core.model.ModelDescriptor
import com.techbysh.phonebuddy.core.model.NetworkQuality
import com.techbysh.phonebuddy.core.model.Tier
import com.techbysh.phonebuddy.core.model.UserPolicy

enum class TaskKind {
    CHAT, SUMMARIZE_REWRITE, LONG_REASONING, CODING, RESEARCH, TOOL_HEAVY,
    IMAGE_DRAFT, IMAGE_HIGH_QUALITY, IMAGE_EDIT,
}

data class Candidate(
    val model: ModelDescriptor,
    val health: Health = Health.UNKNOWN,
    /** Local model currently resident in memory. */
    val loaded: Boolean = false,
)

data class RouteRequest(
    val kind: TaskKind,
    val promptTokens: Int,
    val needsVision: Boolean = false,
    val needsTools: Boolean = false,
    /** Further hard requirements, e.g. STRUCTURED_OUTPUT for the planner or IMAGE_EDIT. */
    val requires: Set<Capability> = emptySet(),
    val conversation: ConversationPolicy = ConversationPolicy(),
    /** Explicit user pick for this turn; wins over every soft preference. */
    val userOverrideModelId: String? = null,
    /** Re-route after a low-confidence/failed answer from this model. */
    val escalateFromModelId: String? = null,
)

data class RouteContext(
    val policy: UserPolicy,
    val device: DeviceState,
    val deviceTier: DeviceTier,
    /** Resident-model budget in bytes (default 30% of RAM, see MemoryBudget). */
    val localMemoryBudgetBytes: Long,
    val candidates: List<Candidate>,
)

sealed interface RouteDecision {
    data class Selected(
        val model: ModelDescriptor,
        val reasons: List<String>,
        val alternatives: List<ModelDescriptor>,
    ) : RouteDecision

    data class Blocked(val reason: String) : RouteDecision
}

/**
 * Pure policy engine: no I/O, deterministic, unit-tested. Hard rules (privacy, offline, cost cap,
 * capability, health, memory) filter; soft preferences (task, device stress, quality) order.
 */
class Router {

    fun route(request: RouteRequest, ctx: RouteContext): RouteDecision {
        val reasons = mutableListOf<String>()
        val required = buildSet {
            add(if (request.kind.isImage) Capability.IMAGE_GEN else Capability.TEXT)
            if (request.needsVision) add(Capability.VISION)
            if (request.needsTools) add(Capability.TOOLS)
            addAll(request.requires)
        }

        val allowedTiers = allowedTiers(request, ctx, reasons)
        if (allowedTiers.isEmpty()) return RouteDecision.Blocked(reasons.joinToString("; "))

        val eligible = ctx.candidates.filter { c ->
            c.model.capabilities.containsAll(required) &&
                c.health != Health.DOWN &&
                c.model.tier in allowedTiers &&
                fitsContext(c.model, request) &&
                fitsMemory(c, ctx)
        }

        request.userOverrideModelId?.let { id ->
            val pick = eligible.firstOrNull { it.model.id == id }
                ?: return RouteDecision.Blocked(explainIneligible(id, request, ctx, allowedTiers, required))
            return RouteDecision.Selected(pick.model, listOf("Chosen by you"), emptyList())
        }

        val pinned = request.conversation.pinnedModelId
        if (pinned != null && !request.conversation.allowSwitching && request.escalateFromModelId == null) {
            val pick = eligible.firstOrNull { it.model.id == pinned }
                ?: return RouteDecision.Blocked(
                    "This conversation is pinned to $pinned, which is not available now. " +
                        explainIneligible(pinned, request, ctx, allowedTiers, required) +
                        " Allow switching to continue with another model.",
                )
            return RouteDecision.Selected(pick.model, listOf("Pinned for this conversation"), emptyList())
        }

        var pool = eligible
        request.escalateFromModelId?.let { from ->
            val base = ctx.candidates.firstOrNull { it.model.id == from }?.model
            pool = pool.filter { it.model.id != from && (base == null || it.model.quality > base.quality) }
            reasons += "Escalating from $from"
            if (pool.isEmpty()) return RouteDecision.Blocked("No stronger model is available to escalate to")
        }
        if (pool.isEmpty()) {
            // Say why tiers were excluded (offline, privacy lock, cost cap), not just that nothing is left.
            val why = reasons.joinToString("; ").let { if (it.isEmpty()) "" else "$it. " }
            return RouteDecision.Blocked(
                why + "No ${required.joinToString("+") { it.name.lowercase() }} model is available in " +
                    allowedTiers.joinToString { it.label } + ". Install a model or add a provider.",
            )
        }

        val stressed = ctx.device.isHot || ctx.device.isBatteryLow || ctx.device.lowMemory
        if (ctx.device.isHot) reasons += "Device is hot"
        if (ctx.device.isBatteryLow) reasons += "Battery below 20%"
        if (ctx.device.lowMemory) reasons += "Low memory"

        val order = tierOrder(request, ctx, stressed, reasons)
        val sorted = pool.sortedWith(
            compareBy<Candidate> { order.indexOf(it.model.tier) }
                .thenComparator { a, b -> compareWithinTier(a, b, stressed) },
        )
        val best = sorted.first()
        reasons += "Running on ${best.model.tier.label}: ${best.model.displayName}"
        return RouteDecision.Selected(best.model, reasons, sorted.drop(1).map { it.model })
    }

    private fun allowedTiers(request: RouteRequest, ctx: RouteContext, reasons: MutableList<String>): Set<Tier> {
        val tiers = Tier.entries.toMutableSet()
        if (ctx.policy.offlineOnly || ctx.device.network == NetworkQuality.OFFLINE) {
            tiers.retainAll(setOf(Tier.ON_DEVICE))
            reasons += if (ctx.policy.offlineOnly) "Offline mode is on" else "No network"
        }
        if (request.conversation.privacyLocked || ctx.policy.privacyLockAll) {
            if (tiers.remove(Tier.CLOUD)) reasons += "Privacy lock: cloud blocked"
        }
        val cap = ctx.policy.cloudCostCapCents
        if (cap != null && ctx.policy.spentThisMonthCents >= cap && tiers.remove(Tier.CLOUD)) {
            reasons += "Cloud cost cap reached"
        }
        return tiers
    }

    private fun fitsContext(m: ModelDescriptor, r: RouteRequest) =
        m.contextTokens >= r.promptTokens + RESPONSE_RESERVE_TOKENS

    private fun fitsMemory(c: Candidate, ctx: RouteContext): Boolean {
        if (c.model.tier != Tier.ON_DEVICE || c.loaded) return true
        val budget = if (ctx.policy.allowLargeResidentModels) ctx.device.totalRamBytes else ctx.localMemoryBudgetBytes
        return c.model.memoryBytes <= budget && c.model.memoryBytes <= ctx.device.availableRamBytes
    }

    private fun tierOrder(r: RouteRequest, ctx: RouteContext, stressed: Boolean, reasons: MutableList<String>): List<Tier> {
        val local = listOf(Tier.ON_DEVICE, Tier.PERSONAL, Tier.CLOUD)
        val remote = listOf(Tier.PERSONAL, Tier.CLOUD, Tier.ON_DEVICE)
        val heavy = r.kind in HEAVY_TASKS || r.promptTokens > LOCAL_PROMPT_LIMIT_TOKENS
        return when {
            r.escalateFromModelId != null -> remote
            heavy -> remote.also { reasons += "Heavy task: prefer personal compute, then cloud" }
            ctx.deviceTier == DeviceTier.LOW -> remote.also { reasons += "Low-tier device: prefer remote" }
            stressed -> remote.also { reasons += "Offloading to protect the device" }
            else -> local
        }
    }

    /** Within a tier: stressed → smallest; otherwise best quality, then already-loaded, then healthy. */
    private fun compareWithinTier(a: Candidate, b: Candidate, stressed: Boolean): Int {
        if (stressed && a.model.tier == Tier.ON_DEVICE) {
            a.model.memoryBytes.compareTo(b.model.memoryBytes).let { if (it != 0) return it }
        }
        b.model.quality.compareTo(a.model.quality).let { if (it != 0) return it }
        b.loaded.compareTo(a.loaded).let { if (it != 0) return it }
        return healthRank(a.health).compareTo(healthRank(b.health))
    }

    private fun healthRank(h: Health) = when (h) {
        Health.OK -> 0; Health.UNKNOWN -> 1; Health.DEGRADED -> 2; Health.DOWN -> 3
    }

    private fun explainIneligible(
        id: String, r: RouteRequest, ctx: RouteContext, tiers: Set<Tier>, required: Set<Capability>,
    ): String {
        val c = ctx.candidates.firstOrNull { it.model.id == id } ?: return "Model $id is not installed or configured."
        return when {
            c.model.tier !in tiers -> "${c.model.displayName} runs on ${c.model.tier.label}, which is blocked by your settings."
            !c.model.capabilities.containsAll(required) ->
                "${c.model.displayName} lacks ${(required - c.model.capabilities).joinToString { it.name.lowercase() }}."
            c.health == Health.DOWN -> "${c.model.displayName} is unreachable."
            !fitsContext(c.model, r) -> "The conversation is too long for ${c.model.displayName}'s context window."
            !fitsMemory(c, ctx) -> "${c.model.displayName} does not fit in available memory."
            else -> "${c.model.displayName} is unavailable."
        }
    }

    companion object {
        const val RESPONSE_RESERVE_TOKENS = 512
        const val LOCAL_PROMPT_LIMIT_TOKENS = 3000
        private val HEAVY_TASKS = setOf(
            TaskKind.LONG_REASONING, TaskKind.CODING, TaskKind.RESEARCH, TaskKind.TOOL_HEAVY,
            TaskKind.IMAGE_HIGH_QUALITY, TaskKind.IMAGE_EDIT,
        )
    }
}

val TaskKind.isImage get() = this == TaskKind.IMAGE_DRAFT || this == TaskKind.IMAGE_HIGH_QUALITY || this == TaskKind.IMAGE_EDIT

/** Cheap keyword heuristic for the default task kind; the user can always override. */
object TaskClassifier {
    private val coding = Regex("""```|\b(code|function|kotlin|python|bug|stack ?trace|compile|regex|sql)\b""", RegexOption.IGNORE_CASE)
    private val reasoning = Regex("""\b(prove|step[- ]by[- ]step|analy[sz]e|compare|plan|research|derive|explain why)\b""", RegexOption.IGNORE_CASE)
    private val rewrite = Regex("""^\s*(summari[sz]e|rewrite|rephrase|translate|fix grammar|shorten|tl;?dr)""", RegexOption.IGNORE_CASE)

    fun classify(prompt: String): TaskKind = when {
        rewrite.containsMatchIn(prompt) -> TaskKind.SUMMARIZE_REWRITE
        coding.containsMatchIn(prompt) -> TaskKind.CODING
        reasoning.containsMatchIn(prompt) || prompt.length > 4000 -> TaskKind.LONG_REASONING
        else -> TaskKind.CHAT
    }
}
