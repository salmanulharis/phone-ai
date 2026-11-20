package com.techbysh.phonebuddy.feature.image.plan

import com.techbysh.phonebuddy.core.model.ImageMode

/**
 * Deterministic keyword planner. Used when no text model is available, when the planner model's
 * output cannot be parsed, or offline without a local model, so the feature never dead-ends.
 */
object RulePlanner {
    private fun rx(p: String) = Regex(p, RegexOption.IGNORE_CASE)

    private val lead = rx("""^\s*(?:/(?:image|img)\s+|(?:please\s+)?(?:can you\s+)?(?:draw|paint|sketch|generate|create|make|render|show)\s+(?:me\s+)?(?:an?\s+)?(?:(?:image|picture|photo|drawing|illustration|painting|render)\s+(?:of\s+)?)?)""")
    private val upscale = rx("""\b(upscale|enlarge|higher resolution|increase resolution|super.?resolution)\b""")
    private val outpaint = rx("""\b(extend|outpaint|zoom out|widen|expand the (?:image|picture|canvas))\b""")
    private val editVerb = rx("""\b(make|turn|change|replace|remove|add|recolou?r|swap)\b""")
    private val maskTarget = rx("""\b(?:make|turn|change|replace|recolou?r|remove)\s+(the\s+[a-z]+(?:\s+[a-z]+)?)\b""")
    private val draft = rx("""\b(draft|quick|fast|rough)\b""")
    private val high = rx("""\b(high quality|highly detailed|detailed|hd|4k|8k|best quality|masterpiece)\b""")
    private val styles = listOf(
        PlanStyle.ANIME to rx("""\b(anime|manga)\b"""),
        PlanStyle.THREE_D to rx("""\b(3d|render(?:ed)?|blender|cgi)\b"""),
        PlanStyle.PAINTING to rx("""\b(painting|oil|watercolou?r|acrylic|impressionist)\b"""),
        PlanStyle.ILLUSTRATION to rx("""\b(illustration|cartoon|drawing|sketch|comic|vector)\b"""),
        PlanStyle.PHOTO to rx("""\b(photo|photograph|photorealistic|realistic|dslr)\b"""),
    )
    private val aspects = listOf(
        PlanAspect.WIDE to rx("""\b(wide|panorama|panoramic|cinematic|banner|16:9)\b"""),
        PlanAspect.PORTRAIT to rx("""\b(portrait orientation|vertical|tall|phone wallpaper|9:16|3:4)\b"""),
        PlanAspect.LANDSCAPE to rx("""\b(landscape orientation|horizontal|4:3)\b"""),
    )
    private val splitter = rx("""\s*(?:,|;|\bthen\b|\band\b|\bwith\b)\s*""")
    private val filler = rx("""^(?:a|an|the|some)\s+""")

    fun plan(request: String, hasImage: Boolean, hasMask: Boolean): IntentPlan {
        val text = request.trim()
        val body = lead.replace(text, "").trim().trimEnd('.', '!', '?').ifEmpty { text }
        val mode = when {
            !hasImage -> ImageMode.TXT2IMG
            upscale.containsMatchIn(text) -> ImageMode.UPSCALE
            outpaint.containsMatchIn(text) -> ImageMode.OUTPAINT
            hasMask -> ImageMode.INPAINT
            maskTarget.containsMatchIn(text) -> ImageMode.INPAINT
            editVerb.containsMatchIn(text) -> ImageMode.EDIT
            else -> ImageMode.IMG2IMG
        }
        val style = styles.firstOrNull { it.second.containsMatchIn(text) }?.first ?: PlanStyle.NONE
        val aspect = aspects.firstOrNull { it.second.containsMatchIn(text) }?.first ?: PlanAspect.SQUARE
        val quality = when {
            draft.containsMatchIn(text) -> PlanQuality.DRAFT
            high.containsMatchIn(text) -> PlanQuality.HIGH
            else -> PlanQuality.NORMAL
        }
        val target = if (mode == ImageMode.INPAINT && !hasMask) maskTarget.find(text)?.groupValues?.get(1)?.lowercase()?.let(::trimDescriptor) else null
        val constraints = if (mode == ImageMode.TXT2IMG) constraintsOf(body) else emptyList()
        return IntentPlan(
            mode = mode,
            subject = body.take(IntentPlan.MAX_TEXT),
            style = style,
            aspect = aspect,
            quality = quality,
            positivePrompt = body.take(IntentPlan.MAX_TEXT),
            negative = "",
            editInstruction = if (mode == ImageMode.EDIT) body else null,
            maskTarget = target,
            constraints = constraints,
        )
    }

    private val descriptors = setOf(
        "red", "orange", "yellow", "green", "blue", "purple", "pink", "black", "white", "gray", "grey", "brown", "golden", "silver",
        "darker", "brighter", "bigger", "smaller", "into", "to", "with", "look", "more", "less",
    )

    /** "the sky purple" → "the sky": the second word of the match is often the new colour, not the region. */
    private fun trimDescriptor(phrase: String): String {
        val words = phrase.split(' ')
        return if (words.size == 3 && words.last() in descriptors) words.take(2).joinToString(" ") else phrase
    }

    /** Splits "a cabin at night, with a purple sky" into short checkable phrases. */
    internal fun constraintsOf(body: String): List<String> =
        body.split(splitter)
            .map { filler.replace(it.trim().trimEnd('.'), "") }
            .filter { it.length in 3..60 && it.any(Char::isLetter) }
            .distinct()
            .take(IntentPlan.MAX_CONSTRAINTS)
            .takeIf { it.size >= 2 }
            .orEmpty()
}
