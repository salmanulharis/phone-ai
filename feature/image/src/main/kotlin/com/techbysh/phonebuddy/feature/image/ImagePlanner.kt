package com.techbysh.phonebuddy.feature.image

import android.util.Log
import com.techbysh.phonebuddy.core.gateway.ChatEvent
import com.techbysh.phonebuddy.core.gateway.ChatOrchestrator
import com.techbysh.phonebuddy.core.gateway.RouteRequest
import com.techbysh.phonebuddy.core.gateway.TaskKind
import com.techbysh.phonebuddy.core.model.Capability
import com.techbysh.phonebuddy.core.model.ChatMessage
import com.techbysh.phonebuddy.core.model.Role
import com.techbysh.phonebuddy.core.model.SamplingParams
import com.techbysh.phonebuddy.core.model.StructuredOutput
import com.techbysh.phonebuddy.core.model.Tier
import com.techbysh.phonebuddy.core.model.estimateTokens
import com.techbysh.phonebuddy.feature.image.plan.IntentPlan
import com.techbysh.phonebuddy.feature.image.plan.PlanParser
import com.techbysh.phonebuddy.feature.image.plan.RulePlanner
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import javax.inject.Inject
import javax.inject.Singleton

/** Where a plan came from: a model (and where it ran), or the built-in rules. */
data class PlanResult(
    val plan: IntentPlan,
    val source: String,
    val tier: Tier?,
    val latencyMs: Long,
    /** The model's JSON was valid without repair (always false for rules). */
    val strictJson: Boolean,
    /** Why the rules were used, if they were. */
    val note: String? = null,
)

/** Text the model returned for one structured request, plus where it ran. */
internal data class StructuredReply(val text: String, val modelName: String?, val tier: Tier?, val error: String?)

/**
 * Collects one structured reply. Prefers models with constrained decoding; when none is
 * eligible (e.g. only LiteRT-LM is installed) it asks any text model and relies on lenient parsing.
 */
internal suspend fun ChatOrchestrator.structured(
    messages: List<ChatMessage>, base: RouteRequest, params: SamplingParams, format: StructuredOutput,
): StructuredReply {
    var reply = collect(messages, base.copy(requires = base.requires + Capability.STRUCTURED_OUTPUT), params, format)
    if (reply.text.isEmpty() && reply.modelName == null) reply = collect(messages, base, params, format)
    return reply
}

private suspend fun ChatOrchestrator.collect(
    messages: List<ChatMessage>, route: RouteRequest, params: SamplingParams, format: StructuredOutput,
): StructuredReply {
    val text = StringBuilder()
    var name: String? = null
    var tier: Tier? = null
    var error: String? = null
    send(messages, route, params, format).collect { e ->
        when (e) {
            is ChatEvent.Routed -> { name = e.model.displayName; tier = e.model.tier; text.clear() }
            is ChatEvent.Token -> text.append(e.text)
            is ChatEvent.Failed -> error = e.message
            is ChatEvent.Blocked -> error = e.reason
            else -> Unit
        }
    }
    return StructuredReply(text.toString(), name, tier, error)
}

/**
 * Turns a free-form request into an [IntentPlan] with the routed text model (thinking off,
 * temperature 0 unless a variation is asked for, JSON-constrained where the engine supports it),
 * falling back to [RulePlanner].
 */
@Singleton
class ImagePlanner @Inject constructor(private val orchestrator: ChatOrchestrator) {

    /**
     * [modelId] pins the planner model (as a user pick); null lets the router choose. [variation] 0 is
     * the deterministic plan; n > 0 samples with seed n for a different take (the grammar still holds the shape).
     */
    suspend fun plan(request: String, hasImage: Boolean, hasMask: Boolean, modelId: String? = null, variation: Int = 0): PlanResult {
        val t0 = System.currentTimeMillis()
        fun rules(note: String) = PlanResult(RulePlanner.plan(request, hasImage, hasMask), RULES, null, System.currentTimeMillis() - t0, false, note)
        val messages = listOf(
            ChatMessage.text(Role.SYSTEM, SYSTEM_PROMPT),
            ChatMessage.text(Role.USER, userTurn(request, hasImage, hasMask)),
        )
        val reply = try {
            withTimeoutOrNull(TIMEOUT_MS) {
                orchestrator.structured(
                    messages, RouteRequest(TaskKind.SUMMARIZE_REWRITE, estimateTokens(messages), userOverrideModelId = modelId),
                    sampling(variation), IntentPlan.FORMAT,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.w(TAG, "Planner failed: ${e.javaClass.simpleName}")
            return rules("Planner error: ${e.message}")
        } ?: return rules("Planner timed out")
        if (reply.modelName == null) return rules(reply.error ?: "No text model available")
        val parsed = PlanParser.parse(reply.text)
            ?: return rules(reply.error?.let { "${reply.modelName} failed: $it" } ?: "${reply.modelName} returned no usable plan")
        return PlanResult(parsed.plan, reply.modelName, reply.tier, System.currentTimeMillis() - t0, parsed.strict)
    }

    private fun userTurn(request: String, hasImage: Boolean, hasMask: Boolean) = buildString {
        append("Request: ").append(request.take(1000))
        append("\nInput image attached: ").append(if (hasImage) "yes" else "no")
        if (hasImage) append("\nPainted mask attached: ").append(if (hasMask) "yes" else "no")
    }

    companion object {
        private const val TAG = "ImagePlanner"
        const val RULES = "Built-in rules"
        private const val TIMEOUT_MS = 120_000L
        private const val VARIATION_TEMPERATURE = 0.8f

        internal fun sampling(variation: Int) =
            if (variation <= 0) SamplingParams(temperature = 0f, topK = 1, maxTokens = 400, seed = 0, thinking = false)
            else SamplingParams(temperature = VARIATION_TEMPERATURE, topK = 40, maxTokens = 400, seed = variation.toLong(), thinking = false)

        /**
         * Kept short for 0.6B models; the grammar/schema enforces the shape, this explains the meaning.
         * Fast image models only see the first ~77 tokens and ignore "negative" at CFG 1, so the
         * positive prompt is kept short and states wanted things positively.
         */
        internal val SYSTEM_PROMPT = """
            You plan image generation. Reply with one JSON object only.
            mode: "txt2img" when no input image; with an input image: "edit" for instructions like "make the sky purple", "inpaint" to repaint one region, "img2img" to restyle the whole image, "outpaint" to extend it, "upscale" to enlarge it.
            subject: the main subject in a few words.
            style: photo, illustration, anime, 3d, painting or none.
            aspect: square, portrait, landscape or wide. quality: draft, normal or high.
            positive_prompt: under 40 words of English: the subject with one specific, fresh detail, then the setting, the composition or camera angle, the lighting, and the colour palette. Say what you want, not what to avoid ("clear sky", not "no clouds"). Keep everything the request asks for.
            negative: things to avoid that are not already excluded by the prompt, or "".
            edit_instruction: the instruction for edit mode, else null.
            mask_target: the region to repaint for inpaint, like "the sky", else null.
            constraints: up to 5 short facts a viewer could check in the result, like "a cabin", "night sky".
            Example: Request: a cozy cabin in snowy woods at night, watercolor
            {"mode":"txt2img","subject":"cozy cabin","style":"painting","aspect":"landscape","quality":"normal","positive_prompt":"a small log cabin with a red door in deep snowy pines, low wide view, warm lamplight in the windows under a starry night, indigo and amber palette","negative":"","edit_instruction":null,"mask_target":null,"constraints":["a cabin","snow","night"]}
        """.trimIndent()
    }
}
