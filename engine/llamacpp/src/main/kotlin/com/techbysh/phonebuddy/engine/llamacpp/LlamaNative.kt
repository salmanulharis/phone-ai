package com.techbysh.phonebuddy.engine.llamacpp

import java.io.File

/** Raw JNI surface of libpb_llama. Use [LlamaSession] instead of calling this directly. */
object LlamaNative {
    init {
        System.loadLibrary("pb_llama")
    }

    fun interface ByteSink {
        /** Receives a UTF-8-complete chunk; return false to stop generation. */
        fun onBytes(bytes: ByteArray): Boolean
    }

    external fun nativeLoad(path: String, mmproj: String?, nCtx: Int, nThreads: Int, embeddings: Boolean): Long
    external fun nativeFree(handle: Long)
    external fun nativeHasVision(handle: Long): Boolean
    external fun nativeCancel(handle: Long)
    external fun nativeFormatChat(handle: Long, roles: Array<String>, contents: Array<String>): String?
    external fun nativeGenerate(
        handle: Long, prompt: String, images: Array<ByteArray>?, maxTokens: Int,
        temperature: Float, topP: Float, topK: Int, seed: Int, grammar: String?, sink: ByteSink,
    ): LongArray
    external fun nativeEmbed(handle: Long, text: String): FloatArray
    external fun nativeMediaMarker(): String
    external fun nativeChatTemplate(handle: Long): String?

    /** Number of "big" cores (max freq ≥ 80% of the fastest); best thread count for decode. */
    fun performanceCores(): Int {
        val freqs = (0 until Runtime.getRuntime().availableProcessors()).mapNotNull { i ->
            runCatching { File("/sys/devices/system/cpu/cpu$i/cpufreq/cpuinfo_max_freq").readText().trim().toLong() }.getOrNull()
        }
        if (freqs.isEmpty()) return (Runtime.getRuntime().availableProcessors() / 2).coerceIn(1, 4)
        val top = freqs.max()
        return freqs.count { it >= top * 0.8 }.coerceIn(2, 8)
    }
}

data class GenerationStats(
    val promptTokens: Int,
    val generatedTokens: Int,
    val prefillMicros: Long,
    val decodeMicros: Long,
    val reusedTokens: Int,
)

/** One loaded model; thread-safe close that never races a running generation into freed memory. */
class LlamaSession private constructor(private var handle: Long, val hasVision: Boolean) : AutoCloseable {
    private val lock = Any()
    @Volatile private var busy = 0

    private fun <T> use(block: (Long) -> T): T {
        val h = synchronized(lock) {
            check(handle != 0L) { "Session closed" }
            busy++
            handle
        }
        try {
            return block(h)
        } finally {
            synchronized(lock) {
                busy--
                (lock as Object).notifyAll()
            }
        }
    }

    fun formatChat(roles: Array<String>, contents: Array<String>): String? = use { LlamaNative.nativeFormatChat(it, roles, contents) }

    /** True when the chat template has a <think> section (Qwen3, DeepSeek-R1 style reasoning). */
    val templateSupportsThinking: Boolean by lazy { use { LlamaNative.nativeChatTemplate(it) }?.contains("<think>") == true }

    fun generate(
        prompt: String, images: List<ByteArray>, maxTokens: Int, temperature: Float, topP: Float, topK: Int, seed: Int,
        grammar: String?, sink: LlamaNative.ByteSink,
    ): GenerationStats = use { h ->
        val r = LlamaNative.nativeGenerate(
            h, prompt, images.takeIf { it.isNotEmpty() }?.toTypedArray(), maxTokens, temperature, topP, topK, seed, grammar, sink,
        )
        GenerationStats(r[0].toInt(), r[1].toInt(), r[2], r[3], r[4].toInt())
    }

    fun embed(text: String): FloatArray = use { LlamaNative.nativeEmbed(it, text) }

    fun cancel() {
        synchronized(lock) { if (handle != 0L) LlamaNative.nativeCancel(handle) }
    }

    override fun close() {
        val h = synchronized(lock) {
            if (handle == 0L) return
            LlamaNative.nativeCancel(handle)
            while (busy > 0) (lock as Object).wait(50)
            handle.also { handle = 0L }
        }
        LlamaNative.nativeFree(h)
    }

    companion object {
        fun open(path: String, mmproj: String?, nCtx: Int, embeddings: Boolean, threads: Int = LlamaNative.performanceCores()): LlamaSession {
            val h = LlamaNative.nativeLoad(path, mmproj, nCtx, threads, embeddings)
            return LlamaSession(h, LlamaNative.nativeHasVision(h))
        }
    }
}
