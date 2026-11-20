package com.techbysh.phonebuddy.core.modelmanager

import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkInfo
import androidx.work.WorkManager
import androidx.work.workDataOf
import com.techbysh.phonebuddy.core.gateway.DeviceStateSource
import com.techbysh.phonebuddy.core.gateway.InstalledModel
import com.techbysh.phonebuddy.core.gateway.InstalledModels
import com.techbysh.phonebuddy.core.gateway.ModelFormat
import com.techbysh.phonebuddy.core.model.Capability
import com.techbysh.phonebuddy.core.model.QualityTier
import com.techbysh.phonebuddy.core.network.DownloadHttp
import com.techbysh.phonebuddy.core.storage.AppScope
import com.techbysh.phonebuddy.core.storage.InstalledModelDao
import com.techbysh.phonebuddy.core.storage.InstalledModelEntity
import com.techbysh.phonebuddy.core.storage.SecretStore
import com.techbysh.phonebuddy.core.storage.SettingsStore
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.Request
import java.io.File
import javax.inject.Inject
import javax.inject.Singleton

sealed interface DownloadState {
    data object Queued : DownloadState
    data class Running(val done: Long, val total: Long) : DownloadState
    data class Failed(val message: String) : DownloadState
}

/** Catalog, downloads, verification, disk quota and LRU eviction for local model files. */
@Singleton
class ModelManager @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: InstalledModelDao,
    private val settings: SettingsStore,
    private val secrets: SecretStore,
    private val device: DeviceStateSource,
    @AppScope private val scope: CoroutineScope,
) : InstalledModels {

    private val downloader = Downloader(DownloadHttp.client)
    private val modelsDir = File(context.filesDir, "models").apply { mkdirs() }
    private val work = WorkManager.getInstance(context)

    private val _catalog = MutableStateFlow(loadBundledCatalog())
    val catalog: StateFlow<List<CatalogEntry>> = _catalog.asStateFlow()

    override val installed: StateFlow<List<InstalledModel>> =
        dao.observeAll().map { list -> list.filter { File(it.path).exists() }.map(::toModel) }
            .stateIn(scope, SharingStarted.Eagerly, emptyList())

    /** Model ids the residency manager has loaded; never evicted. */
    @Volatile var protectedIds: Set<String> = emptySet()

    val downloads: Flow<Map<String, DownloadState>> =
        work.getWorkInfosByTagFlow(TAG).map { infos ->
            infos.filter { !it.state.isFinished || it.state == WorkInfo.State.FAILED }
                .associate { info ->
                    val id = info.tags.first { it.startsWith(ID_TAG) }.removePrefix(ID_TAG)
                    id to when (info.state) {
                        WorkInfo.State.RUNNING -> DownloadState.Running(
                            info.progress.getLong(ModelDownloadWorker.KEY_DONE, 0),
                            info.progress.getLong(ModelDownloadWorker.KEY_TOTAL, 0),
                        )
                        WorkInfo.State.FAILED -> DownloadState.Failed(info.outputData.getString(ModelDownloadWorker.KEY_ERROR) ?: "Failed")
                        else -> DownloadState.Queued
                    }
                }
        }

    override fun markUsed(modelId: String) {
        scope.launch { dao.touch(modelId, System.currentTimeMillis()) }
    }

    fun entry(id: String) = _catalog.value.firstOrNull { it.id == id }

    /** Enqueues a user-initiated, resumable download. */
    suspend fun install(entryId: String) {
        val wifiOnly = settings.policy.value.wifiOnlyDownloads
        val req = OneTimeWorkRequestBuilder<ModelDownloadWorker>()
            .setInputData(workDataOf(ModelDownloadWorker.KEY_ID to entryId))
            .setConstraints(
                Constraints.Builder()
                    .setRequiredNetworkType(if (wifiOnly) NetworkType.UNMETERED else NetworkType.CONNECTED)
                    .setRequiresStorageNotLow(true)
                    .build(),
            )
            .addTag(TAG).addTag(ID_TAG + entryId)
            .build()
        work.enqueueUniqueWork("download-$entryId", ExistingWorkPolicy.KEEP, req)
    }

    fun cancelDownload(entryId: String) {
        work.cancelUniqueWork("download-$entryId")
    }

    suspend fun delete(id: String) = withContext(Dispatchers.IO) {
        File(modelsDir, id).deleteRecursively()
        dao.delete(id)
    }

    /** Runs inside [ModelDownloadWorker]. */
    internal suspend fun performDownload(entryId: String, onProgress: suspend (Long, Long) -> Unit) {
        val e = entry(entryId) ?: throw VerificationException("Unknown model $entryId")
        val profile = device.profile.value
        val files = e.filesFor(profile)
        val total = files.sumOf { it.sizeBytes }
        ensureSpace(total, protect = setOf(e.id))
        val token = if (e.gated) secrets.secret(HF_TOKEN_ALIAS) else null
        if (e.gated && token == null) throw VerificationException("${e.displayName} is gated: add a Hugging Face token in Settings")
        val dir = File(modelsDir, e.id).apply { mkdirs() }
        var before = 0L
        val paths = mutableMapOf<String, String>()
        for (f in files) {
            val sha = f.sha256 ?: downloader.resolveHfSha256(e.hfRepo ?: throw VerificationException("No repo for gated file"), f.name, token)
            val dest = File(dir, f.name)
            downloader.download(f, dest, sha, e.format, token) { done, _ -> onProgress(before + done, total) }
            before += f.sizeBytes
            paths[f.role] = dest.absolutePath
        }
        val now = System.currentTimeMillis()
        dao.upsert(
            InstalledModelEntity(
                id = e.id, displayName = e.displayName, format = e.format.name,
                path = paths.getValue("model"), sizeBytes = total,
                sha256 = files.first { it.role == "model" }.sha256.orEmpty(),
                capabilities = e.capabilities.map { it.name }, quality = e.quality.name,
                contextTokens = e.contextTokens, memoryBytes = e.memoryBytes,
                installedAt = now, lastUsedAt = now, mmprojPath = paths["mmproj"],
                queryPrefix = e.embedding?.queryPrefix.orEmpty(), documentPrefix = e.embedding?.documentPrefix.orEmpty(),
                presetJson = e.imagePreset?.let { kotlinx.serialization.json.Json.encodeToString(com.techbysh.phonebuddy.core.model.ImagePreset.serializer(), it) },
            ),
        )
        Log.i(LOG, "Installed ${e.id} (${total shr 20} MiB)")
    }

    /** Evicts least-recently-used models (never [protect] or [protectedIds]) until [bytes] fit the quota and disk. */
    suspend fun ensureSpace(bytes: Long, protect: Set<String> = emptySet()) {
        val quota = quotaBytes()
        var used = dao.leastRecentlyUsedFirst().sumOf { it.sizeBytes }
        val keep = protect + protectedIds
        for (m in dao.leastRecentlyUsedFirst()) {
            val freeDisk = modelsDir.usableSpace - DISK_RESERVE
            if (used + bytes <= quota && bytes <= freeDisk) return
            if (m.id in keep) continue
            Log.i(LOG, "Evicting ${m.id} (LRU) to make room")
            delete(m.id)
            used -= m.sizeBytes
        }
        if (used + bytes > quota) throw VerificationException("Model storage quota exceeded; delete a model or raise the quota")
        if (bytes > modelsDir.usableSpace - DISK_RESERVE) throw VerificationException("Not enough free storage")
    }

    suspend fun quotaBytes(): Long = settings.string(QUOTA_KEY).first()?.toLongOrNull() ?: DEFAULT_QUOTA

    suspend fun setQuotaBytes(bytes: Long) = settings.setString(QUOTA_KEY, bytes.toString())

    /** Pulls an updated catalog from the user-configured HTTPS URL; invalid entries are dropped. */
    suspend fun refreshCatalog(): Result<Int> = withContext(Dispatchers.IO) {
        val url = settings.string(CATALOG_URL_KEY).first() ?: return@withContext Result.success(_catalog.value.size)
        runCatching {
            val text = DownloadHttp.client.newCall(Request.Builder().url(url).build()).execute().use { r ->
                if (!r.isSuccessful) throw VerificationException("Catalog HTTP ${r.code}")
                r.body.string()
            }
            val remote = CatalogParser.parse(text).models
            // Remote entries override bundled ones with the same id.
            _catalog.value = (remote + _catalog.value.filter { b -> remote.none { it.id == b.id } })
            _catalog.value.size
        }
    }

    private fun loadBundledCatalog(): List<CatalogEntry> =
        context.assets.open("model_catalog.json").bufferedReader().use { CatalogParser.parse(it.readText()).models }

    private fun toModel(e: InstalledModelEntity) = InstalledModel(
        id = e.id, displayName = e.displayName, format = ModelFormat.valueOf(e.format), path = e.path,
        sizeBytes = e.sizeBytes, capabilities = e.capabilities.mapNotNull { runCatching { Capability.valueOf(it) }.getOrNull() }.toSet(),
        quality = QualityTier.valueOf(e.quality), contextTokens = e.contextTokens, memoryBytes = e.memoryBytes,
        lastUsedMillis = e.lastUsedAt, mmprojPath = e.mmprojPath, queryPrefix = e.queryPrefix, documentPrefix = e.documentPrefix,
        imagePreset = e.presetJson?.let {
            runCatching { kotlinx.serialization.json.Json.decodeFromString(com.techbysh.phonebuddy.core.model.ImagePreset.serializer(), it) }.getOrNull()
        },
    )

    companion object {
        const val TAG = "model-download"
        const val ID_TAG = "model:"
        const val HF_TOKEN_ALIAS = "huggingface_token"
        const val CATALOG_URL_KEY = "catalog_url"
        private const val QUOTA_KEY = "model_quota_bytes"
        const val DEFAULT_QUOTA = 12L shl 30
        private const val DISK_RESERVE = 1L shl 30
        private const val LOG = "ModelManager"
    }
}
