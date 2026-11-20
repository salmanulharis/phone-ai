package com.techbysh.phonebuddy.remote.comfyui

import com.techbysh.phonebuddy.core.gateway.SecretSource
import com.techbysh.phonebuddy.core.model.ImageEvent
import com.techbysh.phonebuddy.core.model.ImageMode
import com.techbysh.phonebuddy.core.model.JobSpec
import com.techbysh.phonebuddy.core.model.LoraRef
import com.techbysh.phonebuddy.core.model.ProviderConfig
import com.techbysh.phonebuddy.core.model.ProviderKind
import com.techbysh.phonebuddy.core.model.Tier
import com.techbysh.phonebuddy.core.network.SecureHttp
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WorkflowsTest {
    private val inputs = Workflows.Inputs(checkpoint = "sd15.safetensors", initImageName = "in.png", maskImageName = "mask.png", upscaleModel = "4x-UltraSharp.pth", seed = 42)

    private fun nodesOf(w: JsonObject) = w.mapValues { it.value.jsonObject["class_type"]!!.jsonPrimitive.content }

    @Test fun txt2imgGraph() {
        val w = Workflows.build(JobSpec(ImageMode.TXT2IMG, "a cat", width = 768, height = 512, steps = 25), inputs)
        assertEquals("EmptyLatentImage", nodesOf(w)["latent"])
        val sampler = w["sampler"]!!.jsonObject["inputs"]!!.jsonObject
        assertEquals("42", sampler["seed"]!!.jsonPrimitive.content)
        assertEquals("25", sampler["steps"]!!.jsonPrimitive.content)
        assertEquals("1.0", sampler["denoise"]!!.jsonPrimitive.content)
        assertEquals("SaveImage", nodesOf(w)[Workflows.SAVE_NODE])
        assertEquals("768", w["latent"]!!.jsonObject["inputs"]!!.jsonObject["width"]!!.jsonPrimitive.content)
    }

    @Test fun img2imgUsesStrengthAsDenoise() {
        val w = Workflows.build(JobSpec(ImageMode.IMG2IMG, "x", initImage = byteArrayOf(1), strength = 0.4f), inputs)
        assertEquals("VAEEncode", nodesOf(w)["latent"])
        assertEquals("0.4", w["sampler"]!!.jsonObject["inputs"]!!.jsonObject["denoise"]!!.jsonPrimitive.content)
    }

    @Test fun inpaintAndOutpaintUseInpaintEncoder() {
        val inp = Workflows.build(JobSpec(ImageMode.INPAINT, "x", initImage = byteArrayOf(1), mask = byteArrayOf(1)), inputs)
        assertEquals("VAEEncodeForInpaint", nodesOf(inp)["latent"])
        assertEquals("LoadImageMask", nodesOf(inp)["mask"])
        val out = Workflows.build(JobSpec(ImageMode.OUTPAINT, "x", initImage = byteArrayOf(1), outpaintPadding = 64), inputs)
        assertEquals("ImagePadForOutpaint", nodesOf(out)["pad"])
        assertEquals("64", out["pad"]!!.jsonObject["inputs"]!!.jsonObject["left"]!!.jsonPrimitive.content)
    }

    @Test fun lorasAreChained() {
        val w = Workflows.build(JobSpec(ImageMode.TXT2IMG, "x", loras = listOf(LoraRef("a.safetensors", 0.8f), LoraRef("b.safetensors"))), inputs)
        val l1 = w["lora1"]!!.jsonObject["inputs"]!!.jsonObject
        assertEquals("lora0", l1["model"]!!.jsonArray[0].jsonPrimitive.content)
        val sampler = w["sampler"]!!.jsonObject["inputs"]!!.jsonObject
        assertEquals("lora1", sampler["model"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals("lora1", w["pos"]!!.jsonObject["inputs"]!!.jsonObject["clip"]!!.jsonArray[0].jsonPrimitive.content)
    }

    @Test fun upscaleRescalesFromNativeFactor() {
        val w = Workflows.build(JobSpec(ImageMode.UPSCALE, "", initImage = byteArrayOf(1), upscaleFactor = 2), inputs)
        assertEquals("0.5", w["scale"]!!.jsonObject["inputs"]!!.jsonObject["scale_by"]!!.jsonPrimitive.content)
        assertEquals(4, Workflows.nativeScale("4x-UltraSharp.pth"))
        assertEquals(2, Workflows.nativeScale("RealESRGAN_x2plus.pth"))
        assertEquals(4, Workflows.nativeScale("RealESRGAN_x4plus.pth"))
        assertEquals(4, Workflows.nativeScale("unknown.pth"))
    }

    @Test fun specValidation() {
        assertEquals("Prompt is empty", JobSpec(ImageMode.TXT2IMG, " ").validate())
        assertEquals("inpaint needs an input image", JobSpec(ImageMode.INPAINT, "x").validate())
        assertEquals("Inpaint needs a mask", JobSpec(ImageMode.INPAINT, "x", initImage = byteArrayOf(1)).validate())
        assertEquals("Width and height must be multiples of 8", JobSpec(ImageMode.TXT2IMG, "x", width = 500).validate())
        assertNull(JobSpec(ImageMode.UPSCALE, "", initImage = byteArrayOf(1)).validate())
    }
}

class ComfyJsonTest {
    @Test fun parsesProgressAndCompletion() {
        val p = ComfyJson.parseWs("""{"type":"progress","data":{"value":3,"max":20,"prompt_id":"p1","node":"sampler"}}""")!!
        assertEquals(3, p.value); assertEquals(20, p.max); assertEquals("p1", p.promptId)
        val done = ComfyJson.parseWs("""{"type":"executing","data":{"node":null,"prompt_id":"p1"}}""")!!
        assertTrue(done.nodeIsNull)
        val running = ComfyJson.parseWs("""{"type":"executing","data":{"node":"5","prompt_id":"p1"}}""")!!
        assertTrue(!running.nodeIsNull)
        assertNull(ComfyJson.parseWs("not json"))
    }

    @Test fun previewFrameStripsHeader() {
        val jpeg = byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 9)
        val frame = byteArrayOf(0, 0, 0, 1, 0, 0, 0, 1) + jpeg
        assertArrayEquals(jpeg, ComfyJson.previewImage(frame))
        assertNull(ComfyJson.previewImage(byteArrayOf(0, 0, 0, 3, 0, 0, 0, 1, 1)))
    }

    @Test fun comboOptionsBothFormats() {
        val old = Json.parseToJsonElement("""{"CheckpointLoaderSimple":{"input":{"required":{"ckpt_name":[["a.safetensors","b.ckpt"]]}}}}""").jsonObject
        assertEquals(listOf("a.safetensors", "b.ckpt"), ComfyJson.comboOptions(old, "CheckpointLoaderSimple", "ckpt_name"))
        val new = Json.parseToJsonElement("""{"CheckpointLoaderSimple":{"input":{"required":{"ckpt_name":["COMBO",{"options":["c.safetensors"]}]}}}}""").jsonObject
        assertEquals(listOf("c.safetensors"), ComfyJson.comboOptions(new, "CheckpointLoaderSimple", "ckpt_name"))
    }

    @Test fun findsOutputImagePreferringSaveNode() {
        val h = Json.parseToJsonElement(
            """{"outputs":{"9":{"images":[{"filename":"other.png","subfolder":"","type":"temp"}]},"save":{"images":[{"filename":"pb_0001.png","subfolder":"x","type":"output"}]}}}""",
        ).jsonObject
        val img = ComfyJson.firstOutputImage(h, "save")!!
        assertEquals("pb_0001.png", img.filename); assertEquals("x", img.subfolder)
    }
}

/** End-to-end against a fake ComfyUI: no websocket (forces the polling path), upload, queue, history, view. */
class ComfyUiProviderTest {
    private val png = byteArrayOf(0x89.toByte(), 'P'.code.toByte(), 'N'.code.toByte(), 'G'.code.toByte())

    @Test fun img2imgRoundTripViaPolling() = runBlocking {
        val server = MockWebServer()
        var historyCalls = 0
        var queuedBody: String? = null
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val path = request.url.encodedPath
                return when {
                    path == "/ws" -> MockResponse.Builder().code(404).build() // socket refused → poll
                    path == "/object_info/CheckpointLoaderSimple" ->
                        MockResponse.Builder().body("""{"CheckpointLoaderSimple":{"input":{"required":{"ckpt_name":[["sd15.safetensors"]]}}}}""").build()
                    path == "/upload/image" -> MockResponse.Builder().body("""{"name":"up.png","subfolder":"","type":"input"}""").build()
                    path == "/prompt" -> {
                        queuedBody = request.body!!.utf8()
                        MockResponse.Builder().body("""{"prompt_id":"p1","number":1,"node_errors":{}}""").build()
                    }
                    path == "/history/p1" -> {
                        historyCalls++
                        if (historyCalls < 2) MockResponse.Builder().body("{}").build()
                        else MockResponse.Builder().body("""{"p1":{"status":{"status_str":"success"},"outputs":{"save":{"images":[{"filename":"out.png","subfolder":"","type":"output"}]}}}}""").build()
                    }
                    path == "/view" -> MockResponse.Builder().body(okio.Buffer().write(png)).build()
                    else -> MockResponse.Builder().code(404).build()
                }
            }
        }
        server.start()
        try {
            val cfg = ProviderConfig("c", ProviderKind.COMFYUI, "Comfy", Tier.PERSONAL, server.url("/").toString(), allowInsecureLan = true)
            val provider = ComfyUiProvider(cfg, SecureHttp.clientFor(cfg), object : SecretSource { override suspend fun secret(alias: String): String? = null })
            val events = provider.submit(JobSpec(ImageMode.IMG2IMG, "make it blue", initImage = png, seed = 7)).toList()
            val result = events.filterIsInstance<ImageEvent.Result>().single()
            assertArrayEquals(png, result.png)
            assertEquals(7, result.seed)
            val graph = Json.parseToJsonElement(queuedBody!!).jsonObject["prompt"]!!.jsonObject
            assertEquals("up.png", graph["load"]!!.jsonObject["inputs"]!!.jsonObject["image"]!!.jsonPrimitive.content)
            assertEquals("sd15.safetensors", graph["ckpt"]!!.jsonObject["inputs"]!!.jsonObject["ckpt_name"]!!.jsonPrimitive.content)
            assertTrue(Json.parseToJsonElement(queuedBody!!).jsonObject["client_id"] != null)
            assertTrue(provider.listModels().single().id.endsWith("sd15.safetensors"))
        } finally {
            server.close()
        }
    }

    @Suppress("unused") private fun unused(a: JsonArray) = a
}
