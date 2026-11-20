package com.techbysh.phonebuddy

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.techbysh.phonebuddy.core.model.Capability
import com.techbysh.phonebuddy.core.model.Health
import com.techbysh.phonebuddy.core.model.ProviderConfig
import com.techbysh.phonebuddy.core.model.ProviderKind
import com.techbysh.phonebuddy.core.model.Tier
import com.techbysh.phonebuddy.core.modelmanager.DownloadState
import com.techbysh.phonebuddy.feature.image.ImagePlanner
import com.techbysh.phonebuddy.feature.image.StudioState
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters

/**
 * Phase D and E exit criteria on a real phone: planner JSON validity on a 50-prompt set (local
 * grammar-constrained model and PC model) with latency, and verify-and-refine before/after.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class PlanAndRefineTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val app = EntryPointAccessors.fromApplication(ctx, IntegrationEntryPoint::class.java)
    private val localPlanner = "qwen3-0.6b-gguf-q8"
    private val vlm = "smolvlm-500m-gguf-q8"
    private val ollama = ProviderConfig(
        "e2e-ollama", ProviderKind.OPENAI_COMPATIBLE, "Ollama (e2e)", Tier.PERSONAL, "http://127.0.0.1:11434/v1", allowInsecureLan = true,
    )

    /** 40 text requests and 10 with an input image, from short to messy. */
    private val textPrompts = listOf(
        "a red fox in the snow", "draw me a cozy cabin in snowy woods at night, watercolor", "cyberpunk city street at night with neon signs, wide",
        "portrait of an old fisherman, photo, high quality", "a cute robot watering plants, 3d render", "anime girl with a katana under cherry blossoms",
        "two cats sleeping on a sofa", "a lighthouse in a storm, oil painting", "minimal logo of a mountain and sun", "a bowl of ramen, top view, photo",
        "quick sketch of a horse", "a dragon flying over a castle at sunset, epic", "phone wallpaper of a calm lake at dawn", "a vintage red car on a cobblestone street",
        "an astronaut riding a bicycle on the moon", "a treehouse in a giant oak, children's book illustration", "close-up of a dew drop on a leaf, macro photo",
        "a busy market in Marrakech, painting", "isometric pixel art of a small farm", "a snowy mountain range, panoramic",
        "three red apples on a wooden table", "a samurai cat, ukiyo-e style", "sunflowers field under a blue sky", "a steampunk airship above the clouds",
        "a girl reading a book by the window, rainy day", "a futuristic train station, 3d", "a teddy bear in a spacesuit", "an underwater coral reef with turtles",
        "a cup of coffee with latte art, photo, draft", "an owl perched on a branch at night", "Make me a poster of a jazz festival",
        "/image a glass of orange juice on a beach table", "a medieval knight portrait, painting, vertical", "a cozy library with a fireplace",
        "a hot air balloon over the desert, cinematic", "a frog wearing a crown", "a futuristic sports car, studio lighting", "a waterfall in a jungle, high detail",
        "a map of a fantasy island", "a bonsai tree in a ceramic pot, minimal",
    )
    private val imagePrompts = listOf(
        "make the sky purple", "turn this photo into an anime drawing", "upscale this image", "extend the picture to the left and right",
        "remove the car", "make it look like winter", "change the shirt to red", "add a rainbow in the sky", "make it a watercolor painting",
        "replace the dog with a cat",
    )
    private val prompts = textPrompts.map { it to false } + imagePrompts.map { it to true }

    private suspend fun ensureModel(id: String) {
        if (app.models().installed.value.none { it.id == id }) {
            app.settings().updatePolicy { it.copy(wifiOnlyDownloads = false) }
            app.models().install(id)
            withTimeout(30 * 60_000) {
                while (app.models().installed.value.none { it.id == id }) {
                    (app.models().downloads.first()[id] as? DownloadState.Failed)?.let { error("download failed: ${it.message}") }
                    delay(1_000)
                }
            }
        }
        withTimeout(30_000) { while (app.registry().candidates.value.none { it.model.id == id }) { app.registry().refresh(); delay(500) } }
    }

    private suspend fun runSet(modelId: String, label: String) {
        var strict = 0
        var usable = 0
        val latencies = mutableListOf<Long>()
        for ((p, hasImage) in prompts) {
            val r = app.planner().plan(p, hasImage, hasMask = false, modelId = modelId)
            assertTrue("$label fell back to rules for '$p': ${r.note}", r.source != ImagePlanner.RULES)
            if (r.strictJson) strict++
            if (r.plan.positivePrompt.isNotBlank()) usable++
            latencies += r.latencyMs
        }
        latencies.sort()
        val validPct = strict * 100.0 / prompts.size
        Bench.record(
            ctx, "planner_$label",
            mapOf(
                "model" to modelId, "prompts" to prompts.size, "strictValidPct" to validPct, "usable" to usable,
                "p50Ms" to latencies[latencies.size / 2], "p90Ms" to latencies[latencies.size * 9 / 10], "firstMs" to latencies.first(),
            ),
        )
        assertTrue("$label: only $validPct% valid plans", validPct >= 95.0)
    }

    @DeepTest
    @Test fun a_localGrammarPlannerIsValid() = runBlocking {
        ensureModel(localPlanner)
        runSet(localPlanner, "local_qwen3_0.6b_grammar")
    }

    @DeepTest
    @Test fun b_pcPlannerIsValid() = runBlocking {
        app.settings().upsertProvider(ollama)
        app.registry().refresh()
        val model = withTimeout(60_000) {
            var m: String? = null
            while (m == null) {
                val down = app.registry().health.value[ollama.id]?.health == Health.DOWN
                if (down) break
                m = app.registry().candidates.value.firstOrNull {
                    it.model.providerId == ollama.id && Capability.TEXT in it.model.capabilities && "embed" !in it.model.id
                }?.model?.id
                if (m == null) { delay(500); app.registry().refresh() }
            }
            m
        }
        assumeTrue("Ollama with a chat model must be reachable on 127.0.0.1:11434 (adb reverse)", model != null)
        runSet(model!!, "pc_ollama")
    }

    @DeepTest
    /** Phase E: constraints satisfied by the first image vs the best after refining (on-device engine and checker). */
    @Test fun c_verifyAndRefineImprovesOrKeepsBest() = runBlocking {
        ensureModel(vlm)
        ensureModel("sdxs-512-dreamshaper-q8")
        // Keep the run on the phone: PC models would take over planning and checks on this LOW-tier device.
        app.settings().deleteProvider(ollama.id)
        app.registry().refresh()
        app.settings().updatePolicy { it.copy(deferImageBatchesUntilCharging = false, autoCheckImages = true) }
        val set = listOf(
            "a red apple on a white plate",
            "a yellow taxi on a city street at night",
            "a snowy mountain with a blue lake",
        )
        var before = 0
        var after = 0
        var total = 0
        var rounds = 0
        for (request in set) {
            val id = app.studio().planNow(request, null, null)
            val planned = app.studio().session(id)!!
            val plan = planned.plan!!.let { p -> if (p.constraints.size < 2) p.copy(constraints = request.split(" on ", " with ").take(3)) else p }
            app.studio().updatePlan(id, plan)
            app.studio().generate(id, check = true)
            val done = withTimeout(40 * 60_000) { app.studio().awaitIdle(id) }!!
            assertEquals(done.message, StudioState.DONE, done.state)
            val first = done.rounds.first().verdict
            val best = done.best?.verdict
            if (first == null || best == null) continue // no checker answer: nothing to compare
            before += first.passed
            after += best.passed
            total += first.constraints.size
            rounds += done.rounds.size - 1
            assertTrue("best must never be worse than the first image", best.passed >= first.passed)
            Bench.record(
                ctx, "refine_case",
                mapOf("request" to request, "constraints" to first.constraints.size, "firstPassed" to first.passed, "bestPassed" to best.passed,
                    "extraRounds" to done.rounds.size - 1, "checker" to done.checkedWith),
            )
            app.studio().dismiss(id)
        }
        assumeTrue("No checker answers (vision model unavailable)", total > 0)
        Bench.record(ctx, "refine_summary", mapOf("constraints" to total, "passedBefore" to before, "passedAfter" to after, "extraRounds" to rounds))
        app.settings().updatePolicy { it.copy(autoCheckImages = false) }
    }

    /** Quick: "Variation" opens a new session for the same request, planned with sampling, still strict JSON. */
    @Test fun f_variationReplansSameRequest() = runBlocking {
        ensureModel(localPlanner)
        val first = app.studio().planNow("a lighthouse on a cliff", null, null)
        val next = app.studio().variation(first)!!
        val v = withTimeout(5 * 60_000) { app.studio().awaitIdle(next) }!!
        assertEquals(v.message, StudioState.REVIEW, v.state)
        assertEquals(1, v.variation)
        assertEquals("a lighthouse on a cliff", v.request)
        assertTrue("variation fell back to rules: ${v.planInfo?.note}", v.planInfo?.source != ImagePlanner.RULES)
        assertTrue(v.planInfo!!.strictJson)
        Bench.record(ctx, "planner_variation", mapOf("first" to app.studio().session(first)?.plan?.positivePrompt, "variation" to v.plan?.positivePrompt))
        app.studio().dismiss(first)
        app.studio().dismiss(next)
    }

    /** Quick smoke: 3 requests through the local grammar-constrained planner give valid plans. */
    @Test fun e_quickPlannerSmoke() = runBlocking {
        ensureModel(localPlanner)
        listOf("a red fox in the snow" to false, "draw me a lighthouse at night, watercolor" to false, "make the sky purple" to true).forEach { (p, img) ->
            val r = app.planner().plan(p, img, hasMask = false, modelId = localPlanner)
            assertTrue("fell back to rules for '$p': ${r.note}", r.source != ImagePlanner.RULES)
            assertTrue("invalid JSON for '$p'", r.strictJson)
            Bench.record(ctx, "planner_smoke", mapOf("prompt" to p, "ms" to r.latencyMs, "mode" to r.plan.mode))
        }
    }

    /** Chat's image tool: "/image …" plans, queues and shows the finished picture in the conversation. */
    @Test fun d_chatImageRequestShowsPictureInline() = runBlocking {
        ensureModel("sdxs-512-dreamshaper-q8")
        app.settings().updatePolicy { it.copy(deferImageBatchesUntilCharging = false, autoCheckImages = false) }
        val conv = app.chat().create()
        app.chat().send(conv, "/image a small wooden boat on a calm lake", emptyList(), null)
        val msg = withTimeout(10 * 60_000) {
            var m: com.techbysh.phonebuddy.core.storage.MessageEntity? = null
            while (m == null) {
                m = app.messages().list(conv).firstOrNull { it.role == "ASSISTANT" && it.imageJobId != null }
                    ?.takeIf { a -> app.images().jobs.first().any { it.id == a.imageJobId && it.state == "DONE" } }
                if (m == null) delay(1_000)
            }
            m
        }
        assertTrue(msg!!.text.startsWith("Image:"))
        assertEquals(null, msg.error)
        app.chat().delete(conv)
    }
}
