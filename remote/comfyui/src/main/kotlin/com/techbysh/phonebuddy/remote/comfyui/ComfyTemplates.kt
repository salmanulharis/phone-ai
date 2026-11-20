package com.techbysh.phonebuddy.remote.comfyui

import com.techbysh.phonebuddy.core.model.Capability
import com.techbysh.phonebuddy.core.model.ImageMode
import com.techbysh.phonebuddy.core.model.JobSpec
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Vetted workflow templates in ComfyUI API format. The app never asks a model to build graphs:
 * each template lists the core nodes and model files it needs ("slot manifest"), and is offered
 * only when the server has all of them and enough VRAM (checked against /object_info and /models).
 * Node and input names follow ComfyUI master (comfy_extras/nodes_flux.py, nodes_sam3.py,
 * nodes_custom_sampler.py, nodes_edit_model.py) and the official workflow_templates repo.
 */
internal object ComfyTemplates {

    /** A model file the template needs: a file in [folder] whose name matches [pattern]. */
    data class Requirement(val slot: String, val folder: String, val pattern: Regex, val label: String)

    data class Template(
        val id: String,
        val title: String,
        val modes: Set<ImageMode>,
        val capabilities: Set<Capability>,
        val nodes: Set<String>,
        val models: List<Requirement>,
        val minVramGb: Double,
        val license: String,
    )

    /** Whether a template can run on this server, and which files it would use. */
    data class Status(val template: Template, val files: Map<String, String>?, val reason: String?) {
        val available get() = files != null && reason == null
    }

    const val FLUX2_KLEIN = "flux2-klein"
    const val SAM3_MASK = "sam3-mask"

    val flux2Klein = Template(
        id = FLUX2_KLEIN,
        title = "FLUX.2 klein 4B",
        modes = setOf(ImageMode.TXT2IMG, ImageMode.EDIT),
        capabilities = setOf(Capability.IMAGE_GEN, Capability.IMAGE_EDIT),
        nodes = setOf(
            "UNETLoader", "CLIPLoader", "VAELoader", "CLIPTextEncode", "ConditioningZeroOut", "CFGGuider", "Flux2Scheduler",
            "EmptyFlux2LatentImage", "KSamplerSelect", "RandomNoise", "SamplerCustomAdvanced", "VAEDecode", "SaveImage",
            "LoadImage", "ImageScaleToTotalPixels", "VAEEncode", "ReferenceLatent",
        ),
        models = listOf(
            Requirement("unet", "diffusion_models", Regex("""(?i)^(?:.*/)?flux-2-klein.*4b.*\.safetensors$"""), "FLUX.2 klein 4B diffusion model"),
            Requirement("clip", "text_encoders", Regex("""(?i)^(?:.*/)?qwen_3_4b.*\.safetensors$"""), "Qwen3 4B text encoder"),
            Requirement("vae", "vae", Regex("""(?i)^(?:.*/)?flux2-vae.*\.safetensors$"""), "FLUX.2 VAE"),
        ),
        // ~13 GB in bf16; the fp8 file with ComfyUI's offloading runs in about 8 GB.
        minVramGb = 8.0,
        license = "Apache-2.0",
    )

    /** Text-prompted masks for inpainting with any checkpoint ("repaint the sky"). */
    val sam3Mask = Template(
        id = SAM3_MASK,
        title = "SAM 3 text masks",
        modes = setOf(ImageMode.INPAINT),
        capabilities = setOf(Capability.TEXT_MASK),
        nodes = setOf("SAM3_Detect", "GrowMask", "CheckpointLoaderSimple", "CLIPTextEncode", "LoadImage", "VAEEncodeForInpaint"),
        models = listOf(Requirement("sam", "checkpoints", Regex("""(?i)^(?:.*/)?sam3.*\.safetensors$"""), "SAM 3 checkpoint")),
        minVramGb = 4.0,
        license = "SAM License",
    )

    val all = listOf(flux2Klein, sam3Mask)

    /** True for checkpoint files that are not image generators (e.g. the SAM 3 checkpoint). */
    fun isAuxiliaryCheckpoint(name: String) = sam3Mask.models.first().pattern.matches(name)

    fun status(t: Template, nodes: Set<String>, files: Map<String, List<String>>, vramGb: Double?): Status {
        val missingNodes = t.nodes - nodes
        if (missingNodes.isNotEmpty()) return Status(t, null, "server lacks nodes ${missingNodes.sorted().joinToString()} (update ComfyUI)")
        val picked = mutableMapOf<String, String>()
        val missing = mutableListOf<String>()
        for (r in t.models) {
            val candidates = files[r.folder].orEmpty().filter { r.pattern.matches(it) }
            // Prefer the distilled (non-"base") and smaller fp8 files: the app's presets assume distilled settings.
            val pick = candidates.sortedWith(compareBy<String> { "base" in it.lowercase() }.thenBy { "fp8" !in it.lowercase() }).firstOrNull()
            if (pick == null) missing += "${r.label} (${r.folder})" else picked[r.slot] = pick
        }
        if (missing.isNotEmpty()) return Status(t, null, "missing ${missing.joinToString()}")
        if (vramGb != null && vramGb < t.minVramGb) return Status(t, picked, "needs ${t.minVramGb.toInt()} GB VRAM, server has ${String.format(java.util.Locale.US, "%.1f", vramGb)} GB")
        return Status(t, picked, null)
    }

