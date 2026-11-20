package com.techbysh.phonebuddy.remote.comfyui

import com.techbysh.phonebuddy.core.gateway.SecretSource
import com.techbysh.phonebuddy.core.model.Capability
import com.techbysh.phonebuddy.core.model.ImageEvent
import com.techbysh.phonebuddy.core.model.ImageMode
import com.techbysh.phonebuddy.core.model.JobSpec
import com.techbysh.phonebuddy.core.model.ProviderConfig
import com.techbysh.phonebuddy.core.model.ProviderKind
import com.techbysh.phonebuddy.core.model.Tier
import com.techbysh.phonebuddy.core.network.SecureHttp
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Collections
import java.util.concurrent.TimeUnit

class ComfyTemplatesTest {
    private val flux = ComfyTemplates.flux2Klein
    private val files = mapOf(
        "diffusion_models" to listOf("flux-2-klein-base-4b.safetensors", "flux-2-klein-4b.safetensors", "flux-2-klein-4b-fp8.safetensors"),
        "text_encoders" to listOf("t5xxl.safetensors", "qwen_3_4b.safetensors"),
        "vae" to listOf("flux2-vae.safetensors"),
    )

    private fun JsonObject.type(id: String) = this[id]!!.jsonObject["class_type"]!!.jsonPrimitive.content
    private fun JsonObject.input(id: String, k: String) = this[id]!!.jsonObject["inputs"]!!.jsonObject[k]!!

    /** Every [node, output] link must point at a node that exists in the graph. */
    private fun assertLinksResolve(g: JsonObject) {
        g.values.forEach { n ->
            n.jsonObject["inputs"]!!.jsonObject.values.filterIsInstance<JsonArray>().forEach { link ->
                assertTrue("dangling link $link", g.containsKey(link[0].jsonPrimitive.content))
            }
        }
    }

    @Test fun picksDistilledFp8AndChecksVram() {
        val ok = ComfyTemplates.status(flux, flux.nodes, files, vramGb = 12.0)
        assertTrue(ok.available)
        assertEquals("flux-2-klein-4b-fp8.safetensors", ok.files!!["unet"])
        assertEquals("qwen_3_4b.safetensors", ok.files["clip"])
        val small = ComfyTemplates.status(flux, flux.nodes, files, vramGb = 6.0)
        assertFalse(small.available)
        assertTrue(small.reason!!.contains("VRAM"))
    }

    @Test fun explainsMissingNodesAndFiles() {
        val noNodes = ComfyTemplates.status(flux, flux.nodes - "Flux2Scheduler", files, 24.0)
        assertTrue(noNodes.reason!!.contains("Flux2Scheduler"))
        val noVae = ComfyTemplates.status(flux, flux.nodes, files - "vae", 24.0)
        assertTrue(noVae.reason!!.contains("FLUX.2 VAE"))
    }

    @Test fun kleinSettingsFollowOfficialTemplates() {
        assertEquals(4 to 1f, ComfyTemplates.kleinSettings("flux-2-klein-4b.safetensors"))
        assertEquals(20 to 5f, ComfyTemplates.kleinSettings("flux-2-klein-base-4b.safetensors"))
    }

    @Test fun txt2imgGraph() {
        val picked = mapOf("unet" to "flux-2-klein-4b.safetensors", "clip" to "qwen_3_4b.safetensors", "vae" to "flux2-vae.safetensors")
        val g = ComfyTemplates.flux2(JobSpec(ImageMode.TXT2IMG, "a fox", width = 1024, height = 768), picked, null, 5)
        assertLinksResolve(g)
        assertEquals("flux2", g.input("clip", "type").jsonPrimitive.content)
        assertEquals(4, g.input("sigmas", "steps").jsonPrimitive.content.toInt())
        assertEquals(768, g.input("latent", "height").jsonPrimitive.content.toInt())
        assertEquals("ConditioningZeroOut", g.type("neg"))
        assertNull(g["refpos"])
        assertEquals("SaveImage", g.type(Workflows.SAVE_NODE))
    }

    @Test fun editGraphUsesReferenceLatentOnBothConditionings() {
        val picked = mapOf("unet" to "flux-2-klein-4b.safetensors", "clip" to "qwen_3_4b.safetensors", "vae" to "flux2-vae.safetensors")
        val g = ComfyTemplates.flux2(JobSpec(ImageMode.EDIT, "make the sky purple", initImage = byteArrayOf(1), width = 640, height = 480), picked, "in.png", 5)
        assertLinksResolve(g)
        assertEquals("ReferenceLatent", g.type("refpos"))
        assertEquals("refpos", (g.input("guider", "positive") as JsonArray)[0].jsonPrimitive.content)
        assertEquals("refneg", (g.input("guider", "negative") as JsonArray)[0].jsonPrimitive.content)
        assertEquals("in.png", g.input("load", "image").jsonPrimitive.content)
        // 640x480 scaled to ~1 MP on the 16-px grid.
        assertEquals(ComfyTemplates.megapixelSize(640, 480).first, g.input("latent", "width").jsonPrimitive.content.toInt())
    }

