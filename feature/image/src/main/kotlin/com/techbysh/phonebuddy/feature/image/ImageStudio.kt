package com.techbysh.phonebuddy.feature.image

import com.techbysh.phonebuddy.core.model.PromptFilter
import android.util.Log
import com.techbysh.phonebuddy.core.gateway.PolicySource
import com.techbysh.phonebuddy.core.model.ImageMode
import com.techbysh.phonebuddy.core.model.JobSpec
import com.techbysh.phonebuddy.core.model.Tier
import com.techbysh.phonebuddy.core.storage.AppScope
import com.techbysh.phonebuddy.core.storage.ImageJobEntity
import com.techbysh.phonebuddy.feature.image.plan.IntentPlan
import com.techbysh.phonebuddy.feature.image.plan.PlanSpec
import com.techbysh.phonebuddy.feature.image.plan.RefineAction
import com.techbysh.phonebuddy.feature.image.plan.RefinePolicy
import com.techbysh.phonebuddy.feature.image.plan.Verdict
import com.techbysh.phonebuddy.feature.image.plan.normalized
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.random.Random

enum class StudioState { PLANNING, REVIEW, GENERATING, CHECKING, DONE, FAILED, CANCELLED }

/** One generated candidate; [verdict] is filled once it has been checked. */
data class StudioRound(val jobId: String, val label: String, val verdict: Verdict? = null)

/** "Describe → plan → review → generate → check → refine" session. Kept in memory; its jobs persist in the queue. */
data class StudioSession(
    val id: String,
    val request: String,
    val hasImage: Boolean,
    val hasMask: Boolean,
    val state: StudioState = StudioState.PLANNING,
    val plan: IntentPlan? = null,
    val planInfo: PlanResult? = null,
    val rounds: List<StudioRound> = emptyList(),
    val bestJobId: String? = null,
    /** Vision model used for checks. */
    val checkedWith: String? = null,
    val message: String? = null,
    /** 0 = the deterministic plan; n > 0 re-plans with sampling seed n for a different take on the request. */
    val variation: Int = 0,
) {
    val best: StudioRound? get() = rounds.firstOrNull { it.jobId == bestJobId }
    val busy: Boolean get() = state in setOf(StudioState.PLANNING, StudioState.GENERATING, StudioState.CHECKING)
}

/**
 * The "AI plans, then generates" layer (docs/IMAGE_PLAN.md phases D and E). The planner fills an
 * [IntentPlan], code turns it into job specs, the verifier asks yes/no questions per constraint,
 * and [RefinePolicy] decides the next attempt within a fixed budget. Every candidate stays visible.
 */