    private fun ref(node: String, output: Int): JsonArray = buildJsonArray { add(JsonPrimitive(node)); add(JsonPrimitive(output)) }

    private fun JsonObjectBuilder.node(id: String, type: String, inputs: JsonObjectBuilder.() -> Unit) {
        put(id, buildJsonObject { put("class_type", type); put("inputs", buildJsonObject(inputs)) })
    }

    /** Distilled klein: 4 steps, CFG 1 (official template); base model: 20 steps, CFG 5. */
    fun kleinSettings(unet: String): Pair<Int, Float> = if ("base" in unet.lowercase()) 20 to 5f else 4 to 1f

    /** Size ImageScaleToTotalPixels produces for 1 megapixel, rounded to the 16-px latent grid. */
    fun megapixelSize(w: Int, h: Int): Pair<Int, Int> {
        val s = sqrt(1024.0 * 1024.0 / (w.toDouble() * h))
        return ((w * s / 16).roundToInt() * 16).coerceAtLeast(16) to ((h * s / 16).roundToInt() * 16).coerceAtLeast(16)
    }

    /**
     * FLUX.2 klein text-to-image or reference edit. For [ImageMode.EDIT] the input image is scaled
     * to ~1 MP, VAE-encoded and attached to both conditionings with ReferenceLatent.
     */
    fun flux2(spec: JobSpec, files: Map<String, String>, initImageName: String?, seed: Long): JsonObject = buildJsonObject {
        val unet = files.getValue("unet")
        val (steps, cfg) = kleinSettings(unet)
        val edit = spec.mode == ImageMode.EDIT
        val (w, h) = if (edit) megapixelSize(spec.width, spec.height) else (spec.width / 16 * 16) to (spec.height / 16 * 16)
        node("unet", "UNETLoader") { put("unet_name", unet); put("weight_dtype", "default") }
        node("clip", "CLIPLoader") { put("clip_name", files.getValue("clip")); put("type", "flux2"); put("device", "default") }
        node("vae", "VAELoader") { put("vae_name", files.getValue("vae")) }
        node("pos", "CLIPTextEncode") { put("text", spec.prompt); put("clip", ref("clip", 0)) }
        node("neg", "ConditioningZeroOut") { put("conditioning", ref("pos", 0)) }
        var positive = ref("pos", 0)
        var negative = ref("neg", 0)
        if (edit) {
            node("load", "LoadImage") { put("image", initImageName ?: error("Edit needs an input image")) }
            node("scale", "ImageScaleToTotalPixels") {
                put("image", ref("load", 0)); put("upscale_method", "nearest-exact"); put("megapixels", 1.0); put("resolution_steps", 1)
            }
            node("ref", "VAEEncode") { put("pixels", ref("scale", 0)); put("vae", ref("vae", 0)) }
            node("refpos", "ReferenceLatent") { put("conditioning", ref("pos", 0)); put("latent", ref("ref", 0)) }
            node("refneg", "ReferenceLatent") { put("conditioning", ref("neg", 0)); put("latent", ref("ref", 0)) }
            positive = ref("refpos", 0); negative = ref("refneg", 0)
        }
        val p = positive; val n = negative
        node("guider", "CFGGuider") { put("model", ref("unet", 0)); put("positive", p); put("negative", n); put("cfg", cfg) }
        node("sigmas", "Flux2Scheduler") { put("steps", steps); put("width", w); put("height", h) }
        node("latent", "EmptyFlux2LatentImage") { put("width", w); put("height", h); put("batch_size", 1) }
        node("sampler", "KSamplerSelect") { put("sampler_name", "euler") }
        node("noise", "RandomNoise") { put("noise_seed", seed) }
        node("sample", "SamplerCustomAdvanced") {
            put("noise", ref("noise", 0)); put("guider", ref("guider", 0)); put("sampler", ref("sampler", 0))
            put("sigmas", ref("sigmas", 0)); put("latent_image", ref("latent", 0))
        }
        node("decode", "VAEDecode") { put("samples", ref("sample", 0)); put("vae", ref("vae", 0)) }
        node(Workflows.SAVE_NODE, "SaveImage") { put("images", ref("decode", 0)); put("filename_prefix", "phonebuddy") }
    }
}