    @Test fun megapixelSizeKeepsAspect() {
        val (w, h) = ComfyTemplates.megapixelSize(640, 480)
        assertEquals(0, w % 16); assertEquals(0, h % 16)
        assertEquals(4.0 / 3, w.toDouble() / h, 0.05)
        assertEquals(1.0, w * h / (1024.0 * 1024), 0.05)
    }

    @Test fun samCheckpointIsNotAGenerator() {
        assertTrue(ComfyTemplates.isAuxiliaryCheckpoint("sam3.1_multiplex_fp16.safetensors"))
        assertFalse(ComfyTemplates.isAuxiliaryCheckpoint("sd_xl_base_1.0.safetensors"))
    }

    @Test fun textMaskInpaintUsesSam3() {
        val inputs = Workflows.Inputs(checkpoint = "sd15.safetensors", initImageName = "in.png", samCheckpoint = "sam3.1_multiplex_fp16.safetensors", seed = 1)
        val g = Workflows.build(JobSpec(ImageMode.INPAINT, "purple sky", initImage = byteArrayOf(1), maskPrompt = "the sky"), inputs)
        assertLinksResolve(g)
        assertEquals("SAM3_Detect", g.type("detect"))
        assertEquals("the sky", g.input("samtext", "text").jsonPrimitive.content)
        assertEquals("grow", (g.input("latent", "mask") as JsonArray)[0].jsonPrimitive.content)
        assertNull(g["mask"])
    }

    @Test fun parsesStatsJobsAndModelLists() {
        val stats = ComfyJson.systemStats(
            """{"system":{"comfyui_version":"0.9.1"},"devices":[{"name":"cuda:0 RTX 4070","type":"cuda","vram_total":12884901888,"vram_free":10737418240}]}""",
        )
        assertEquals(12.0, stats.vramTotalGb!!, 0.01)
        assertEquals("0.9.1", stats.comfyVersion)
        assertEquals(0.0, ComfyJson.systemStats("""{"devices":[{"name":"cpu","type":"cpu","vram_total":34359738368}]}""").vramTotalGb!!, 0.0)
        assertEquals("failed", ComfyJson.jobStatus("""{"id":"x","status":"failed","execution_error":{"exception_message":"OOM"}}""")!!.status)
        assertEquals("OOM", ComfyJson.jobStatus("""{"id":"x","status":"failed","execution_error":{"exception_message":"OOM"}}""")!!.error)
        assertEquals(listOf("a.safetensors"), ComfyJson.stringArray("""["a.safetensors"]"""))
        assertEquals(emptyList<String>(), ComfyJson.stringArray("""{"error":"x"}"""))
    }
}

