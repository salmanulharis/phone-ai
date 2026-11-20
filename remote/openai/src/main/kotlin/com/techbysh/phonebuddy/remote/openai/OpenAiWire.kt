package com.techbysh.phonebuddy.remote.openai

import com.techbysh.phonebuddy.core.model.Capability
import com.techbysh.phonebuddy.core.model.ChatMessage
import com.techbysh.phonebuddy.core.model.ChatRequest
import com.techbysh.phonebuddy.core.model.Part
import com.techbysh.phonebuddy.core.model.QualityTier
import com.techbysh.phonebuddy.core.model.Role
import com.techbysh.phonebuddy.core.model.Tier
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import java.util.Base64

/** Pure request/response mapping for the OpenAI-compatible wire format. */
internal object OpenAiWire {
    val json = Json { ignoreUnknownKeys = true }

    fun chatBody(request: ChatRequest, stream: Boolean): JsonObject = buildJsonObject {
        put("model", request.modelId)
        put("stream", stream)
        if (stream) put("stream_options", buildJsonObject { put("include_usage", true) })
        put("temperature", request.params.temperature)
        put("top_p", request.params.topP)
        put("max_tokens", request.params.maxTokens)
        request.params.seed?.let { put("seed", it) }
        put("messages", buildJsonArray { request.messages.forEach { add(message(it)) } })
        request.responseFormat?.let { f ->
            // OpenAI structured outputs; Ollama and llama.cpp server accept the same field.
            put("response_format", buildJsonObject {
                put("type", "json_schema")
                put("json_schema", buildJsonObject {
                    put("name", f.name)
                    put("strict", true)
                    put("schema", json.parseToJsonElement(f.schema))
                })
            })
        }
        if (request.tools.isNotEmpty()) {
            put("tools", buildJsonArray {
                request.tools.forEach { t ->
                    add(buildJsonObject {
                        put("type", "function")
                        put("function", buildJsonObject {
                            put("name", t.name)
                            put("description", t.description)
                            put("parameters", json.parseToJsonElement(t.jsonSchema))
                        })
                    })
                }
            })
        }
    }

    private fun message(m: ChatMessage): JsonObject = buildJsonObject {
        put("role", when (m.role) {
            Role.SYSTEM -> "system"; Role.USER -> "user"; Role.ASSISTANT -> "assistant"; Role.TOOL -> "tool"
        })
        if (!m.hasImages) {
            put("content", m.text)
        } else {
            put("content", buildJsonArray {
                m.parts.forEach { p ->
                    when (p) {
                        is Part.Text -> add(buildJsonObject { put("type", "text"); put("text", p.text) })
                        is Part.Image -> add(buildJsonObject {
                            put("type", "image_url")
                            put("image_url", buildJsonObject {
                                put("url", "data:${p.mimeType};base64," + Base64.getEncoder().encodeToString(p.bytes))
                            })
                        })
                    }
                }
            })
        }
    }

    /** One parsed `data:` line of a streaming response. */
    data class Chunk(
        val content: String?,
        /** reasoning_content (llama.cpp server, vLLM, DeepSeek) or reasoning (Ollama, OpenRouter). */
        val reasoning: String?,
        val toolDeltas: List<ToolDelta>,
        val promptTokens: Int?,
        val completionTokens: Int?,
        val error: String?,
    )

    data class ToolDelta(val index: Int, val id: String?, val name: String?, val arguments: String?)

