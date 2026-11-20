package com.techbysh.phonebuddy.core.modelmanager

import com.techbysh.phonebuddy.core.gateway.ModelFormat
import com.techbysh.phonebuddy.core.model.Backend
import com.techbysh.phonebuddy.core.model.Capability
import com.techbysh.phonebuddy.core.model.DeviceTier
import com.techbysh.phonebuddy.core.model.HardwareProfile
import com.techbysh.phonebuddy.core.model.QualityTier
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

@Serializable
data class CatalogFile(
    val name: String,
    val url: String,
    val sizeBytes: Long,
    /** Null only for gated files; resolved from the Hugging Face API with the user's token. */
    val sha256: String? = null,
    /** "model" (default) or "mmproj". */
    val role: String = "model",
)

@Serializable
data class SocVariant(val socModel: String, val file: CatalogFile, val backend: Backend)

@Serializable
data class EmbeddingInfo(val queryPrefix: String = "", val documentPrefix: String = "")

@Serializable
data class CatalogEntry(
    val id: String,
    val displayName: String,
    val format: ModelFormat,
    val files: List<CatalogFile>,
    /** NPU builds are chip-specific; picked when the SoC matches. */
    val socVariants: List<SocVariant> = emptyList(),
    val license: String,
    val requiredBackends: List<Backend>,
    val capabilities: Set<Capability>,
    val quality: QualityTier,
    val contextTokens: Int,
    val memoryBytes: Long,
    val minDeviceTier: DeviceTier = DeviceTier.LOW,
    val gated: Boolean = false,
    val hfRepo: String? = null,
    val embedding: EmbeddingInfo? = null,
    val imagePreset: com.techbysh.phonebuddy.core.model.ImagePreset? = null,
) {
    val totalBytes: Long get() = files.sumOf { it.sizeBytes }

    /** Files to download for this device: the SoC-specific variant replaces the generic model file. */
    fun filesFor(profile: HardwareProfile?): List<CatalogFile> {
        val v = variantFor(profile) ?: return files
        return files.map { if (it.role == "model") v.file else it }
    }

    fun variantFor(profile: HardwareProfile?): SocVariant? =
        profile?.let { p -> socVariants.firstOrNull { it.socModel.equals(p.socModel, ignoreCase = true) } }
}

@Serializable
data class Catalog(val version: Int, val models: List<CatalogEntry>)

object CatalogParser {
    private val json = Json { ignoreUnknownKeys = true }
    private val idPattern = Regex("^[a-z0-9][a-z0-9._-]{1,80}$")
    private val namePattern = Regex("^[A-Za-z0-9][A-Za-z0-9._-]{0,200}$")
    private val shaPattern = Regex("^[0-9a-f]{64}$")

    /**
     * Parses and validates a catalog. Remote catalogs are untrusted: invalid entries are dropped
     * rather than failing the whole catalog, and every URL must be HTTPS.
     */
    fun parse(text: String): Catalog {
        val raw = json.decodeFromString(Catalog.serializer(), text)
        return raw.copy(models = raw.models.filter { validate(it) == null })
    }

    fun validate(e: CatalogEntry): String? {
        if (!idPattern.matches(e.id)) return "bad id"
        if (e.files.isEmpty()) return "no files"
        val all = e.files + e.socVariants.map { it.file }
        for (f in all) {
            if (!namePattern.matches(f.name) || ".." in f.name) return "bad file name ${f.name}"
            if (!f.url.startsWith("https://")) return "non-HTTPS url"
            if (f.sizeBytes <= 0) return "bad size"
            if (f.sha256 == null && !e.gated) return "missing sha256"
            if (f.sha256 != null && !shaPattern.matches(f.sha256)) return "bad sha256"
        }
        if (e.memoryBytes <= 0 || e.contextTokens <= 0) return "bad limits"
        if (e.format == ModelFormat.SD_GGUF && e.imagePreset == null) return "diffusion model without preset"
        return null
    }
}
