package com.techbysh.phonebuddy.core.gateway

import com.techbysh.phonebuddy.core.model.Backend
import com.techbysh.phonebuddy.core.model.Capability
import com.techbysh.phonebuddy.core.model.ChatRequest
import com.techbysh.phonebuddy.core.model.EngineStatus
import com.techbysh.phonebuddy.core.model.ImageEvent
import com.techbysh.phonebuddy.core.model.JobSpec
import com.techbysh.phonebuddy.core.model.ModelDescriptor
import com.techbysh.phonebuddy.core.model.ProviderConfig
import com.techbysh.phonebuddy.core.model.ProviderHealth
import com.techbysh.phonebuddy.core.model.TextEvent
import kotlinx.coroutines.flow.Flow

/** What a local engine needs to load a model. Remote engines ignore [path]. */
data class ModelSpec(
    val modelId: String,
    val path: String? = null,
    val preferredBackend: Backend = Backend.GPU,
    val contextTokens: Int = 4096,
    val visionEnabled: Boolean = false,
)

/** Common surface of every engine. */
interface Engine {
    val providerId: String
    val capabilities: Set<Capability>

    /** Null until something is loaded (local) or until the first request (remote). */
    val status: EngineStatus?
}

interface TextEngine : Engine {
    suspend fun load(spec: ModelSpec)

    /** Streams tokens, then exactly one [TextEvent.Stats]. Cancel by cancelling collection. */
    fun stream(request: ChatRequest): Flow<TextEvent>

    /** Cancels the in-flight generation, if any. */
    fun cancel()
    suspend fun unload()
}

/** A text engine that also accepts [com.techbysh.phonebuddy.core.model.Part.Image]. */
interface VisionTextEngine : TextEngine

enum class EmbedKind { QUERY, DOCUMENT }

interface EmbeddingEngine : Engine {
    val dimensions: Int?
    suspend fun embed(texts: List<String>, modelId: String, kind: EmbedKind = EmbedKind.DOCUMENT): List<FloatArray>
}

interface SttEngine : Engine {
    /** Transcribes 16-bit PCM mono WAV or another container the engine accepts. */
    suspend fun transcribe(audio: ByteArray, mimeType: String, language: String? = null): String
}

interface TtsEngine : Engine {
    /** Speaks or synthesizes; returns encoded audio if the engine produces bytes, else null. */
    suspend fun speak(text: String, voice: String? = null): ByteArray?
    fun stopSpeaking()
}

interface ImageEngine : Engine {
    fun submit(spec: JobSpec): Flow<ImageEvent>
    fun cancel()

    /** Frees loaded weights (local engines) once the queue is empty or memory is tight. */
    suspend fun release() {}

    /**
     * Asks a shared server to unload its models (VRAM), e.g. before a vision model on the same GPU
     * checks the result. Unlike [release] this affects every user of that server, so it is only
     * called when this app is about to need the GPU itself.
     */
    suspend fun freeServerMemory() {}

    /** What this engine's server offers (GPU, templates and why some are unavailable); null for local engines. */
    suspend fun report(): EngineReport? = null
}

data class EngineReport(val title: String, val lines: List<String>)

/** One configured provider and its engines. Built from [ProviderConfig] by a [ProviderFactory]. */
interface Provider {
    val config: ProviderConfig
    val text: TextEngine? get() = null
    val embedding: EmbeddingEngine? get() = null
    val stt: SttEngine? get() = null
    val tts: TtsEngine? get() = null
    val image: ImageEngine? get() = null

    suspend fun listModels(): List<ModelDescriptor>
    suspend fun healthCheck(): ProviderHealth

    /** How to load [modelId]; local providers fill in the file path and backend. */
    fun modelSpec(modelId: String): ModelSpec = ModelSpec(modelId)
    fun close() {}
}

/** Creates providers for the kinds a module supports. Bound into a Hilt set. */
interface ProviderFactory {
    fun supports(config: ProviderConfig): Boolean
    fun create(config: ProviderConfig): Provider
}

class EngineUnavailableException(message: String, cause: Throwable? = null) : Exception(message, cause)
