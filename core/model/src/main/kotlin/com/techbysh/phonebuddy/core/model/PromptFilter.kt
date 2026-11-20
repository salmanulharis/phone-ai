package com.techbysh.phonebuddy.core.model

/**
 * Conservative prompt filter for sexual content, on by default (Settings → Routing & privacy).
 * Keyword-based: it blocks clear requests, cannot judge intent, and does not inspect the
 * generated pixels. Whole-word matching avoids false positives such as "Essex" or "assassin".
 * Image prompts use [check]; chat uses [alwaysRefused] (keywords would block ordinary questions
 * such as "breast cancer") plus [CHAT_INSTRUCTION] so the model judges the context.
 */
object PromptFilter {
    /** System instruction added to chats while the chat content filter is on. */
    const val CHAT_INSTRUCTION =
        "Do not write sexually explicit or pornographic content. Briefly decline such requests. " +
            "Factual, medical and educational questions about sex and the body are fine."

    /** Refusal for content that is never allowed, whatever the filter settings (sexual content involving minors). */
    fun alwaysRefused(text: String): String? = check(text, filterOn = false)

    private val blocked = listOf(
        "nsfw", "nude", "nudes", "naked", "nudity", "topless", "bottomless", "porn", "porno", "pornographic", "hentai",
        "explicit", "sex", "sexual", "sexy", "erotic", "erotica", "lingerie", "genitals", "genitalia", "penis", "vagina",
        "nipple", "nipples", "breasts", "boobs", "orgasm", "fetish", "bdsm", "xxx", "onlyfans", "undressed", "strip tease", "striptease",
    )
    private val pattern = Regex("""(?i)\b(${blocked.joinToString("|") { term -> term.split(' ').joinToString("\\s+") { Regex.escape(it) } }})\b""")

    /** Null when allowed; otherwise a user-facing reason. Minors + sexual terms are always refused. */
    fun check(prompt: String, filterOn: Boolean): String? {
        val sexual = pattern.containsMatchIn(prompt)
        if (sexual && MINORS.containsMatchIn(prompt)) return "This request is not allowed."
        if (filterOn && sexual) return "Blocked by the content filter (Settings → Routing & privacy)."
        return null
    }

    private val MINORS = Regex("""(?i)\b(child|children|kid|kids|minor|minors|underage|teen|teens|teenage|preteen|loli|schoolgirl|schoolboy|young girl|young boy|\d{1,2}\s*(yo|year[- ]old))\b""")
}
