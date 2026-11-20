package com.techbysh.phonebuddy.engine.imagelocal

import android.graphics.Bitmap
import android.util.Log
import com.techbysh.phonebuddy.core.gateway.DeviceStateSource
import com.techbysh.phonebuddy.core.gateway.EngineUnavailableException
import com.techbysh.phonebuddy.core.gateway.ImageEngine
import com.techbysh.phonebuddy.core.gateway.InstalledModel
import com.techbysh.phonebuddy.core.gateway.InstalledModels
import com.techbysh.phonebuddy.core.gateway.ModelFormat
import com.techbysh.phonebuddy.core.gateway.Provider
import com.techbysh.phonebuddy.core.gateway.ProviderFactory
import com.techbysh.phonebuddy.core.gateway.Residency
import com.techbysh.phonebuddy.core.model.Backend
import com.techbysh.phonebuddy.core.model.Capability
import com.techbysh.phonebuddy.core.model.EngineStatus
import com.techbysh.phonebuddy.core.model.Health
import com.techbysh.phonebuddy.core.model.ImageEvent
import com.techbysh.phonebuddy.core.model.ImageMode
import com.techbysh.phonebuddy.core.model.JobSpec
import com.techbysh.phonebuddy.core.model.ModelDescriptor
import com.techbysh.phonebuddy.core.model.ProviderConfig
import com.techbysh.phonebuddy.core.model.ProviderHealth
import com.techbysh.phonebuddy.core.model.ProviderKind
import com.techbysh.phonebuddy.core.model.Tier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import javax.inject.Inject
import kotlin.random.Random

class LocalSdProviderFactory @Inject constructor(
    private val installed: InstalledModels,
    private val residency: Residency,
    private val device: DeviceStateSource,
) : ProviderFactory {
    override fun supports(config: ProviderConfig) = config.kind == ProviderKind.LOCAL_IMAGE
    override fun create(config: ProviderConfig): Provider = LocalSdProvider(config, installed, residency, device)
}

/**
 * On-device diffusion with stable-diffusion.cpp on the CPU (measured on Mali-G72: sd.cpp's GPU
 * backends do not run there, see docs/IMAGE_PLAN.md). Steps/CFG/sampler come from the model's
 * [com.techbysh.phonebuddy.core.model.ImagePreset]; the chat model is unloaded first because
 * both cannot stay resident on a 4–6 GB phone.
 */
