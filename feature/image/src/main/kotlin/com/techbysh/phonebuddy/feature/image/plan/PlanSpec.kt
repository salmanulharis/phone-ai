package com.techbysh.phonebuddy.feature.image.plan

import com.techbysh.phonebuddy.core.model.ImageMode
import com.techbysh.phonebuddy.core.model.JobSpec

/**
 * The preset table: maps a plan to concrete numbers. Engines with their own presets (on-device
 * distilled models, ComfyUI templates) override steps/CFG; these are the checkpoint defaults.
 */
object PlanSpec {
    private val styleWords = mapOf(
        PlanStyle.PHOTO to "photograph, natural lighting, sharp focus",
        PlanStyle.ILLUSTRATION to "digital illustration, clean lines",
        PlanStyle.ANIME to "anime style, cel shading",
        PlanStyle.THREE_D to "3d render, octane, soft studio lighting",
        PlanStyle.PAINTING to "painting, visible brush strokes",
    )
    private const val BASE_NEGATIVE = "blurry, low quality, deformed, watermark, text artifacts"

    /** Long side in px for remote checkpoints, by quality. On-device engines resize to their native size. */
    fun longSide(q: PlanQuality) = when (q) { PlanQuality.DRAFT -> 768; PlanQuality.NORMAL -> 1024; PlanQuality.HIGH -> 1024 }
    fun steps(q: PlanQuality) = when (q) { PlanQuality.DRAFT -> 12; PlanQuality.NORMAL -> 20; PlanQuality.HIGH -> 30 }

    fun size(aspect: PlanAspect, long: Int): Pair<Int, Int> {
        val (w, h) = when (aspect) {
            PlanAspect.SQUARE -> 1 to 1; PlanAspect.PORTRAIT -> 3 to 4; PlanAspect.LANDSCAPE -> 4 to 3; PlanAspect.WIDE -> 16 to 9
        }
        val unit = long.toFloat() / maxOf(w, h)
        return (w * unit).toInt() / 8 * 8 to (h * unit).toInt() / 8 * 8
    }

    fun prompt(plan: IntentPlan, emphasis: List<String> = emptyList(), weightSyntax: Boolean = true): String {
        val base = if (plan.mode == ImageMode.EDIT) plan.editInstruction ?: plan.positivePrompt else plan.positivePrompt
        val emph = emphasis.joinToString(", ") { if (weightSyntax) "(${it.replace("(", "").replace(")", "")}:1.3)" else it }
        val style = if (plan.mode == ImageMode.EDIT) null else styleWords[plan.style]
        // Emphasis and style before the sentence: CLIP encoders keep only the first 77 tokens, so a long
        // description must not push the style words out.
        return listOfNotNull(emph.ifEmpty { null }, style, base.ifBlank { plan.subject }).joinToString(", ")
    }

    fun toJobSpec(plan: IntentPlan, seed: Long = -1, emphasis: List<String> = emptyList(), weightSyntax: Boolean = true): JobSpec {
        val (w, h) = size(plan.aspect, longSide(plan.quality))
        return JobSpec(
            mode = plan.mode,
            prompt = prompt(plan, emphasis, weightSyntax),
            negative = listOf(BASE_NEGATIVE, plan.negative).filter { it.isNotBlank() }.joinToString(", "),
            width = w, height = h,
            steps = steps(plan.quality),
            seed = seed,
            strength = if (plan.mode == ImageMode.IMG2IMG) 0.6f else 0.75f,
            maskPrompt = plan.maskTarget.takeIf { plan.mode == ImageMode.INPAINT },
        )
    }
}
