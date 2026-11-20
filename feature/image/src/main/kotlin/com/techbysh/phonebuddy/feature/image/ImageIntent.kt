package com.techbysh.phonebuddy.feature.image

/**
 * Recognises chat messages that ask for a picture ("draw me a fox", "/image a fox",
 * "generate an image of a fox"), so chat can hand them to the image planner instead of a text model.
 * Deliberately narrow: questions about images ("how do I draw a fox?") stay with the chat model.
 */
object ImageIntent {
    private val command = Regex("""^\s*/(?:image|img|draw)\s+(.+)$""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val request = Regex(
        """^\s*(?:please\s+|can you\s+|could you\s+)*(?:draw|paint|sketch|generate|create|make|render)\s+(?:me\s+)?(?:an?\s+|the\s+)?(?:(?:image|picture|photo|drawing|illustration|painting|render|wallpaper)\s+(?:of\s+)?)(.+)$""",
        setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL),
    )
    private val drawDirect = Regex("""^\s*(?:please\s+)?(?:(?:draw|sketch)\s+(?:me\s+)?|paint\s+me\s+)(.+)$""", setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL))
    private val question = Regex("""^\s*(?:how|why|what|when|where|who|which|should|is|are|do|does)\b|\?\s*$""", RegexOption.IGNORE_CASE)

    /** The image request (whole message, minus a slash command), or null if this is not one. */
    fun extract(message: String): String? {
        command.find(message)?.let { return it.groupValues[1].trim().ifEmpty { null } }
        if (question.containsMatchIn(message)) return null
        return if (request.containsMatchIn(message) || drawDirect.containsMatchIn(message)) message.trim() else null
    }
}