@Singleton
class ImageStudio @Inject constructor(
    private val planner: ImagePlanner,
    private val verifier: ImageVerifier,
    private val jobs: ImageJobService,
    private val policy: PolicySource,
    @AppScope private val scope: CoroutineScope,
) {
    private val _sessions = MutableStateFlow<Map<String, StudioSession>>(emptyMap())
    val sessions: StateFlow<Map<String, StudioSession>> = _sessions.asStateFlow()

    /** Input image and painted mask per session (memory only, dropped on dismiss). */
    private val inputs = ConcurrentHashMap<String, Pair<ByteArray?, ByteArray?>>()
    private val running = ConcurrentHashMap<String, Job>()

    private fun set(id: String, f: (StudioSession) -> StudioSession) = _sessions.update { m -> m[id]?.let { m + (id to f(it)) } ?: m }
    fun session(id: String) = _sessions.value[id]

    /** Starts planning in the app scope; the session appears immediately in [sessions]. */
    fun startPlan(request: String, init: ByteArray?, mask: ByteArray?, variation: Int = 0): String {
        val id = open(request, init, mask, variation)
        launchFor(id) { runPlan(id) }
        return id
    }

    /** A new session for the same request and inputs, planned with the next variation seed. Null while [id] is busy. */
    fun variation(id: String): String? {
        val s = session(id)?.takeIf { !it.busy } ?: return null
        val (init, mask) = inputs[id] ?: (null to null)
        return startPlan(s.request, init, mask, s.variation + 1)
    }

    /** Plans and waits for the result (used by chat, which then generates without a review step). */
    suspend fun planNow(request: String, init: ByteArray?, mask: ByteArray?): String {
        val id = open(request, init, mask)
        runPlan(id)
        return id
    }

    private fun open(request: String, init: ByteArray?, mask: ByteArray?, variation: Int = 0): String {
        require(request.isNotBlank()) { "Describe the image first" }
        PromptFilter.check(request, policy.policy.value.nsfwFilter)?.let { throw IllegalArgumentException(it) }
        val id = UUID.randomUUID().toString()
        inputs[id] = init to mask
        _sessions.update { m -> (m + (id to StudioSession(id, request.trim(), init != null, mask != null, variation = variation))).trimOldest() }
        return id
    }

    private suspend fun runPlan(id: String) {
        val s = session(id) ?: return
        val result = planner.plan(s.request, s.hasImage, s.hasMask, variation = s.variation)
        val plan = result.plan.normalized(s.hasImage, s.hasMask, jobs.abilities())
        set(id) { it.copy(state = StudioState.REVIEW, plan = plan, planInfo = result, message = result.note) }
    }

    /** User edits on the plan card (review step). */
    fun updatePlan(id: String, plan: IntentPlan) = set(id) { if (it.state == StudioState.REVIEW) it.copy(plan = plan) else it }

    /** Whether checks should run automatically for this plan (setting on and ≥ 2 constraints). */
    fun autoCheck(plan: IntentPlan) = policy.policy.value.autoCheckImages && plan.constraints.size >= 2

    fun generate(id: String, check: Boolean) {
        val s = session(id) ?: return
        if (s.plan == null || s.busy) return
        // Busy before returning, so awaitIdle() right after generate() waits for the run instead of seeing REVIEW.
        set(id) { it.copy(state = StudioState.GENERATING, message = null) }
        launchFor(id) { runGenerate(id, check) }
    }

    private suspend fun runGenerate(id: String, check: Boolean) {
        val s = session(id) ?: return
        val (init, mask) = inputs[id] ?: (null to null)
        val plan = s.plan!!.normalized(s.hasImage, s.hasMask, jobs.abilities())
        set(id) { it.copy(plan = plan) }
        val first = render(id, specFor(plan, init, mask, seed = -1, emphasis = emptyList(), weightSyntax = true), "First image") ?: return
        set(id) { it.copy(bestJobId = first.id) }
        if (check && plan.constraints.isNotEmpty()) refineLoop(id, plan, first)
        finish(id)
    }

    /** Checks the best image so far and refines it (the "Refine" button). */
    fun refine(id: String) {
        val s = session(id) ?: return
        val plan = s.plan ?: return
        val bestId = s.bestJobId ?: return
        if (s.busy) return
        if (plan.constraints.isEmpty()) {
            set(id) { it.copy(message = "Add at least one constraint to the plan to check against.") }
            return
        }
        // Busy before returning (as in generate), which also blocks a second tap from starting a parallel loop.
        set(id) { it.copy(state = StudioState.CHECKING, message = null) }
        launchFor(id) {
            jobs.awaitFinished(bestId)?.takeIf { it.state == ImageJobService.STATE_DONE }?.let { refineLoop(id, plan, it) }
            finish(id)
        }
    }

    fun cancel(id: String) {
        running.remove(id)?.cancel()
        scope.launch {
            session(id)?.rounds?.forEach { jobs.cancelQueued(it.jobId) }
            set(id, ::stopped)
        }
    }

    fun dismiss(id: String) {
        running.remove(id)?.cancel()
        inputs.remove(id)
        _sessions.update { it - id }
    }

    /** Suspends until the session is no longer busy. */
    suspend fun awaitIdle(id: String): StudioSession? = sessions.map { it[id] }.first { it == null || !it.busy }

    private fun launchFor(id: String, block: suspend () -> Unit) {
        val job = scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                withContext(NonCancellable) { set(id, ::stopped) }
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Studio session failed: ${e.javaClass.simpleName}")
                set(id) { it.copy(state = StudioState.FAILED, message = e.message ?: e.javaClass.simpleName) }
            }
        }
        running[id] = job
        job.invokeOnCompletion { running.remove(id, job) }
    }

    private fun finish(id: String) = set(id) { if (it.busy) it.copy(state = StudioState.DONE) else it }

    /** A stopped run keeps the best finished image (DONE, so it can be refined again); with none yet it is CANCELLED. */
    private fun stopped(s: StudioSession) = when {
        !s.busy -> s
        s.bestJobId != null -> s.copy(state = StudioState.DONE, message = "Stopped; showing the best image so far")
        else -> s.copy(state = StudioState.CANCELLED)
    }

    /** Submits one job and waits for it. Null (and the session marked failed/cancelled) if it did not finish. */
    private suspend fun render(id: String, spec: JobSpec, label: String): ImageJobEntity? {
        set(id) { it.copy(state = StudioState.GENERATING) }
        val jobId = jobs.submit(spec, 1, highQuality = spec.width > 768 || spec.height > 768, deferUntilCharging = false).single()
        set(id) { it.copy(rounds = it.rounds + StudioRound(jobId, label)) }
        val done = jobs.awaitFinished(jobId)
        if (done?.state == ImageJobService.STATE_DONE) return done
        set(id) {
            it.copy(
                state = if (done?.state == ImageJobService.STATE_CANCELLED) StudioState.CANCELLED else StudioState.FAILED,
                message = done?.error ?: "Image job was removed",
            )
        }
        return null
    }

    private suspend fun refineLoop(id: String, plan: IntentPlan, first: ImageJobEntity) {
        val started = System.currentTimeMillis()
        val (init, mask) = inputs[id] ?: (null to null)
        val onDevice = first.tier == Tier.ON_DEVICE.name
        val maxRounds = if (onDevice) RefinePolicy.MAX_ROUNDS_ON_DEVICE else RefinePolicy.MAX_ROUNDS_REMOTE
        // ComfyUI template models (FLUX-class text encoders) take plain language; checkpoints take (word:1.3).
        val weightSyntax = !first.modelId.contains(TEMPLATE_MARKER)

        var best = first
        var bestVerdict = check(id, plan, best) ?: return
        var round = 0
        while (true) {
            if (System.currentTimeMillis() - started > TIME_BUDGET_MS) {
                set(id) { it.copy(message = "Stopped refining: time budget used.") }
                return
            }
            val action = RefinePolicy.next(plan, bestVerdict, round, maxRounds, jobs.abilities().textMask)
            if (action == RefineAction.Stop) {
                if (!bestVerdict.allPassed) set(id) { it.copy(message = "Best result passes ${bestVerdict.passed}/${plan.constraints.size} checks.") }
                return
            }
            round++
            val seed = Random.nextLong(1, 1L shl 31)
            val (spec, label) = when (action) {
                is RefineAction.Reseed ->
                    specFor(plan, init, mask, seed, action.emphasis, weightSyntax) to "Round $round: new seed, stressing ${action.emphasis.joinToString()}"
                is RefineAction.RepaintRegion -> {
                    val bestPng = jobs.result(best.resultPath!!) ?: return
                    val regionPlan = plan.copy(mode = ImageMode.INPAINT, maskTarget = action.maskPrompt)
                    specFor(regionPlan, bestPng, null, seed, action.emphasis, weightSyntax) to "Round $round: repaint ${action.maskPrompt}"
                }
                RefineAction.Stop -> return
            }
            val candidate = render(id, spec, label) ?: return
            val verdict = check(id, plan, candidate) ?: return
            if (RefinePolicy.accept(bestVerdict, verdict)) {
                best = candidate
                bestVerdict = verdict
                set(id) { it.copy(bestJobId = candidate.id) }
            }
        }
    }

    /** Runs the yes/no checks on one finished job and records them; null if no checker is available. */
    private suspend fun check(id: String, plan: IntentPlan, job: ImageJobEntity): Verdict? {
        set(id) { it.copy(state = StudioState.CHECKING) }
        val png = job.resultPath?.let { jobs.result(it) } ?: return null
        val r = verifier.verify(png, plan.constraints)
        set(id) { s ->
            s.copy(
                rounds = s.rounds.map { if (it.jobId == job.id) it.copy(verdict = r.verdict) else it },
                checkedWith = r.model?.displayName ?: s.checkedWith,
                message = r.note ?: s.message,
            )
        }
        return if (r.model == null || r.verdict.answers.all { it == null }) null else r.verdict
    }

    /** Plan → job spec; image modes keep the input image's size. */
    private fun specFor(plan: IntentPlan, init: ByteArray?, mask: ByteArray?, seed: Long, emphasis: List<String>, weightSyntax: Boolean): JobSpec {
        val base = PlanSpec.toJobSpec(plan, seed, emphasis, weightSyntax)
        if (plan.mode == ImageMode.TXT2IMG || init == null) return base
        val (w, h) = ImageSize.of(init) ?: (base.width to base.height)
        return base.copy(initImage = init, mask = mask.takeIf { plan.mode == ImageMode.INPAINT }, width = w / 8 * 8, height = h / 8 * 8)
    }

    private fun Map<String, StudioSession>.trimOldest(): Map<String, StudioSession> =
        if (size <= MAX_SESSIONS) this else entries.drop(size - MAX_SESSIONS).associate { it.key to it.value }.also { kept ->
            (keys - kept.keys).forEach { inputs.remove(it) }
        }

    companion object {
        private const val TAG = "ImageStudio"
        private const val MAX_SESSIONS = 10
        private const val TIME_BUDGET_MS = 15 * 60_000L

        /** Marks ComfyUI template models in model ids (see remote/comfyui ComfyTemplates). */
        const val TEMPLATE_MARKER = ":tpl:"
    }
}

/** Reads PNG/JPEG dimensions without decoding pixels. */
internal object ImageSize {
    fun of(bytes: ByteArray): Pair<Int, Int>? {
        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.size, o)
        return if (o.outWidth > 0 && o.outHeight > 0) o.outWidth to o.outHeight else null
    }
}