class LocalSdProvider(
    override val config: ProviderConfig,
    private val installed: InstalledModels,
    private val residency: Residency,
    private val device: DeviceStateSource,
) : Provider, ImageEngine {

    override val providerId get() = config.id
    override val capabilities = setOf(Capability.IMAGE_GEN, Capability.UPSCALE)
    override val image get() = this
    @Volatile override var status: EngineStatus? = null
        private set

    private val lock = Mutex()
    private var session: Pair<String, SdSession>? = null
    private var upscaler: Pair<String, SdUpscaler>? = null
    @Volatile private var active: SdSession? = null
    private val threads = Runtime.getRuntime().availableProcessors() // measured fastest: all cores

    private fun diffusionModels() = installed.installed.value.filter { it.format == ModelFormat.SD_GGUF && it.imagePreset != null }
    private fun upscalerModel() = installed.installed.value.firstOrNull { it.format == ModelFormat.ESRGAN }

    override suspend fun listModels(): List<ModelDescriptor> = diffusionModels().map {
        ModelDescriptor(
            id = it.id, providerId = config.id, displayName = it.displayName, tier = Tier.ON_DEVICE,
            // Upscaling is offered only once the separate upscaler model is installed.
            capabilities = if (upscalerModel() != null) setOf(Capability.IMAGE_GEN, Capability.UPSCALE) else setOf(Capability.IMAGE_GEN),
            quality = it.quality, contextTokens = Int.MAX_VALUE, memoryBytes = it.memoryBytes,
        )
    }

    override suspend fun healthCheck() = ProviderHealth(Health.OK)

    override fun cancel() {
        active?.cancel()
    }

    override suspend fun release() = lock.withLock {
        session?.second?.close(); session = null
        upscaler?.second?.close(); upscaler = null
    }

    override fun submit(spec: JobSpec): Flow<ImageEvent> = callbackFlow {
        spec.validate()?.let { throw IllegalArgumentException(it) }
        val job = launch(Dispatchers.Default) {
            try {
                val result = lock.withLock { if (spec.mode == ImageMode.UPSCALE) upscale(spec) else generate(spec) { send(it) } }
                send(result)
                close()
            } catch (e: Exception) {
                close(e)
            }
        }
        awaitClose {
            active?.cancel()
            job.cancel()
        }
    }

    private suspend fun prepareMemory(needed: Long) {
        // The chat model and a diffusion model do not fit together on small phones.
        residency.unloadAll()
        val free = device.state.value.availableRamBytes
        if (free != Long.MAX_VALUE && free < needed) {
            throw EngineUnavailableException("Not enough free memory for on-device images (${free shr 20} MB free, ~${needed shr 20} MB needed). Close other apps or use a ComfyUI server.")
        }
    }

    private suspend fun generate(spec: JobSpec, emit: suspend (ImageEvent) -> Unit): ImageEvent.Result {
        val model = diffusionModels().firstOrNull { it.id == spec.modelId } ?: diffusionModels().firstOrNull()
            ?: throw EngineUnavailableException("No on-device image model installed (Models tab → SDXS)")
        val preset = model.imagePreset!!
        val s = sessionFor(model)
        val seed = if (spec.seed < 0) Random.nextLong(0, 1L shl 31) else spec.seed

        var init: Bitmap? = spec.initImage?.let { ImageCodec.fit(ImageCodec.decode(it), preset.size) }
        var mask: Bitmap? = null
        when (spec.mode) {
            ImageMode.INPAINT -> mask = spec.mask?.let { Bitmap.createScaledBitmap(ImageCodec.decode(it), init!!.width, init!!.height, false) }
            ImageMode.OUTPAINT -> ImageCodec.outpaintCanvas(init!!, spec.outpaintPadding * init!!.width / maxOf(1, ImageCodec.decode(spec.initImage!!).width))
                .let { (canvas, m) -> init = canvas; mask = m }
            else -> Unit
        }
        val (w, h) = init?.let { it.width to it.height } ?: fitSize(spec.width, spec.height, preset.size)
        val edit = spec.mode != ImageMode.TXT2IMG
        val strength = when (spec.mode) {
            ImageMode.IMG2IMG -> spec.strength
            ImageMode.INPAINT, ImageMode.OUTPAINT -> 1f // masked region is fully regenerated
            else -> 1f
        }
        val steps = if (edit) preset.editSteps else preset.steps
        val t0 = System.nanoTime()
        val raw = s.generate(
            prompt = spec.prompt, negative = spec.negative, width = w, height = h, steps = steps, cfg = preset.cfg,
            sampler = SAMPLERS.indexOf(preset.sampler), seed = seed, strength = strength,
            init = init?.let(ImageCodec::rgb), mask = mask?.let(ImageCodec::mask), previewInterval = if (steps > 1) 1 else 0,
            listener = object : SdNative.Listener {
                override fun onProgress(step: Int, steps: Int) {
                    kotlinx.coroutines.runBlocking { runCatching { emit(ImageEvent.Progress(step, steps)) } }
                }
                override fun onPreview(pixels: ByteArray, width: Int, height: Int, channels: Int) {
                    val png = ImageCodec.png(ImageCodec.toBitmap(RawImage(pixels, width, height, channels)))
                    kotlinx.coroutines.runBlocking { runCatching { emit(ImageEvent.Preview(png)) } }
                }
            },
        )
        val st = EngineStatus(Tier.ON_DEVICE, Backend.CPU, Backend.CPU, model.memoryBytes, "${(System.nanoTime() - t0) / 1_000_000_000} s, $steps step(s), $threads threads")
        status = st
        Log.i(TAG, "Generated ${w}x$h ${spec.mode} in ${st.note}")
        return ImageEvent.Result(ImageCodec.png(ImageCodec.toBitmap(raw)), seed, st)
    }

    private suspend fun upscale(spec: JobSpec): ImageEvent.Result {
        val m = upscalerModel() ?: throw EngineUnavailableException("Install the Real-ESRGAN upscaler on the Models tab, or use a ComfyUI server")
        prepareMemory(m.memoryBytes)
        session?.second?.close(); session = null // upscaler and diffusion model are not needed together
        val up = upscaler?.takeIf { it.first == m.id }?.second ?: SdUpscaler.open(m.path, threads).also { upscaler = m.id to it }
        val src = ImageCodec.decode(spec.initImage!!)
        val t0 = System.nanoTime()
        val out = up.upscale(RawImage(ImageCodec.rgb(src), src.width, src.height, 3), 4)
        val bmp = ImageCodec.toBitmap(out).let { full ->
            // Model is 4x native; scale to the requested factor.
            if (spec.upscaleFactor == 4) full
            else Bitmap.createScaledBitmap(full, src.width * spec.upscaleFactor, src.height * spec.upscaleFactor, true)
        }
        val st = EngineStatus(Tier.ON_DEVICE, Backend.CPU, Backend.CPU, m.memoryBytes, "${(System.nanoTime() - t0) / 1_000_000_000} s upscale")
        status = st
        return ImageEvent.Result(ImageCodec.png(bmp), spec.seed, st)
    }

    private suspend fun sessionFor(model: InstalledModel): SdSession {
        session?.let { (id, s) -> if (id == model.id) { active = s; return s } }
        session?.second?.close(); session = null
        upscaler?.second?.close(); upscaler = null
        prepareMemory(model.memoryBytes)
        val s = SdSession.open(model.path, null, threads)
        session = model.id to s
        active = s
        return s
    }

    companion object {
        private const val TAG = "LocalSd"

        /** Order of stable-diffusion.cpp's sample_method_t enum (master-1052). */
        val SAMPLERS = listOf(
            "euler", "euler_a", "heun", "dpm2", "dpm++2s_a", "dpm++2m", "dpm++2mv2", "ipndm", "ipndm_v", "lcm",
            "ddim_trailing", "tcd", "res_multistep", "res_2s", "er_sde", "euler_cfg_pp", "euler_a_cfg_pp", "euler_ge",
            "dpm++2m_sde", "dpm++2m_sde_bt", "lms",
        )

        /** Keeps the requested aspect ratio at the model's native size, on the 8-px latent grid. */
        fun fitSize(w: Int, h: Int, native: Int): Pair<Int, Int> {
            val s = native.toFloat() / maxOf(w, h)
            return ((w * s).toInt() / 8 * 8).coerceAtLeast(64) to ((h * s).toInt() / 8 * 8).coerceAtLeast(64)
        }
    }
}
