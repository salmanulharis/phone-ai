package com.techbysh.phonebuddy.core.gateway

import com.techbysh.phonebuddy.core.model.Capability
import com.techbysh.phonebuddy.core.model.DeviceState
import com.techbysh.phonebuddy.core.model.HardwareProfile
import com.techbysh.phonebuddy.core.model.ProviderConfig
import com.techbysh.phonebuddy.core.model.QualityTier
import com.techbysh.phonebuddy.core.model.UserPolicy
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow

/** Model file formats the local engines understand. */
enum class ModelFormat {
    LITERTLM,
    /** llama.cpp GGUF (text, vision, embeddings). */
    GGUF,
    MEDIAPIPE_TFLITE,
    /** stable-diffusion.cpp GGUF (diffusion models). */
    SD_GGUF,
    /** ESRGAN upscaler weights (.pth). */
    ESRGAN,
}

/** A verified model file on disk, published by the model manager. */
data class InstalledModel(
    val id: String,
    val displayName: String,
    val format: ModelFormat,
    val path: String,
    val sizeBytes: Long,
    val capabilities: Set<Capability>,
    val quality: QualityTier,
    val contextTokens: Int,
    /** Estimated resident memory when loaded. */
    val memoryBytes: Long,
    val lastUsedMillis: Long,
    /** Multimodal projector for llama.cpp vision models. */
    val mmprojPath: String? = null,
    /** Instruction prefixes some embedding models require. */
    val queryPrefix: String = "",
    val documentPrefix: String = "",
    val imagePreset: com.techbysh.phonebuddy.core.model.ImagePreset? = null,
)

interface InstalledModels {
    val installed: StateFlow<List<InstalledModel>>
    fun markUsed(modelId: String)
}

interface ProviderConfigSource {
    val configs: Flow<List<ProviderConfig>>
}

interface SecretSource {
    /** Returns the decrypted secret or null. Callers must never log the result. */
    suspend fun secret(alias: String): String?
}

interface PolicySource {
    val policy: StateFlow<UserPolicy>
    suspend fun recordCloudSpend(cents: Int)
}

interface DeviceStateSource {
    val state: StateFlow<DeviceState>
    val profile: StateFlow<HardwareProfile?>

    /** Bytes local models may keep resident (30% of RAM by default). */
    fun residentBudgetBytes(): Long
}
