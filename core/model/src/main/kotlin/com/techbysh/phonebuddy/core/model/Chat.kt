package com.techbysh.phonebuddy.core.model

import kotlinx.serialization.Serializable

@Serializable
enum class Role { SYSTEM, USER, ASSISTANT, TOOL }

@Serializable
sealed interface Part {
    @Serializable
    data class Text(val text: String) : Part

    /** Image bytes are kept out of the data class equality to avoid huge comparisons. */
    @Serializable
    class Image(val mimeType: String, val bytes: ByteArray) : Part {
        override fun toString(): String = "Image($mimeType, ${bytes.size} bytes)"
    }
}

@Serializable
data class ChatMessage(val role: Role, val parts: List<Part>) {
    val text: String get() = parts.filterIsInstance<Part.Text>().joinToString("") { it.text }
    val hasImages: Boolean get() = parts.any { it is Part.Image }

    companion object {
        fun text(role: Role, text: String) = ChatMessage(role, listOf(Part.Text(text)))
    }
}

@Serializable
data class SamplingParams(
    val temperature: Float = 0.7f,
    val topP: Float = 0.95f,
    val topK: Int = 40,
    val maxTokens: Int = 1024,
    val seed: Long? = null,
    /** Let reasoning models think before answering (engines that support toggling honour it). */
    val thinking: Boolean = true,
)

@Serializable
data class ToolSpec(val name: String, val description: String, val jsonSchema: String)

/**
 * Constrains a reply to one JSON shape. Engines use whichever form they support: llama.cpp the
 * GBNF [grammar] (root rule `root`), OpenAI-compatible servers the JSON [schema]
 * (`response_format: json_schema`). Engines without constrained decoding ignore it, so callers
 * must still parse leniently.
 */
data class StructuredOutput(val name: String, val schema: String, val grammar: String)

data class ChatRequest(
    val modelId: String,
    val messages: List<ChatMessage>,
    val params: SamplingParams = SamplingParams(),
    val tools: List<ToolSpec> = emptyList(),
    val responseFormat: StructuredOutput? = null,
)

/** Streamed output of a text engine. */
sealed interface TextEvent {
    data class Token(val text: String) : TextEvent

    /** Model reasoning ("thinking"), shown separately and never sent back as history. */
    data class Reasoning(val text: String) : TextEvent
    data class ToolCall(val id: String, val name: String, val argumentsJson: String) : TextEvent
    data class Stats(val usage: Usage, val status: EngineStatus) : TextEvent
}

/**
 * Splits a token stream into answer text and <think>...</think> reasoning, even when tags are
 * cut across chunk boundaries. Not thread-safe; one instance per generation.
 */
class ThinkSplitter {
    private val buf = StringBuilder()
    private var inThink = false

    fun feed(chunk: String): List<TextEvent> {
        buf.append(chunk)
        val out = mutableListOf<TextEvent>()
        while (true) {
            val tag = if (inThink) CLOSE else OPEN
            val i = buf.indexOf(tag)
            if (i >= 0) {
                emit(buf.substring(0, i), out)
                buf.delete(0, i + tag.length)
                inThink = !inThink
                continue
            }
            // Hold back a possible partial tag at the end.
            val keep = (tag.length - 1 downTo 1).firstOrNull { buf.endsWith(tag.substring(0, it)) } ?: 0
            emit(buf.substring(0, buf.length - keep), out)
            buf.delete(0, buf.length - keep)
            return out
        }
    }

    fun finish(): List<TextEvent> = mutableListOf<TextEvent>().also { emit(buf.toString(), it); buf.clear() }

    private fun emit(s: String, out: MutableList<TextEvent>) {
        if (s.isEmpty()) return
        out += if (inThink) TextEvent.Reasoning(s) else TextEvent.Token(s)
    }

    private companion object {
        const val OPEN = "<think>"
        const val CLOSE = "</think>"
    }
}

/** Rough token estimate (~4 chars/token) used for routing only, never for billing. */
fun estimateTokens(messages: List<ChatMessage>): Int =
    messages.sumOf { m -> m.text.length / 4 + 4 + if (m.hasImages) 256 else 0 }
