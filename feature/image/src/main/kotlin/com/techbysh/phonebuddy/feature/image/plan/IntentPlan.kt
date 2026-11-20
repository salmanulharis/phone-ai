package com.techbysh.phonebuddy.feature.image.plan

import com.techbysh.phonebuddy.core.model.ImageMode
import com.techbysh.phonebuddy.core.model.StructuredOutput
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

enum class PlanStyle(val wire: String) { PHOTO("photo"), ILLUSTRATION("illustration"), ANIME("anime"), THREE_D("3d"), PAINTING("painting"), NONE("none") }
enum class PlanAspect(val wire: String) { SQUARE("square"), PORTRAIT("portrait"), LANDSCAPE("landscape"), WIDE("wide") }
enum class PlanQuality(val wire: String) { DRAFT("draft"), NORMAL("normal"), HIGH("high") }

/**
 * What the user wants, as a small fixed form the planner model fills in. The model never picks
 * numbers (steps, CFG, sizes) or builds workflows: code maps this to a [com.techbysh.phonebuddy.core.model.JobSpec].
 */
@Serializable
data class IntentPlan(
    val mode: ImageMode = ImageMode.TXT2IMG,
    val subject: String = "",
    val style: PlanStyle = PlanStyle.NONE,
    val aspect: PlanAspect = PlanAspect.SQUARE,
    val quality: PlanQuality = PlanQuality.NORMAL,
    @SerialName("positive_prompt") val positivePrompt: String = "",
    val negative: String = "",
    @SerialName("edit_instruction") val editInstruction: String? = null,
    @SerialName("mask_target") val maskTarget: String? = null,
    /** Short checkable facts about the result ("a cabin", "sky is purple"); at most [MAX_CONSTRAINTS]. */
    val constraints: List<String> = emptyList(),
) {
    companion object {
        const val MAX_CONSTRAINTS = 5
        const val MAX_TEXT = 400

        private val modes = mapOf(
            "txt2img" to ImageMode.TXT2IMG, "img2img" to ImageMode.IMG2IMG, "inpaint" to ImageMode.INPAINT,
            "outpaint" to ImageMode.OUTPAINT, "upscale" to ImageMode.UPSCALE, "edit" to ImageMode.EDIT,
        )

        fun modeWire(m: ImageMode) = modes.entries.first { it.value == m }.key

        /** JSON schema in the subset OpenAI strict mode accepts (all keys required, nullable via type unions). */
        val SCHEMA: String = """
            {"type":"object","additionalProperties":false,
             "required":["mode","subject","style","aspect","quality","positive_prompt","negative","edit_instruction","mask_target","constraints"],
             "properties":{
              "mode":{"type":"string","enum":[${modes.keys.joinToString(",") { "\"$it\"" }}]},
              "subject":{"type":"string"},
              "style":{"type":"string","enum":[${PlanStyle.entries.joinToString(",") { "\"${it.wire}\"" }}]},
              "aspect":{"type":"string","enum":[${PlanAspect.entries.joinToString(",") { "\"${it.wire}\"" }}]},
              "quality":{"type":"string","enum":[${PlanQuality.entries.joinToString(",") { "\"${it.wire}\"" }}]},
              "positive_prompt":{"type":"string"},
              "negative":{"type":"string"},
              "edit_instruction":{"type":["string","null"]},
              "mask_target":{"type":["string","null"]},
              "constraints":{"type":"array","items":{"type":"string"}}
             }}
        """.trimIndent()

        /**
         * GBNF for llama.cpp: fixed key order, enum values only, at most [MAX_CONSTRAINTS]
         * constraints, bounded whitespace (unbounded whitespace lets small models loop).
         */
        val GRAMMAR: String = buildString {
            fun alts(values: Collection<String>) = values.joinToString(" | ") { "\"\\\"$it\\\"\"" }
            fun key(k: String) = "\"\\\"$k\\\":\" ws"
            appendLine(
                "root ::= \"{\" ws " + listOf(
                    key("mode") + " mode", key("subject") + " str", key("style") + " style", key("aspect") + " aspect",
                    key("quality") + " quality", key("positive_prompt") + " str", key("negative") + " str",
                    key("edit_instruction") + " nstr", key("mask_target") + " nstr", key("constraints") + " list",
                ).joinToString(" \",\" ws ") + " ws \"}\"",
            )
            appendLine("mode ::= ${alts(modes.keys)}")
            appendLine("style ::= ${alts(PlanStyle.entries.map { it.wire })}")
            appendLine("aspect ::= ${alts(PlanAspect.entries.map { it.wire })}")
            appendLine("quality ::= ${alts(PlanQuality.entries.map { it.wire })}")
            appendLine("""str ::= "\"" char* "\""""")
            appendLine("""char ::= [^"\\\x00-\x1F] | "\\" ["\\/bfnrt]""")
            appendLine("""nstr ::= str | "null"""")
            appendLine("""list ::= "[" ws ( str ( "," ws str ){0,${MAX_CONSTRAINTS - 1}} )? ws "]"""")
            appendLine("""ws ::= [ \t\n]{0,2}""")
        }

        val FORMAT = StructuredOutput("intent_plan", SCHEMA, GRAMMAR)
    }
}

/** Parsed planner output; [strict] = valid JSON with every enum value in range, before any repair. */
data class ParsedPlan(val plan: IntentPlan, val strict: Boolean)

object PlanParser {
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    /** Lenient: takes the outermost {...}, maps enums case-insensitively, defaults the rest. Null if no JSON object. */
    fun parse(text: String): ParsedPlan? {
        val start = text.indexOf('{')
        val end = text.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val obj = runCatching { json.parseToJsonElement(text.substring(start, end + 1)) as? JsonObject }.getOrNull() ?: return null
        var strict = true
        fun str(k: String): String? = when (val v = obj[k]) {
            null -> { strict = false; null }
            is JsonNull -> null
            is JsonPrimitive -> v.contentOrNull?.trim()?.take(IntentPlan.MAX_TEXT)
            else -> { strict = false; null }
        }
        fun <T> enumOf(k: String, lookup: (String) -> T?, default: T): T {
            val raw = str(k)?.lowercase()
            return raw?.let(lookup) ?: default.also { strict = false }
        }
        val mode = enumOf("mode", { v -> ImageMode.entries.firstOrNull { IntentPlan.modeWire(it) == v } }, ImageMode.TXT2IMG)
        val style = enumOf("style", { v -> PlanStyle.entries.firstOrNull { it.wire == v } }, PlanStyle.NONE)
        val aspect = enumOf("aspect", { v -> PlanAspect.entries.firstOrNull { it.wire == v } }, PlanAspect.SQUARE)
        val quality = enumOf("quality", { v -> PlanQuality.entries.firstOrNull { it.wire == v } }, PlanQuality.NORMAL)
        val constraints = (obj["constraints"] as? JsonArray)
            ?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull?.trim()?.take(80)?.takeIf(String::isNotEmpty) }
            ?: emptyList<String>().also { strict = false }
        val subject = str("subject").orEmpty()
        val positive = str("positive_prompt").orEmpty()
        if (positive.isEmpty() && subject.isEmpty()) strict = false
        return ParsedPlan(
            IntentPlan(
                mode = mode, subject = subject, style = style, aspect = aspect, quality = quality,
                positivePrompt = positive.ifEmpty { subject }, negative = str("negative").orEmpty(),
                editInstruction = str("edit_instruction")?.takeUnless { it.isEmpty() || it == "null" },
                maskTarget = str("mask_target")?.takeUnless { it.isEmpty() || it == "null" },
                constraints = constraints.distinct().take(IntentPlan.MAX_CONSTRAINTS),
            ),
            strict,
        )
    }
}

/** What the available engines can do; the plan is adjusted to it, never the other way round. */
data class EngineAbilities(val edit: Boolean, val textMask: Boolean, val upscale: Boolean)

/**
 * Makes a plan executable with what the user supplied and what the engines can do. Code, not the
 * model, has the last word on mode: e.g. "edit" without an edit-capable engine becomes img2img.
 */
fun IntentPlan.normalized(hasImage: Boolean, hasMask: Boolean, abilities: EngineAbilities): IntentPlan {
    var p = this
    if (p.positivePrompt.isBlank()) p = p.copy(positivePrompt = p.subject.ifBlank { p.editInstruction.orEmpty() })
    val mode = when {
        !hasImage -> ImageMode.TXT2IMG
        p.mode == ImageMode.TXT2IMG -> if (hasMask) ImageMode.INPAINT else ImageMode.IMG2IMG
        p.mode == ImageMode.INPAINT && !hasMask && (p.maskTarget == null || !abilities.textMask) ->
            if (abilities.edit) ImageMode.EDIT else ImageMode.IMG2IMG
        p.mode == ImageMode.EDIT && !abilities.edit -> if (hasMask) ImageMode.INPAINT else ImageMode.IMG2IMG
        p.mode == ImageMode.UPSCALE && !abilities.upscale -> ImageMode.IMG2IMG
        else -> p.mode
    }
    return p.copy(
        mode = mode,
        maskTarget = p.maskTarget.takeIf { mode == ImageMode.INPAINT && !hasMask },
        editInstruction = p.editInstruction.takeIf { mode == ImageMode.EDIT } ?: if (mode == ImageMode.EDIT) p.positivePrompt else null,
        constraints = p.constraints.map { it.trim() }.filter { it.isNotEmpty() }.distinct().take(IntentPlan.MAX_CONSTRAINTS),
    )
}
