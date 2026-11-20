package com.techbysh.phonebuddy.feature.image.plan

/** Yes/no answers of the verifier, one per plan constraint; null = the checker could not answer. */
data class Verdict(val constraints: List<String>, val answers: List<Boolean?>) {
    val passed get() = answers.count { it == true }
    val failed get() = constraints.filterIndexed { i, _ -> answers.getOrNull(i) == false }
    val allPassed get() = constraints.isNotEmpty() && answers.size == constraints.size && answers.all { it == true }
}

sealed interface RefineAction {
    data object Stop : RefineAction

    /** Global miss (count, style, missing object): same plan, new seed, failed constraints emphasised. */
    data class Reseed(val emphasis: List<String>) : RefineAction

    /** Local miss in the region the plan names: repaint just that region, masked by words. */
    data class RepaintRegion(val maskPrompt: String, val emphasis: List<String>) : RefineAction
}

/**
 * Verify-and-refine rules (docs/IMAGE_PLAN.md §2): yes/no checks, a bounded number of rounds, and
 * a candidate is only accepted when it passes more checks than the best so far.
 */
object RefinePolicy {
    const val MAX_ROUNDS_ON_DEVICE = 2
    const val MAX_ROUNDS_REMOTE = 3

    fun next(plan: IntentPlan, verdict: Verdict, round: Int, maxRounds: Int, canTextMask: Boolean): RefineAction {
        if (verdict.allPassed || round >= maxRounds) return RefineAction.Stop
        val failed = verdict.failed
        if (failed.isEmpty()) return RefineAction.Stop // only unknown answers: nothing to aim at
        val target = plan.maskTarget
        if (target != null && canTextMask && failed.all { mentions(it, target) }) {
            return RefineAction.RepaintRegion(target, failed)
        }
        return RefineAction.Reseed(failed)
    }

    /** Accept a candidate only if it strictly improves on the best so far. */
    fun accept(best: Verdict?, candidate: Verdict): Boolean = best == null || candidate.passed > best.passed

    private val stop = setOf("the", "a", "an", "is", "are", "of", "in", "on")

    /** True if the constraint talks about the masked region ("sky is purple" vs mask "the sky"). */
    internal fun mentions(constraint: String, target: String): Boolean {
        val words = target.lowercase().split(Regex("\\W+")).filter { it.isNotEmpty() && it !in stop }
        val c = constraint.lowercase()
        return words.isNotEmpty() && words.any { Regex("\\b${Regex.escape(it)}\\b").containsMatchIn(c) }
    }
}
