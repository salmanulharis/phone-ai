package com.techbysh.phonebuddy.feature.image

import com.techbysh.phonebuddy.core.model.PromptFilter
import android.content.Context
import android.util.Log
import androidx.work.Constraints
import androidx.work.ExistingWorkPolicy
import androidx.work.NetworkType
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import com.techbysh.phonebuddy.core.gateway.Candidate
import com.techbysh.phonebuddy.core.gateway.ChatOrchestrator
import com.techbysh.phonebuddy.core.gateway.PriorityScheduler
import com.techbysh.phonebuddy.core.gateway.ProviderRegistry
import com.techbysh.phonebuddy.core.gateway.RouteDecision
import com.techbysh.phonebuddy.core.gateway.RouteRequest
import com.techbysh.phonebuddy.core.gateway.Router
import com.techbysh.phonebuddy.core.gateway.TaskKind
import com.techbysh.phonebuddy.core.gateway.WorkPriority
import com.techbysh.phonebuddy.core.model.Capability
import com.techbysh.phonebuddy.core.model.ImageEvent
import com.techbysh.phonebuddy.core.model.ImageMode
import com.techbysh.phonebuddy.core.model.JobSpec
import com.techbysh.phonebuddy.core.storage.EncryptedFiles
import com.techbysh.phonebuddy.core.storage.ImageJobDao
import com.techbysh.phonebuddy.core.storage.ImageJobEntity
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.Json
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

/**
 * Persistent image job queue (encrypted DB). On-device jobs are drained in the app's process
 * scope: JobScheduler stops regular workers after a time window, and minute-long local renders
 * would be cut off. [ImageQueueWorker] drains remote jobs (foreground dataSync), charger-gated
 * batches, and anything left after process death. One [drainLock] serialises all drainers.
 */
