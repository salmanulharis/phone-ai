package com.techbysh.phonebuddy.feature.image

import android.util.Log
import com.techbysh.phonebuddy.core.gateway.ChatOrchestrator
import com.techbysh.phonebuddy.core.gateway.ProviderRegistry
import com.techbysh.phonebuddy.core.gateway.RouteDecision
import com.techbysh.phonebuddy.core.gateway.RouteRequest
import com.techbysh.phonebuddy.core.gateway.Router
import com.techbysh.phonebuddy.core.gateway.TaskKind
import com.techbysh.phonebuddy.core.model.Capability
import com.techbysh.phonebuddy.core.model.ChatMessage
import com.techbysh.phonebuddy.core.model.ModelDescriptor
import com.techbysh.phonebuddy.core.model.Part
import com.techbysh.phonebuddy.core.model.ProviderKind
import com.techbysh.phonebuddy.core.model.Role
import com.techbysh.phonebuddy.core.model.SamplingParams
import com.techbysh.phonebuddy.core.model.StructuredOutput
import com.techbysh.phonebuddy.feature.image.plan.Verdict
import kotlinx.coroutines.CancellationException
import java.net.URI
import javax.inject.Inject
import javax.inject.Singleton

/** A verdict plus which vision model produced it. */
data class VerifyResult(val verdict: Verdict, val model: ModelDescriptor?, val note: String? = null)

/**
 * Checks an image against plan constraints with yes/no questions to the routed vision model
 * (SmolVLM on the phone, or a VLM on your PC). Small VLMs are reliable at yes/no, not at critique.
 */
@Singleton
class ImageVerifier @Inject constructor(
    private val orchestrator: ChatOrchestrator,
    private val registry: ProviderRegistry,
) {
    private val router = Router()

    /** The vision model checks would use now, or null with the reason. */
    fun pickModel(): Pair<ModelDescriptor?, String?> {
        val ctx = orchestrator.context()
        val base = RouteRequest(TaskKind.SUMMARIZE_REWRITE, promptTokens = 300, needsVision = true)
        val d = router.route(base.copy(requires = setOf(Capability.STRUCTURED_OUTPUT)), ctx) as? RouteDecision.Selected
            ?: router.route(base, ctx)
        return when (d) {
            is RouteDecision.Selected -> d.model to null
            is RouteDecision.Blocked -> null to "No vision model to check images: install SmolVLM on the Models tab or add a PC vision model. (${d.reason})"
        }
    }

    suspend fun verify(png: ByteArray, constraints: List<String>): VerifyResult {
        if (constraints.isEmpty()) return VerifyResult(Verdict(constraints, emptyList()), null, "Nothing to check")
        val (model, why) = pickModel()
        if (model == null) return VerifyResult(Verdict(constraints, constraints.map { null }), null, why)
        freeSharedGpu(model)
        val answers = constraints.map { c ->
            try {
                ask(model, png, c)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Check failed: ${e.javaClass.simpleName}")
                null
            }
        }
        return VerifyResult(Verdict(constraints, answers), model)
    }

    private suspend fun ask(model: ModelDescriptor, png: ByteArray, constraint: String): Boolean? {
        val messages = listOf(
            ChatMessage(Role.USER, listOf(Part.Image("image/png", png), Part.Text(question(constraint)))),
        )
        val reply = orchestrator.structured(
            messages,
            RouteRequest(TaskKind.SUMMARIZE_REWRITE, promptTokens = 300, needsVision = true, userOverrideModelId = model.id),
            SamplingParams(temperature = 0f, topK = 1, maxTokens = 16, seed = 0, thinking = false),
            FORMAT,
        )
        return parseAnswer(reply.text)
    }

    /**
     * A VLM on the same PC as ComfyUI competes for VRAM with the diffusion model it just used:
     * ask ComfyUI to unload first (its `/free` endpoint).
     */
    private suspend fun freeSharedGpu(model: ModelDescriptor) {
        val vlmHost = registry.providerForModel(model.id)?.config?.takeIf { !it.kind.local }?.baseUrl?.let(::host) ?: return
        registry.providers.value.values
            .filter { it.config.kind == ProviderKind.COMFYUI && host(it.config.baseUrl) == vlmHost }
            .forEach { p -> runCatching { p.image?.freeServerMemory() } }
    }

    companion object {
        private const val TAG = "ImageVerifier"

        val FORMAT = StructuredOutput(
            name = "check",
            schema = """{"type":"object","additionalProperties":false,"required":["answer"],"properties":{"answer":{"type":"string","enum":["yes","no"]}}}""",
            grammar = """root ::= "{\"answer\": \"" ("yes" | "no") "\"}"""",
        )

        internal fun question(constraint: String) =
            "Look at the image. Is this true: \"${constraint.replace("\"", "'")}\"? Answer only yes or no."

        /** First yes/no in the reply, whether bare or inside {"answer": ...}. */
        internal fun parseAnswer(text: String): Boolean? =
            Regex("""\b(yes|no)\b""", RegexOption.IGNORE_CASE).find(text)?.value?.lowercase()?.let { it == "yes" }

        internal fun host(url: String): String? = runCatching { URI(url.trim()).host?.lowercase() }.getOrNull()
    }
}
