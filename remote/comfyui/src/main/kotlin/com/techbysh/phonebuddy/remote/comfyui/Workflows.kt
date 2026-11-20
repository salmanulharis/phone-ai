package com.techbysh.phonebuddy.remote.comfyui

import com.techbysh.phonebuddy.core.model.ImageMode
import com.techbysh.phonebuddy.core.model.JobSpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Builds ComfyUI "API format" workflows (node id → {class_type, inputs}) for checkpoint-based
 * models (SD1.5/SDXL/SD3-class single-file checkpoints). Only core ComfyUI nodes are used.
 */
internal object Workflows {

    data class Inputs(
        val checkpoint: String,
        /** Server-side names returned by /upload/image. */
        val initImageName: String? = null,
        val maskImageName: String? = null,
        val upscaleModel: String? = null,
        /** SAM 3 checkpoint for text masks ([JobSpec.maskPrompt] without a painted mask). */
        val samCheckpoint: String? = null,
        val seed: Long,
        val sampler: String = "euler",
        val scheduler: String = "normal",
    )

    /** Node id of the SaveImage node, used to locate results in /history. */
    const val SAVE_NODE = "save"

    fun build(spec: JobSpec, inp: Inputs): JsonObject = when (spec.mode) {
        ImageMode.UPSCALE -> upscale(spec, inp)
        ImageMode.EDIT -> throw IllegalArgumentException("Checkpoint models cannot follow edit instructions; use an edit template")
        else -> diffusion(spec, inp)
    }

    private fun ref(node: String, output: Int): JsonArray = buildJsonArray { add(JsonPrimitive(node)); add(JsonPrimitive(output)) }

    private fun JsonObjectBuilder.node(id: String, type: String, inputs: JsonObjectBuilder.() -> Unit) {
        put(id, buildJsonObject {
            put("class_type", type)
            put("inputs", buildJsonObject(inputs))
        })
    }

    private fun diffusion(spec: JobSpec, inp: Inputs): JsonObject = buildJsonObject {
        node("ckpt", "CheckpointLoaderSimple") { put("ckpt_name", inp.checkpoint) }

        // LoRA chain: each LoraLoader takes model+clip from the previous one.
        var model = ref("ckpt", 0)
        var clip = ref("ckpt", 1)
        spec.loras.forEachIndexed { i, lora ->
            val id = "lora$i"
            val m = model; val c = clip
            node(id, "LoraLoader") {
                put("model", m); put("clip", c)
                put("lora_name", lora.name)
                put("strength_model", lora.weight); put("strength_clip", lora.weight)
            }
            model = ref(id, 0); clip = ref(id, 1)
        }
        val finalClip = clip
        node("pos", "CLIPTextEncode") { put("text", spec.prompt); put("clip", finalClip) }
        node("neg", "CLIPTextEncode") { put("text", spec.negative); put("clip", finalClip) }

        val denoise: Float
        when (spec.mode) {
            ImageMode.TXT2IMG -> {
                node("latent", "EmptyLatentImage") { put("width", spec.width); put("height", spec.height); put("batch_size", 1) }
                denoise = 1f
            }
            ImageMode.IMG2IMG -> {
                node("load", "LoadImage") { put("image", inp.initImageName!!) }
                node("latent", "VAEEncode") { put("pixels", ref("load", 0)); put("vae", ref("ckpt", 2)) }
                denoise = spec.strength
            }
            ImageMode.INPAINT -> {
                node("load", "LoadImage") { put("image", inp.initImageName!!) }
                val mask = if (inp.maskImageName != null) {
                    node("mask", "LoadImageMask") { put("image", inp.maskImageName); put("channel", "red") }
                    ref("mask", 0)
                } else {
                    // Text mask: SAM 3 finds the region named in maskPrompt, grown a little so seams blend.
                    val sam = inp.samCheckpoint ?: error("Text masks need the SAM 3 model on the ComfyUI server")
                    node("sam", "CheckpointLoaderSimple") { put("ckpt_name", sam) }
                    node("samtext", "CLIPTextEncode") { put("text", spec.maskPrompt ?: error("Inpaint needs a mask")); put("clip", ref("sam", 1)) }
                    node("detect", "SAM3_Detect") {
                        put("model", ref("sam", 0)); put("image", ref("load", 0)); put("conditioning", ref("samtext", 0))
                        put("threshold", 0.5); put("refine_iterations", 2); put("individual_masks", false)
                    }
                    node("grow", "GrowMask") { put("mask", ref("detect", 0)); put("expand", 8); put("tapered_corners", true) }
                    ref("grow", 0)
                }
                node("latent", "VAEEncodeForInpaint") {
                    put("pixels", ref("load", 0)); put("vae", ref("ckpt", 2)); put("mask", mask); put("grow_mask_by", 6)
                }
                denoise = 1f
            }
            ImageMode.OUTPAINT -> {
                val pad = spec.outpaintPadding
                node("load", "LoadImage") { put("image", inp.initImageName!!) }
                node("pad", "ImagePadForOutpaint") {
                    put("image", ref("load", 0))
                    put("left", pad); put("top", pad); put("right", pad); put("bottom", pad); put("feathering", 40)
                }
                node("latent", "VAEEncodeForInpaint") {
                    put("pixels", ref("pad", 0)); put("vae", ref("ckpt", 2)); put("mask", ref("pad", 1)); put("grow_mask_by", 8)
                }
                denoise = 1f
            }
            ImageMode.UPSCALE, ImageMode.EDIT -> error("handled separately")
        }
        val finalModel = model
        node("sampler", "KSampler") {
            put("model", finalModel)
            put("positive", ref("pos", 0)); put("negative", ref("neg", 0))
            put("latent_image", ref("latent", 0))
            put("seed", inp.seed); put("steps", spec.steps); put("cfg", spec.cfgScale)
            put("sampler_name", inp.sampler); put("scheduler", inp.scheduler)
            put("denoise", denoise)
        }
        node("decode", "VAEDecode") { put("samples", ref("sampler", 0)); put("vae", ref("ckpt", 2)) }
        node(SAVE_NODE, "SaveImage") { put("images", ref("decode", 0)); put("filename_prefix", "phonebuddy") }
    }

    private fun upscale(spec: JobSpec, inp: Inputs): JsonObject = buildJsonObject {
        val modelName = inp.upscaleModel ?: error("No upscale model is installed on the ComfyUI server")
        node("load", "LoadImage") { put("image", inp.initImageName!!) }
        node("upmodel", "UpscaleModelLoader") { put("model_name", modelName) }
        node("up", "ImageUpscaleWithModel") { put("upscale_model", ref("upmodel", 0)); put("image", ref("load", 0)) }
        // Rescale the model's native factor (from its name, e.g. "4x-UltraSharp", "RealESRGAN_x2") to the requested one.
        val native = nativeScale(modelName)
        node("scale", "ImageScaleBy") {
            put("image", ref("up", 0)); put("upscale_method", "lanczos"); put("scale_by", spec.upscaleFactor.toDouble() / native)
        }
        node(SAVE_NODE, "SaveImage") { put("images", ref("scale", 0)); put("filename_prefix", "phonebuddy_up") }
    }

    fun nativeScale(modelName: String): Int =
        Regex("""(?i)(?:^|[^a-z0-9])(?:x([1-8])|([1-8])x)(?![0-9])""").find(modelName)
            ?.groupValues?.drop(1)?.firstOrNull { it.isNotEmpty() }?.toInt() ?: 4
}