/** A fake current ComfyUI with FLUX.2 klein, SAM 3, jobs API and an auth proxy token. */
class ComfyUiV2ProviderTest {
    private val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())
    private val requests = Collections.synchronizedList(mutableListOf<RecordedRequest>())
    private var jobsApi = true
    private var promptBody: String? = null

    private val nodes = ComfyTemplates.all.flatMap { it.nodes }.toSet() + "UpscaleModelLoader"

    private fun server() = MockWebServer().apply {
        dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                requests += request
                val path = request.url.encodedPath
                fun ok(body: String) = MockResponse.Builder().body(body).build()
                return when {
                    path == "/ws" -> MockResponse.Builder().code(404).build()
                    path == "/system_stats" ->
                        ok("""{"system":{"comfyui_version":"0.9.1"},"devices":[{"name":"RTX 4070","type":"cuda","vram_total":12884901888,"vram_free":12000000000}]}""")
                    path == "/object_info/CheckpointLoaderSimple" ->
                        ok("""{"CheckpointLoaderSimple":{"input":{"required":{"ckpt_name":[["sd15.safetensors","sam3.1_multiplex_fp16.safetensors"]]}}}}""")
                    path == "/object_info/UpscaleModelLoader" ->
                        ok("""{"UpscaleModelLoader":{"input":{"required":{"model_name":[["RealESRGAN_x4plus.pth"]]}}}}""")
                    path.startsWith("/object_info/") -> {
                        val n = path.removePrefix("/object_info/")
                        if (n in nodes) ok("""{"$n":{"input":{"required":{}}}}""") else ok("{}")
                    }
                    path == "/models/diffusion_models" -> ok("""["flux-2-klein-4b.safetensors"]""")
                    path == "/models/text_encoders" -> ok("""["qwen_3_4b.safetensors"]""")
                    path == "/models/vae" -> ok("""["flux2-vae.safetensors"]""")
                    path == "/upload/image" -> ok("""{"name":"up.png","subfolder":"","type":"input"}""")
                    path == "/prompt" -> {
                        promptBody = request.body!!.utf8()
                        val id = Json.parseToJsonElement(promptBody!!).jsonObject["prompt_id"]!!.jsonPrimitive.content
                        ok("""{"prompt_id":"$id","number":1,"node_errors":{}}""")
                    }
                    path.startsWith("/api/jobs/") && path.endsWith("/cancel") ->
                        if (jobsApi) ok("""{"cancelled":true}""") else MockResponse.Builder().code(404).build()
                    path.startsWith("/api/jobs/") ->
                        if (jobsApi) ok("""{"id":"${path.removePrefix("/api/jobs/")}","status":"completed"}""") else MockResponse.Builder().code(404).build()
                    path.startsWith("/history/") -> {
                        val id = path.removePrefix("/history/")
                        ok("""{"$id":{"status":{"status_str":"success"},"outputs":{"save":{"images":[{"filename":"out.png","subfolder":"","type":"output"}]}}}}""")
                    }
                    path == "/view" -> MockResponse.Builder().body(okio.Buffer().write(png)).build()
                    path == "/free" || path == "/queue" || path == "/interrupt" -> ok("")
                    else -> MockResponse.Builder().code(404).build()
                }
            }
        }
        start()
    }

    private fun provider(server: MockWebServer): ComfyUiProvider {
        val cfg = ProviderConfig("c", ProviderKind.COMFYUI, "PC", Tier.PERSONAL, server.url("/").toString(), apiKeyAlias = "tok", allowInsecureLan = true)
        return ComfyUiProvider(cfg, SecureHttp.clientFor(cfg), object : SecretSource { override suspend fun secret(alias: String) = "s3cret" })
    }

    @Test fun discoversTemplatesAndCapabilities() = runBlocking {
        val server = server()
        try {
            val models = provider(server).listModels()
            val flux = models.first { it.id == "comfy:c:tpl:flux2-klein" }
            assertTrue(Capability.IMAGE_EDIT in flux.capabilities)
            val ckpt = models.single { it.id == "comfy:c:sd15.safetensors" }
            assertTrue(Capability.TEXT_MASK in ckpt.capabilities)
            assertTrue(Capability.UPSCALE in ckpt.capabilities)
            assertTrue("SAM checkpoint must not be a generator", models.none { "sam3" in it.id })
            val report = provider(server).report()
            assertTrue(report.lines.first().contains("12.0 GB VRAM"))
            assertTrue(report.lines.any { it.startsWith("✓ FLUX.2 klein") })
        } finally {
            server.close()
        }
    }

    @Test fun editRunsFluxTemplateWithClientPromptIdAndAuth() = runBlocking {
        val server = server()
        try {
            val p = provider(server)
            val events = p.submit(JobSpec(ImageMode.EDIT, "make the sky purple", initImage = png, width = 512, height = 512, seed = 3, modelId = "comfy:c:tpl:flux2-klein")).toList()
            assertNotNull(events.filterIsInstance<ImageEvent.Result>().single())
            val body = Json.parseToJsonElement(promptBody!!).jsonObject
            val id = body["prompt_id"]!!.jsonPrimitive.content
            assertTrue(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}").matches(id))
            assertEquals("ReferenceLatent", body["prompt"]!!.jsonObject["refpos"]!!.jsonObject["class_type"]!!.jsonPrimitive.content)
            assertTrue(requests.any { it.url.encodedPath == "/api/jobs/$id" })
            assertTrue("every call carries the proxy token", requests.all { it.headers["Authorization"] == "Bearer s3cret" })
        } finally {
            server.close()
        }
    }

    @Test fun freeServerMemoryUnloadsModels() = runBlocking {
        val server = server()
        try {
            provider(server).freeServerMemory()
            val free = requests.single { it.url.encodedPath == "/free" }
            val b = Json.parseToJsonElement(free.body!!.utf8()).jsonObject
            assertEquals("true", b["unload_models"]!!.jsonPrimitive.content)
        } finally {
            server.close()
        }
    }

    @Test fun cancelFallsBackToLegacyEndpointsOnOldServers() = runBlocking {
        jobsApi = false
        val server = server()
        try {
            val p = provider(server)
            val field = ComfyUiProvider::class.java.getDeclaredField("currentPromptId").apply { isAccessible = true }
            p.healthCheck() // reads the token once, as any submit would
            field.set(p, "11111111-2222-3333-4444-555555555555")
            p.cancel()
            val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (requests.none { it.url.encodedPath == "/interrupt" } && System.nanoTime() < deadline) Thread.sleep(20)
            val interrupt = requests.first { it.url.encodedPath == "/interrupt" }
            assertTrue(interrupt.body!!.utf8().contains("11111111-2222-3333-4444-555555555555"))
            assertTrue(requests.any { it.url.encodedPath == "/queue" })
            assertEquals("Bearer s3cret", interrupt.headers["Authorization"])
        } finally {
            server.close()
        }
    }
}
