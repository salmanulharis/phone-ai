package com.techbysh.phonebuddy.core.model

import kotlinx.serialization.Serializable

@Serializable
enum class ProviderKind(val local: Boolean) {
    LITERT_LM(true),
    LLAMA_CPP(true),
    PLATFORM_SPEECH(true),
    LOCAL_IMAGE(true),
    OPENAI_COMPATIBLE(false),
    COMFYUI(false),
}

/** User-configured provider. Secrets are referenced by [apiKeyAlias], never stored here. */
@Serializable
data class ProviderConfig(
    val id: String,
    val kind: ProviderKind,
    val name: String,
    /** Remote providers are PERSONAL (your own box) or CLOUD; local ones are ON_DEVICE. */
    val tier: Tier,
    val baseUrl: String = "",
    val apiKeyAlias: String? = null,
    val enabled: Boolean = true,
    /** Allow plain HTTP, only to loopback/private-LAN hosts. */
    val allowInsecureLan: Boolean = false,
    /** SHA-256 SPKI pins ("sha256/…"); empty = system trust only. */
    val certPins: List<String> = emptyList(),
    /** Model ids the user added manually (remote) in addition to discovered ones. */
    val extraModels: List<String> = emptyList(),
    /** Blended price used for the cloud cost cap; 0 = free/unknown. */
    val centsPerMillionTokens: Int = 0,
    /** OpenAI-compatible speech model ids; null = server default names. */
    val sttModel: String? = null,
    val ttsModel: String? = null,
)

/** A model as the router sees it. */
@Serializable
data class ModelDescriptor(
    val id: String,
    val providerId: String,
    val displayName: String,
    val tier: Tier,
    val capabilities: Set<Capability>,
    val quality: QualityTier,
    val contextTokens: Int,
    /** Approximate resident memory for local models; 0 for remote. */
    val memoryBytes: Long = 0,
)

enum class Health { UNKNOWN, OK, DEGRADED, DOWN }

data class ProviderHealth(val health: Health, val latencyMs: Long? = null, val message: String? = null)
