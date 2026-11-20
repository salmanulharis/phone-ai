package com.techbysh.phonebuddy.feature.image

/**
 * Conservative prompt filter for sexual content, on by default (Settings → Routing & privacy).
 * Keyword-based: it blocks clear requests, cannot judge intent, and does not inspect the
 * generated pixels. Whole-word matching avoids false positives such as "Essex" or "assassin".
 */
object PromptFilter {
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
