package com.techbysh.phonebuddy.engine.imagelocal

/** Raw JNI surface of libpb_sd (stable-diffusion.cpp). Use [SdSession] / [SdUpscaler]. */
internal object SdNative {
    init {
        System.loadLibrary("pb_sd")
    }

    interface Listener {
        fun onProgress(step: Int, steps: Int)
        fun onPreview(pixels: ByteArray, width: Int, height: Int, channels: Int)
    }

    external fun nativeCreate(model: String, taesd: String?, threads: Int): Long
    external fun nativeFree(handle: Long)
    external fun nativeCancel(handle: Long)
    external fun nativeGenerate(
        handle: Long, prompt: String, negative: String, width: Int, height: Int, steps: Int, cfg: Float, sampler: Int,
        seed: Long, strength: Float, init: ByteArray?, mask: ByteArray?, previewInterval: Int, listener: Listener,
    ): Array<Any>

    external fun nativeUpscalerCreate(path: String, threads: Int, tile: Int): Long
    external fun nativeUpscalerFree(handle: Long)
    external fun nativeUpscale(handle: Long, rgb: ByteArray, width: Int, height: Int, factor: Int): Array<Any>
}

/** Packed pixels as returned by sd.cpp: RGB (3 channels) or mask (1 channel). */
internal class RawImage(val pixels: ByteArray, val width: Int, val height: Int, val channels: Int)

private fun Array<Any>.toRaw(): RawImage {
    val dims = this[1] as IntArray
    return RawImage(this[0] as ByteArray, dims[0], dims[1], dims[2])
}

/** One loaded diffusion model. close() cancels any running generation and waits for it to end. */
internal class SdSession private constructor(private var handle: Long) : AutoCloseable {
    private val lock = Any()
    @Volatile private var busy = 0

    fun generate(
        prompt: String, negative: String, width: Int, height: Int, steps: Int, cfg: Float, sampler: Int, seed: Long,
        strength: Float, init: ByteArray?, mask: ByteArray?, previewInterval: Int, listener: SdNative.Listener,
    ): RawImage {
        val h = synchronized(lock) { check(handle != 0L) { "Session closed" }; busy++; handle }
        try {
            return SdNative.nativeGenerate(h, prompt, negative, width, height, steps, cfg, sampler, seed, strength, init, mask, previewInterval, listener).toRaw()
        } finally {
            synchronized(lock) { busy--; (lock as Object).notifyAll() }
        }
    }

    fun cancel() = synchronized(lock) { if (handle != 0L) SdNative.nativeCancel(handle) }

    override fun close() {
        val h = synchronized(lock) {
            if (handle == 0L) return
            SdNative.nativeCancel(handle)
            while (busy > 0) (lock as Object).wait(50)
            handle.also { handle = 0L }
        }
        SdNative.nativeFree(h)
    }

    companion object {
        fun open(model: String, taesd: String?, threads: Int) = SdSession(SdNative.nativeCreate(model, taesd, threads))
    }
}

internal class SdUpscaler private constructor(private var handle: Long) : AutoCloseable {
    fun upscale(rgb: RawImage, factor: Int): RawImage = SdNative.nativeUpscale(handle, rgb.pixels, rgb.width, rgb.height, factor).toRaw()

    override fun close() {
        if (handle != 0L) SdNative.nativeUpscalerFree(handle)
        handle = 0L
    }

    companion object {
        fun open(path: String, threads: Int, tile: Int = 128) = SdUpscaler(SdNative.nativeUpscalerCreate(path, threads, tile))
    }
}