    fun parseChunk(data: String): Chunk {
        val obj = json.parseToJsonElement(data).jsonObject
        val error = (obj["error"] as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull
            ?: (obj["error"] as? JsonPrimitive)?.contentOrNull
        val choice = (obj["choices"] as? JsonArray)?.firstOrNull()?.jsonObject
        val delta = choice?.get("delta") as? JsonObject
        val content = (delta?.get("content") as? JsonPrimitive)?.contentOrNull
        val tools = (delta?.get("tool_calls") as? JsonArray)?.map { t ->
            val o = t.jsonObject
            val fn = o["function"] as? JsonObject
            ToolDelta(
                index = o["index"]?.jsonPrimitive?.intOrNull ?: 0,
                id = (o["id"] as? JsonPrimitive)?.contentOrNull,
                name = (fn?.get("name") as? JsonPrimitive)?.contentOrNull,
                arguments = (fn?.get("arguments") as? JsonPrimitive)?.contentOrNull,
            )
        }.orEmpty()
        val usage = obj["usage"] as? JsonObject
        val reasoning = ((delta?.get("reasoning_content") ?: delta?.get("reasoning")) as? JsonPrimitive)?.contentOrNull
        return Chunk(
            content = content,
            reasoning = reasoning,
            toolDeltas = tools,
            promptTokens = (usage?.get("prompt_tokens") as? JsonPrimitive)?.intOrNull,
            completionTokens = (usage?.get("completion_tokens") as? JsonPrimitive)?.intOrNull,
            error = error,
        )
    }

    fun parseModelIds(body: String): List<String> =
        (json.parseToJsonElement(body).jsonObject["data"] as? JsonArray)
            ?.mapNotNull { (it.jsonObject["id"] as? JsonPrimitive)?.contentOrNull }
            .orEmpty()

    fun parseEmbeddings(body: String): List<FloatArray> {
        val data = json.parseToJsonElement(body).jsonObject["data"]?.jsonArray ?: error("No embeddings in response")
        return data.map { it.jsonObject }
            .sortedBy { it["index"]?.jsonPrimitive?.intOrNull ?: 0 }
            .map { o -> o["embedding"]!!.jsonArray.map { it.jsonPrimitive.content.toFloat() }.toFloatArray() }
    }

    fun parseTranscript(body: String): String =
        json.parseToJsonElement(body).jsonObject["text"]?.jsonPrimitive?.content ?: error("No text in transcription")

    fun errorMessage(code: Int, body: String): String {
        val msg = runCatching {
            val e = json.parseToJsonElement(body).jsonObject["error"]
            (e as? JsonObject)?.get("message")?.jsonPrimitive?.contentOrNull ?: (e as? JsonPrimitive)?.contentOrNull
        }.getOrNull()
        return "HTTP $code" + (msg?.let { ": ${it.take(300)}" } ?: "")
    }

    private val paramsRegex = Regex("""(?<![\d.])(\d+(?:\.\d+)?)\s*[bB](?![a-zA-Z])""")
    private val visionHint = Regex("""vision|vl\b|-vl|llava|gpt-4o|gpt-4\.1|gpt-5|gemma-?3|gemma3n|pixtral|claude|gemini|minicpm-v|moondream|qwen2\.5vl|qwen3-vl""", RegexOption.IGNORE_CASE)

    /** Best-effort capabilities from a model id; users can correct remote models in settings. */
    fun capabilitiesFor(id: String): Set<Capability> {
        val lower = id.lowercase()
        return when {
            "embed" in lower -> setOf(Capability.EMBEDDING)
            "whisper" in lower || "transcribe" in lower -> setOf(Capability.STT)
            lower.startsWith("tts") || "-tts" in lower -> setOf(Capability.TTS)
            "dall-e" in lower || "gpt-image" in lower -> setOf(Capability.IMAGE_GEN)
            else -> buildSet {
                add(Capability.TEXT); add(Capability.TOOLS); add(Capability.STRUCTURED_OUTPUT)
                if (visionHint.containsMatchIn(id)) add(Capability.VISION)
            }
        }
    }

    fun qualityFor(id: String, tier: Tier): QualityTier {
        val billions = paramsRegex.findAll(id).mapNotNull { it.groupValues[1].toDoubleOrNull() }.maxOrNull()
        return when {
            billions == null -> if (tier == Tier.CLOUD) QualityTier.FRONTIER else QualityTier.LARGE
            billions < 3 -> QualityTier.SMALL
            billions < 15 -> QualityTier.MEDIUM
            billions < 100 -> QualityTier.LARGE
            else -> QualityTier.FRONTIER
        }
    }
}
