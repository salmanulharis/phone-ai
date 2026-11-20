package com.techbysh.phonebuddy.core.model

import kotlinx.serialization.Serializable

/** Where a request runs. The UI shows this on every answer. */
@Serializable
enum class Tier(val label: String) {
    ON_DEVICE("On device"),
    PERSONAL("Personal compute"),
    CLOUD("Cloud"),
}

/** The compute backend an engine actually ended up on (not the one it asked for). */
@Serializable
enum class Backend { CPU, GPU, NPU, REMOTE, UNKNOWN }

@Serializable
enum class Capability {
    TEXT, VISION, TOOLS, EMBEDDING, STT, TTS, IMAGE_GEN, UPSCALE,

    /** Text engine can constrain output to a JSON schema / grammar (llama.cpp GBNF, OpenAI response_format). */
    STRUCTURED_OUTPUT,

    /** Image engine follows edit instructions on an input image ("make the sky purple"). */
    IMAGE_EDIT,

    /** Image engine can build an inpaint mask from words ("the sky") instead of a painted mask. */
    TEXT_MASK,
}

/** Rough quality bucket used by the router; higher is better. */
@Serializable
enum class QualityTier { SMALL, MEDIUM, LARGE, FRONTIER }

/** Device class derived from the hardware probe. */
@Serializable
enum class DeviceTier { LOW, MID, HIGH, FLAGSHIP }

/** Engine-reported runtime facts, surfaced in the performance panel and on every answer. */
@Serializable
data class EngineStatus(
    val tier: Tier,
    val requestedBackend: Backend,
    val actualBackend: Backend,
    val memoryBytes: Long = 0,
    val note: String? = null,
)

/** Per-response usage. Rates are null when the engine cannot measure them. */
@Serializable
data class Usage(
    val promptTokens: Int? = null,
    val completionTokens: Int? = null,
    val timeToFirstTokenMs: Long? = null,
    val tokensPerSecond: Double? = null,
    val totalMs: Long? = null,
)
