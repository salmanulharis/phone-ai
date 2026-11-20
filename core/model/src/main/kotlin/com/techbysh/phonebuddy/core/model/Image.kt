package com.techbysh.phonebuddy.core.model

import kotlinx.serialization.Serializable

@Serializable
enum class ImageMode {
    TXT2IMG, IMG2IMG, INPAINT, OUTPAINT, UPSCALE,

    /** Instruction edit of [JobSpec.initImage]; the prompt is the instruction. Needs [Capability.IMAGE_EDIT]. */
    EDIT,
}

/**
 * Per-model generation settings chosen by code, not by the user or the planner: distilled models
 * such as SDXS only work at their trained step count and CFG.
 */
@Serializable
data class ImagePreset(
    val steps: Int,
    /** Steps for img2img / inpaint / outpaint (needs ≥ 2 so strength < 1 still denoises). */
    val editSteps: Int,
    val cfg: Float,
    /** stable-diffusion.cpp sampler name, e.g. "euler_a", "lcm". */
    val sampler: String,
    /** Native resolution (long side). */
    val size: Int,
    /** Measured seconds per image on the reference device, shown as an estimate; null = unknown. */
    val referenceSeconds: Int? = null,
)

@Serializable
data class LoraRef(val name: String, val weight: Float = 1f)

@Serializable
data class JobSpec(
    val mode: ImageMode,
    val prompt: String,
    val negative: String = "",
    val width: Int = 512,
    val height: Int = 512,
    val steps: Int = 20,
    val seed: Long = -1,
    val cfgScale: Float = 7f,
    /** PNG/JPEG bytes; required for img2img, inpaint, outpaint and upscale. */
    val initImage: ByteArray? = null,
    /** Mask PNG: white = repaint. Inpaint needs this or [maskPrompt]. */
    val mask: ByteArray? = null,
    /** Words naming the region to repaint ("the sky"); the engine segments it. Needs [Capability.TEXT_MASK]. */
    val maskPrompt: String? = null,
    val strength: Float = 0.75f,
    /** Pixels to extend on each side for outpaint. */
    val outpaintPadding: Int = 128,
    val upscaleFactor: Int = 2,
    val loras: List<LoraRef> = emptyList(),
    val modelId: String = "",
) {
    fun validate(): String? = when {
        prompt.isBlank() && mode != ImageMode.UPSCALE -> "Prompt is empty"
        width !in 64..4096 || height !in 64..4096 -> "Size must be 64–4096 px"
        width % 8 != 0 || height % 8 != 0 -> "Width and height must be multiples of 8"
        steps !in 1..150 -> "Steps must be 1–150"
        strength !in 0f..1f -> "Strength must be 0–1"
        mode != ImageMode.TXT2IMG && initImage == null -> "${mode.name.lowercase()} needs an input image"
        mode == ImageMode.INPAINT && mask == null && maskPrompt.isNullOrBlank() -> "Inpaint needs a mask"
        else -> null
    }

    /** Engine capabilities this job needs beyond [Capability.IMAGE_GEN]. */
    val requiredCapabilities: Set<Capability>
        get() = buildSet {
            if (mode == ImageMode.EDIT) add(Capability.IMAGE_EDIT)
            if (mode == ImageMode.UPSCALE) add(Capability.UPSCALE)
            if (mode == ImageMode.INPAINT && mask == null && !maskPrompt.isNullOrBlank()) add(Capability.TEXT_MASK)
        }

    override fun equals(other: Any?) = other is JobSpec && toString() == other.toString()
    override fun hashCode() = toString().hashCode()
    override fun toString() =
        "JobSpec($mode, '$prompt', ${width}x$height, steps=$steps, seed=$seed, init=${initImage?.size}, mask=${mask?.size}, maskPrompt=$maskPrompt)"
}

sealed interface ImageEvent {
    data class Queued(val position: Int) : ImageEvent
    data class Progress(val step: Int, val totalSteps: Int) : ImageEvent
    class Preview(val jpegOrPng: ByteArray) : ImageEvent
    class Result(val png: ByteArray, val seed: Long, val status: EngineStatus) : ImageEvent
}