@Singleton
class ImageJobService @Inject constructor(
    @ApplicationContext private val context: Context,
    private val dao: ImageJobDao,
    private val files: EncryptedFiles,
    private val registry: ProviderRegistry,
    private val orchestrator: ChatOrchestrator,
    private val scheduler: PriorityScheduler,
    private val policy: com.techbysh.phonebuddy.core.gateway.PolicySource,
    @com.techbysh.phonebuddy.core.storage.AppScope private val appScope: kotlinx.coroutines.CoroutineScope,
) {
    private val router = Router()
    private val json = Json { ignoreUnknownKeys = true }
    private val running = ConcurrentHashMap<String, Job>()

    /** One drainer per process: the queue worker and the charger-gated worker can run at once. */
    private val drainLock = kotlinx.coroutines.sync.Mutex()

    /** Cancels requested before a claimed job registered its coroutine (closes that race). */
    private val cancelRequested = ConcurrentHashMap.newKeySet<String>()

    /** Latest step preview per running job (memory only). */
    private val _previews = MutableStateFlow<Map<String, ByteArray>>(emptyMap())
    val previews: StateFlow<Map<String, ByteArray>> = _previews.asStateFlow()

    val jobs = dao.observeAll()
    val imageModels = registry.candidates.map { list -> list.filter { Capability.IMAGE_GEN in it.model.capabilities } }

    /** Queues [count] jobs (seed + i). Returns the job ids. */
    suspend fun submit(spec: JobSpec, count: Int, highQuality: Boolean, deferUntilCharging: Boolean): List<String> {
        spec.validate()?.let { throw IllegalArgumentException(it) }
        PromptFilter.check(spec.prompt, policy.policy.value.nsfwFilter)
            ?.let { throw IllegalArgumentException(it) }
        // Right after process start the registry may not have listed models yet: refresh once.
        if (registry.candidates.value.none { Capability.IMAGE_GEN in it.model.capabilities }) registry.refresh()
        val model = pickModel(spec, highQuality)
        val initName = spec.initImage?.let { files.write(it) }
        val maskName = spec.mask?.let { files.write(it) }
        val ids = (0 until count.coerceIn(1, 8)).map { i ->
            val seed = if (spec.seed < 0) -1 else spec.seed + i
            val id = UUID.randomUUID().toString()
            dao.upsert(
                ImageJobEntity(
                    id = id, createdAt = System.currentTimeMillis() + i, providerId = model.providerId, modelId = model.id,
                    specJson = json.encodeToString(JobSpec.serializer(), spec.copy(initImage = null, mask = null, seed = seed, modelId = model.id)),
                    initImagePath = initName, maskPath = maskName,
                    state = if (deferUntilCharging && count > 1) STATE_WAITING_CHARGER else STATE_QUEUED,
                    deferredBatch = deferUntilCharging && count > 1,
                ),
            )
            id
        }
        if (registry.provider(model.providerId)?.config?.kind?.local == true) drainInProcess() else kick(context)
        return ids
    }

    private fun pickModel(spec: JobSpec, highQuality: Boolean): com.techbysh.phonebuddy.core.model.ModelDescriptor {
        val kind = when {
            spec.mode != ImageMode.TXT2IMG -> TaskKind.IMAGE_EDIT
            highQuality || spec.width > 768 || spec.height > 768 -> TaskKind.IMAGE_HIGH_QUALITY
            else -> TaskKind.IMAGE_DRAFT
        }
        val candidates: List<Candidate> = registry.candidates.value.filter { Capability.IMAGE_GEN in it.model.capabilities }
        val needs = spec.requiredCapabilities
        val preferred = candidates.firstOrNull { it.model.id == spec.modelId && it.model.capabilities.containsAll(needs) }
        if (preferred != null) return preferred.model
        val ctx = orchestrator.context().copy(candidates = candidates)
        return when (val d = router.route(RouteRequest(kind, promptTokens = 0, requires = needs), ctx)) {
            is RouteDecision.Selected -> d.model
            is RouteDecision.Blocked -> throw IllegalStateException(
                if (candidates.isNotEmpty() && Capability.UPSCALE in needs && candidates.none { Capability.UPSCALE in it.model.capabilities })
                    "No upscaler available: install Real-ESRGAN on the Models tab (high-tier phones) or add a ComfyUI server with an upscale model."
                else if (candidates.isNotEmpty() && Capability.IMAGE_EDIT in needs && candidates.none { Capability.IMAGE_EDIT in it.model.capabilities })
                    "Instruction edits need a ComfyUI server with an edit model (e.g. FLUX.2 klein)."
                else if (candidates.isEmpty()) "No image generator is configured. Download SDXS on the Models tab or add a ComfyUI server in Settings → Providers." else d.reason,
            )
        }
    }

    /** Drains QUEUED jobs in the app process (used for on-device providers). */
    fun drainInProcess() {
        appScope.launch { drain(charging = false) { _, _, _ -> } }
    }

    fun cancel(id: String) {
        running[id]?.cancel()
    }

    /**
     * Marks the job cancelled immediately (what the user sees) and stops it. On-device engines can
     * only stop between diffusion steps; a step already running finishes and its result is dropped.
     */
    suspend fun cancelQueued(id: String) {
        val j = dao.get(id) ?: return
        if (j.state in setOf(STATE_DONE, STATE_FAILED, STATE_CANCELLED)) return
        dao.upsert(j.copy(state = STATE_CANCELLED))
        if (j.state == STATE_RUNNING) {
            cancelRequested += id
            cancel(id)
        }
    }

    suspend fun delete(id: String) {
        cancel(id)
        dao.get(id)?.let { j -> j.resultPath?.let { files.delete(it) } }
        dao.delete(id)
    }

    suspend fun result(name: String) = files.read(name)

    /** Suspends until job [id] is done, failed or cancelled (or deleted: null). */
    suspend fun awaitFinished(id: String): ImageJobEntity? =
        jobs.map { list -> list.firstOrNull { it.id == id } }
            .first { it == null || it.state in TERMINAL }

    /** Image engine abilities across the providers that are configured now (for plan normalisation). */
    fun abilities(): com.techbysh.phonebuddy.feature.image.plan.EngineAbilities {
        val caps = registry.candidates.value.filter { Capability.IMAGE_GEN in it.model.capabilities }.flatMap { it.model.capabilities }.toSet()
        return com.techbysh.phonebuddy.feature.image.plan.EngineAbilities(
            edit = Capability.IMAGE_EDIT in caps, textMask = Capability.TEXT_MASK in caps, upscale = Capability.UPSCALE in caps,
        )
    }

    /** What each remote image server offers (GPU, VRAM, templates), for the capabilities card. */
    suspend fun serverReports(): List<com.techbysh.phonebuddy.core.gateway.EngineReport> =
        registry.providers.value.values.filter { it.config.enabled }.mapNotNull { p -> runCatching { p.image?.report() }.getOrNull() }

    fun specOf(j: ImageJobEntity): JobSpec = json.decodeFromString(JobSpec.serializer(), j.specJson)

    /** True if a queued job targets a remote provider (the worker then needs a foreground service). */
    internal suspend fun hasRemoteWork(): Boolean = dao.unfinished().any { registry.provider(it.providerId)?.config?.kind?.local == false }

    /** Called by the worker; processes queued jobs one by one at IMAGE priority, then frees local engines. */
    internal suspend fun drain(charging: Boolean, onProgress: suspend (String, Int, Int) -> Unit) = drainLock.withLock {
        try {
            drainQueue(charging, onProgress)
        } finally {
            // Safe: no job can be running outside this lock.
            registry.providers.value.values.mapNotNull { it.image }.forEach { runCatching { it.release() } }
        }
    }

    private suspend fun drainQueue(charging: Boolean, onProgress: suspend (String, Int, Int) -> Unit) {
        // Jobs interrupted mid-run by process death go back to the queue.
        dao.unfinished().filter { it.state == STATE_RUNNING && running[it.id] == null }.forEach { dao.upsert(it.copy(state = STATE_QUEUED)) }
        while (true) {
            val wanted = if (charging) STATE_WAITING_CHARGER else STATE_QUEUED
            val next = dao.unfinished().firstOrNull { it.state == wanted } ?: return
            // Claim atomically; a lost claim means another drainer took it, so look again.
            if (dao.claim(next.id) == 1) run(next.copy(state = STATE_RUNNING), onProgress)
        }
    }

    private suspend fun run(job: ImageJobEntity, onProgress: suspend (String, Int, Int) -> Unit) = coroutineScope {
        val provider = registry.provider(job.providerId)
        val engine = provider?.image
        if (engine == null) {
            dao.upsert(job.copy(state = STATE_FAILED, error = "Provider ${job.providerId} is not available"))
            return@coroutineScope
        }
        val spec = specOf(job).copy(
            initImage = job.initImagePath?.let { files.read(it) },
            mask = job.maskPath?.let { files.read(it) },
        )
        val start = System.currentTimeMillis()
        if (cancelRequested.remove(job.id)) {
            dao.upsert(job.copy(state = STATE_CANCELLED))
            return@coroutineScope
        }
        val worker = launch {
            try {
                scheduler.run(WorkPriority.IMAGE) {
                    engine.submit(spec).collect { e ->
                        when (e) {
                            is ImageEvent.Queued -> Unit
                            is ImageEvent.Progress -> {
                                dao.progress(job.id, STATE_RUNNING, e.step, e.totalSteps)
                                onProgress(job.id, e.step, e.totalSteps)
                            }
                            is ImageEvent.Preview -> _previews.update { it + (job.id to e.jpegOrPng) }
                            is ImageEvent.Result -> {
                                val current = dao.get(job.id) ?: job
                                // A cancel that arrived during the last (uninterruptible) step wins.
                                if (current.state != STATE_CANCELLED) {
                                    val name = files.write(e.png)
                                    dao.upsert(
                                        current.copy(
                                            state = STATE_DONE, resultPath = name, seed = e.seed, tier = e.status.tier.name,
                                            backend = e.status.actualBackend.name, durationMs = System.currentTimeMillis() - start,
                                        ),
                                    )
                                }
                            }
                        }
                    }
                }
            } catch (e: CancellationException) {
                // A user cancel already stored CANCELLED. Any other cancellation is the system
                // stopping the drainer (worker stopped, scope ending): put the job back in the queue.
                // DB writes opt out of cancellation, or they would not happen at all.
                withContext(NonCancellable) {
                    val current = dao.get(job.id) ?: job
                    if (current.state != STATE_CANCELLED) dao.upsert(current.copy(state = job.originalWaitingState()))
                }
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Image job failed: ${e.javaClass.simpleName}")
                withContext(NonCancellable) {
                    val current = dao.get(job.id) ?: job
                    if (current.state != STATE_CANCELLED) {
                        dao.upsert(current.copy(state = STATE_FAILED, error = e.message ?: e.javaClass.simpleName))
                    }
                }
            } finally {
                _previews.update { it - job.id }
            }
        }
        running[job.id] = worker
        if (cancelRequested.remove(job.id)) worker.cancel()
        try {
            worker.join()
        } finally {
            running.remove(job.id)
            cancelRequested.remove(job.id)
        }
    }

    /** Charger-gated batch jobs return to waiting for the charger; everything else to the queue. */
    private fun ImageJobEntity.originalWaitingState() = if (deferredBatch) STATE_WAITING_CHARGER else STATE_QUEUED

    companion object {
        private const val TAG = "ImageJobs"
        const val STATE_QUEUED = "QUEUED"
        const val STATE_WAITING_CHARGER = "WAITING_CHARGER"
        const val STATE_RUNNING = "RUNNING"
        const val STATE_DONE = "DONE"
        const val STATE_FAILED = "FAILED"
        const val STATE_CANCELLED = "CANCELLED"
        val TERMINAL = setOf(STATE_DONE, STATE_FAILED, STATE_CANCELLED)
        private const val WORK = "image-queue"
        private const val WORK_CHARGING = "image-queue-charging"

        /**
         * Starts the queue worker, plus one gated on the charger for deferred batches. No network
         * constraint: on-device jobs need none, and remote jobs fail fast with a clear error offline.
         */
        fun kick(context: Context) {
            val wm = WorkManager.getInstance(context)
            wm.enqueueUniqueWork(WORK, ExistingWorkPolicy.KEEP, OneTimeWorkRequestBuilder<ImageQueueWorker>().build())
            wm.enqueueUniqueWork(
                WORK_CHARGING, ExistingWorkPolicy.KEEP,
                OneTimeWorkRequestBuilder<ImageQueueWorker>()
                    .setConstraints(Constraints.Builder().setRequiresCharging(true).build())
                    .addTag(ImageQueueWorker.TAG_CHARGING)
                    .build(),
            )
        }
    }
}
