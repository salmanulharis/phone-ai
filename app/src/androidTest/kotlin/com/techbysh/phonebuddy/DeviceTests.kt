package com.techbysh.phonebuddy

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.techbysh.phonebuddy.core.gateway.DeviceStateSource
import com.techbysh.phonebuddy.core.gateway.InstalledModel
import com.techbysh.phonebuddy.core.gateway.InstalledModels
import com.techbysh.phonebuddy.core.gateway.ModelFormat
import com.techbysh.phonebuddy.core.gateway.SecretSource
import com.techbysh.phonebuddy.core.model.Backend
import com.techbysh.phonebuddy.core.model.Capability
import com.techbysh.phonebuddy.core.model.ChatMessage
import com.techbysh.phonebuddy.core.model.ChatRequest
import com.techbysh.phonebuddy.core.model.DeviceState
import com.techbysh.phonebuddy.core.model.HardwareProfile
import com.techbysh.phonebuddy.core.model.Part
import com.techbysh.phonebuddy.core.model.ProviderConfig
import com.techbysh.phonebuddy.core.model.ProviderKind
import com.techbysh.phonebuddy.core.model.QualityTier
import com.techbysh.phonebuddy.core.model.Role
import com.techbysh.phonebuddy.core.model.SamplingParams
import com.techbysh.phonebuddy.core.model.TextEvent
import com.techbysh.phonebuddy.core.model.Tier
import com.techbysh.phonebuddy.core.network.SecureHttp
import com.techbysh.phonebuddy.core.resources.HardwareProbe
import com.techbysh.phonebuddy.core.storage.AppDatabase
import com.techbysh.phonebuddy.core.storage.ConversationEntity
import com.techbysh.phonebuddy.core.storage.KeystoreCipher
import com.techbysh.phonebuddy.core.storage.VectorStore
import com.techbysh.phonebuddy.engine.litertlm.LiteRtLmProvider
import com.techbysh.phonebuddy.engine.llamacpp.LlamaProvider
import com.techbysh.phonebuddy.engine.llamacpp.LlamaSession
import com.techbysh.phonebuddy.remote.openai.OpenAiProvider
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Locale

/** Bench lines go to logcat (tag PB_BENCH) and files/bench.jsonl for the Phase report. */
object Bench {
    fun record(ctx: Context, name: String, values: Map<String, Any?>) {
        val line = Json.encodeToString(
            kotlinx.serialization.json.JsonObject.serializer(),
            kotlinx.serialization.json.JsonObject(
                (mapOf("test" to name, "device" to "${Build.MANUFACTURER} ${Build.MODEL}", "soc" to (if (Build.VERSION.SDK_INT >= 31) Build.SOC_MODEL else Build.HARDWARE)) + values)
                    .mapValues { (_, v) -> kotlinx.serialization.json.JsonPrimitive(v?.toString()) },
            ),
        )
        Log.i("PB_BENCH", line)
        File(ctx.getExternalFilesDir(null), "bench.jsonl").appendText(line + "\n")
    }

    fun thermal(ctx: Context): String {
        val pm = ctx.getSystemService(PowerManager::class.java)
        val status = if (Build.VERSION.SDK_INT >= 29) pm.currentThermalStatus.toString() else "n/a"
        val head = if (Build.VERSION.SDK_INT >= 30) String.format(Locale.US, "%.2f", pm.getThermalHeadroom(0)) else "n/a"
        return "status=$status headroom=$head"
    }
}

private val ctx: Context get() = InstrumentationRegistry.getInstrumentation().targetContext
private fun modelFile(name: String) = File(ctx.getExternalFilesDir("test-models"), name)

private class FakeInstalled(list: List<InstalledModel>) : InstalledModels {
    override val installed = MutableStateFlow(list)
    override fun markUsed(modelId: String) = Unit
}

private class FakeDevice(profile: HardwareProfile?) : DeviceStateSource {
    override val state: StateFlow<DeviceState> = MutableStateFlow(DeviceState())
    override val profile: StateFlow<HardwareProfile?> = MutableStateFlow(profile)
    override fun residentBudgetBytes() = 2L shl 30
}

private fun installed(id: String, f: File, format: ModelFormat, caps: Set<Capability> = setOf(Capability.TEXT), mmproj: File? = null) =
    InstalledModel(id, id, format, f.absolutePath, f.length(), caps, QualityTier.SMALL, 2048, 1L shl 30, 0, mmproj?.absolutePath)

private val prompt = listOf(
    ChatMessage.text(Role.SYSTEM, "You are a concise assistant."),
    ChatMessage.text(Role.USER, "Explain in three sentences why the sky is blue."),
)

@RunWith(AndroidJUnit4::class)
class SecurityDeviceTest {
    @Test fun keystoreRoundTripAndTamperDetection() {
        val c = KeystoreCipher("pb_test_key")
        val blob = c.encrypt("secret api key".toByteArray())
        assertEquals("secret api key", c.decrypt(blob).decodeToString())
        blob[blob.size - 1] = (blob[blob.size - 1].toInt() xor 1).toByte()
        assertTrue(runCatching { c.decrypt(blob) }.isFailure)
    }

    @Test fun databaseIsEncryptedOnDisk(): Unit = runBlocking {
        val name = "pb_test_${System.nanoTime()}.db"
        val db = AppDatabase.open(ctx, KeystoreCipher("pb_test_db"), name)
        db.conversations().upsert(ConversationEntity("c1", "TOP-SECRET-TITLE", 1, 1))
        assertEquals("TOP-SECRET-TITLE", db.conversations().get("c1")!!.title)
        db.close()
        val bytes = ctx.getDatabasePath(name).readBytes()
        assertFalse("header must not be plaintext SQLite", String(bytes, 0, 15) == "SQLite format 3")
        assertFalse("content must not be readable", String(bytes, Charsets.ISO_8859_1).contains("TOP-SECRET-TITLE"))
        // Re-open with the wrapped key.
        val again = AppDatabase.open(ctx, KeystoreCipher("pb_test_db"), name)
        assertEquals("TOP-SECRET-TITLE", again.conversations().get("c1")!!.title)
        again.close()
        ctx.deleteDatabase(name)
    }
}

@RunWith(AndroidJUnit4::class)
class HardwareProbeDeviceTest {
    @Test fun probeMeasuresThisDevice() = runBlocking {
        val t0 = System.nanoTime()
        val p = HardwareProbe(ctx).probe()
        val ms = (System.nanoTime() - t0) / 1_000_000
        assertTrue(p.totalRamBytes > 0)
        assertTrue(p.cpuGflops > 0)
        Bench.record(ctx, "hardware_probe", mapOf(
            "soc" to p.socModel, "socMfr" to p.socManufacturer, "ramMiB" to (p.totalRamBytes shr 20), "cores" to p.cpuCores,
            "openCl" to p.openClDevice, "vulkan" to p.vulkanLevel, "gles" to p.glesVersion, "npu" to p.npuVendor,
            "gflops" to String.format(Locale.US, "%.2f", p.cpuGflops), "tier" to p.deviceTier, "probeMs" to ms, "sdk" to p.sdkInt,
        ))
    }
}

@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class LlamaDeviceTest {
    private val textModel = modelFile("Qwen3-0.6B-Q8_0.gguf")

    @Test fun a_generatesTextAndReusesKvCache() = runBlocking {
        assumeTrue("push ${textModel.name} first", textModel.exists())
        val m = installed("qwen3-0.6b-gguf-q8", textModel, ModelFormat.GGUF)
        val p = LlamaProvider(ProviderConfig("l", ProviderKind.LLAMA_CPP, "l", Tier.ON_DEVICE), FakeInstalled(listOf(m)))
        val pss0 = Debug.getPss()
        val t0 = System.nanoTime()
        p.load(p.modelSpec(m.id))
        val loadMs = (System.nanoTime() - t0) / 1_000_000
        val thermalBefore = Bench.thermal(ctx)
        val params = SamplingParams(temperature = 0.7f, maxTokens = 128, seed = 1, thinking = false)
        val ev1 = p.stream(ChatRequest(m.id, prompt, params)).toList()
        val text1 = ev1.filterIsInstance<TextEvent.Token>().joinToString("") { it.text }
        val s1 = ev1.last() as TextEvent.Stats
        assertTrue("non-empty answer", text1.isNotBlank())
        assertEquals(Backend.CPU, s1.status.actualBackend)
        // Turn 2 extends the same history: prefix should come from the KV cache → faster TTFT.
        val turn2 = prompt + ChatMessage.text(Role.ASSISTANT, text1) + ChatMessage.text(Role.USER, "Now in one sentence.")
        val ev2 = p.stream(ChatRequest(m.id, turn2, params)).toList()
        val s2 = ev2.last() as TextEvent.Stats
        Bench.record(ctx, "llamacpp_text", mapOf(
            "model" to textModel.name, "backend" to s1.status.actualBackend, "loadMs" to loadMs,
            "pssDeltaMiB" to ((Debug.getPss() - pss0) shr 10),
            "t1_promptTok" to s1.usage.promptTokens, "t1_genTok" to s1.usage.completionTokens, "t1_ttftMs" to s1.usage.timeToFirstTokenMs,
            "t1_tokPerS" to s1.usage.tokensPerSecond?.let { String.format(Locale.US, "%.2f", it) },
            "t2_promptTok" to s2.usage.promptTokens, "t2_ttftMs" to s2.usage.timeToFirstTokenMs,
            "t2_tokPerS" to s2.usage.tokensPerSecond?.let { String.format(Locale.US, "%.2f", it) },
            "thermalBefore" to thermalBefore, "thermalAfter" to Bench.thermal(ctx), "sample" to text1.take(160),
        ))
        p.unload()
    }

    @Test fun b_cancellationStopsGenerationQuickly() = runBlocking {
        assumeTrue(textModel.exists())
        val m = installed("q", textModel, ModelFormat.GGUF)
        val p = LlamaProvider(ProviderConfig("l", ProviderKind.LLAMA_CPP, "l", Tier.ON_DEVICE), FakeInstalled(listOf(m)))
        p.load(p.modelSpec(m.id))
        val t0 = System.nanoTime()
        val tokens = withTimeout(60_000) { p.stream(ChatRequest(m.id, prompt, SamplingParams(maxTokens = 512))).take(5).toList() }
        assertEquals(5, tokens.size)
        // After cancel the session must be immediately reusable (cancel flag reset, KV cache consistent).
        val again = p.stream(ChatRequest(m.id, prompt, SamplingParams(maxTokens = 16))).toList()
        assertTrue(again.last() is TextEvent.Stats)
        Bench.record(ctx, "llamacpp_cancel", mapOf("msToFiveTokensAndCancel" to (System.nanoTime() - t0) / 1_000_000))
        p.unload()
    }

    @Test fun c_embeddingsAreSemanticallySensible() {
        val f = modelFile("nomic-embed-text-v1.5.Q8_0.gguf")
        assumeTrue(f.exists())
        LlamaSession.open(f.absolutePath, null, 2048, embeddings = true).use { s ->
            val t0 = System.nanoTime()
            val cat = VectorStore.normalize(s.embed("search_query: a small cat sleeping"))
            val kitten = VectorStore.encode(s.embed("search_document: a kitten naps on the sofa"))
            val stocks = VectorStore.encode(s.embed("search_document: quarterly stock market earnings report"))
            val ms = (System.nanoTime() - t0) / 1_000_000
            val near = VectorStore.dot(cat, kitten)
            val far = VectorStore.dot(cat, stocks)
            Bench.record(ctx, "llamacpp_embedding", mapOf("dims" to cat.size, "msFor3" to ms, "simNear" to near, "simFar" to far))
            assertEquals(768, cat.size)
            assertTrue("related text must be closer ($near vs $far)", near > far + 0.1f)
        }
    }

    @Test fun d_visionModelDescribesImage() = runBlocking {
        val f = modelFile("SmolVLM-500M-Instruct-Q8_0.gguf")
        val proj = modelFile("mmproj-SmolVLM-500M-Instruct-Q8_0.gguf")
        assumeTrue(f.exists() && proj.exists())
        val m = installed("smolvlm", f, ModelFormat.GGUF, setOf(Capability.TEXT, Capability.VISION), proj)
        val p = LlamaProvider(ProviderConfig("l", ProviderKind.LLAMA_CPP, "l", Tier.ON_DEVICE), FakeInstalled(listOf(m)))
        p.load(p.modelSpec(m.id))
        val bmp = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888).apply { eraseColor(Color.RED) }
        val png = ByteArrayOutputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it); it.toByteArray() }
        val msg = ChatMessage(Role.USER, listOf(Part.Image("image/png", png), Part.Text("What is the main color of this image? Answer with one word.")))
        val ev = p.stream(ChatRequest(m.id, listOf(msg), SamplingParams(temperature = 0.1f, maxTokens = 16, seed = 1))).toList()
        val text = ev.filterIsInstance<TextEvent.Token>().joinToString("") { it.text }
        val s = ev.last() as TextEvent.Stats
        Bench.record(ctx, "llamacpp_vision", mapOf("answer" to text.trim(), "ttftMs" to s.usage.timeToFirstTokenMs, "promptTok" to s.usage.promptTokens))
        assertTrue("answer was '$text'", text.lowercase().contains("red"))
        p.unload()
    }
}

@RunWith(AndroidJUnit4::class)
class LiteRtLmDeviceTest {
    @Test fun generatesAndReportsActualBackend() = runBlocking {
        val f = modelFile("Qwen3-0.6B_dynamic_wi4b32_afp32.litertlm")
        assumeTrue("push ${f.name} first", f.exists())
        val profile = HardwareProbe(ctx).probe()
        val m = installed("qwen3-0.6b-litertlm-int4", f, ModelFormat.LITERTLM)
        val p = LiteRtLmProvider(ProviderConfig("lt", ProviderKind.LITERT_LM, "lt", Tier.ON_DEVICE), ctx, FakeInstalled(listOf(m)), FakeDevice(profile))
        val spec = p.modelSpec(m.id)
        val t0 = System.nanoTime()
        p.load(spec)
        val loadMs = (System.nanoTime() - t0) / 1_000_000
        val st = p.status!!
        val thermalBefore = Bench.thermal(ctx)
        // Thinking off: measures answer latency; thinking on is checked separately below.
        val ev = p.stream(ChatRequest(m.id, prompt, SamplingParams(maxTokens = 128, seed = 1, thinking = false))).toList()
        val text = ev.filterIsInstance<TextEvent.Token>().joinToString("") { it.text }
        val s = ev.last() as TextEvent.Stats
        // Follow-up reuses the live Conversation (no re-prefill of history).
        val ev2 = p.stream(ChatRequest(m.id, prompt + ChatMessage.text(Role.ASSISTANT, text) + ChatMessage.text(Role.USER, "Shorter please."), SamplingParams(maxTokens = 64, seed = 1, thinking = false))).toList()
        val s2 = ev2.last() as TextEvent.Stats
        // Thinking on: reasoning must arrive as Reasoning events rather than be lost.
        val ev3 = p.stream(ChatRequest(m.id, listOf(ChatMessage.text(Role.USER, "What is 17 + 25?")), SamplingParams(maxTokens = 96, seed = 1, thinking = true))).toList()
        val reasoning = ev3.filterIsInstance<TextEvent.Reasoning>().joinToString("") { it.text }
        Bench.record(ctx, "litertlm_text", mapOf(
            "model" to f.name, "requested" to st.requestedBackend, "actual" to st.actualBackend, "note" to st.note, "loadMs" to loadMs,
            "pssDeltaMiB" to (st.memoryBytes shr 20), "promptTok" to s.usage.promptTokens, "genTok" to s.usage.completionTokens,
            "ttftMs" to s.usage.timeToFirstTokenMs, "decodeTokPerS" to s.usage.tokensPerSecond?.let { String.format(Locale.US, "%.2f", it) },
            "t2_ttftMs" to s2.usage.timeToFirstTokenMs, "thinkingChars" to reasoning.length, "thermalBefore" to thermalBefore, "thermalAfter" to Bench.thermal(ctx), "sample" to text.take(160),
        ))
        assertTrue("non-empty answer", text.isNotBlank())
        assertTrue("reasoning should be surfaced", reasoning.isNotBlank())
        p.unload()
    }
}

/** T2 path: Ollama on the development PC, reached via `adb reverse tcp:11434 tcp:11434`. */
@RunWith(AndroidJUnit4::class)
class PersonalComputeDeviceTest {
    @Test fun streamsFromOllamaOverLoopback() = runBlocking {
        val cfg = ProviderConfig("ollama", ProviderKind.OPENAI_COMPATIBLE, "Ollama", Tier.PERSONAL, "http://127.0.0.1:11434/v1", allowInsecureLan = true)
        val p = OpenAiProvider(cfg, SecureHttp.clientFor(cfg), object : SecretSource { override suspend fun secret(alias: String): String? = null })
        val health = p.healthCheck()
        assumeTrue("Ollama not reachable (run adb reverse tcp:11434 tcp:11434)", health.health == com.techbysh.phonebuddy.core.model.Health.OK)
        val models = p.listModels().filter { Capability.TEXT in it.capabilities }
        assumeTrue(models.isNotEmpty())
        val model = models.first().id
        // Warm-up so model load time on the PC is not counted as TTFT.
        p.stream(ChatRequest(model, listOf(ChatMessage.text(Role.USER, "hi")), SamplingParams(maxTokens = 4))).toList()
        val ev = p.stream(ChatRequest(model, prompt, SamplingParams(maxTokens = 128, seed = 1))).toList()
        val s = ev.last() as TextEvent.Stats
        Bench.record(ctx, "personal_ollama", mapOf(
            "model" to model, "healthLatencyMs" to health.latencyMs, "ttftMs" to s.usage.timeToFirstTokenMs,
            "tokPerS" to s.usage.tokensPerSecond?.let { String.format(Locale.US, "%.2f", it) }, "genTok" to s.usage.completionTokens,
        ))
        assertTrue(ev.filterIsInstance<TextEvent.Token>().isNotEmpty())
    }
}

/** Sustained-load soak: `-e soakMinutes 30`. Skipped by default. */
@RunWith(AndroidJUnit4::class)
@DeepTest
class SoakDeviceTest {
    @Test fun sustainedGenerationWithoutCrashOrOom() = runBlocking {
        val minutes = InstrumentationRegistry.getArguments().getString("soakMinutes")?.toIntOrNull() ?: 0
        val f = modelFile("Qwen3-0.6B-Q8_0.gguf")
        assumeTrue(minutes > 0 && f.exists())
        val m = installed("q", f, ModelFormat.GGUF)
        val p = LlamaProvider(ProviderConfig("l", ProviderKind.LLAMA_CPP, "l", Tier.ON_DEVICE), FakeInstalled(listOf(m)))
        p.load(p.modelSpec(m.id))
        val end = System.currentTimeMillis() + minutes * 60_000L
        var turns = 0
        var tokens = 0
        val start = System.currentTimeMillis()
        while (System.currentTimeMillis() < end) {
            val ev = p.stream(ChatRequest(m.id, prompt, SamplingParams(maxTokens = 200, seed = turns.toLong()))).toList()
            val s = ev.last() as TextEvent.Stats
            turns++
            tokens += s.usage.completionTokens ?: 0
            if (turns % 5 == 0) {
                Bench.record(ctx, "soak_tick", mapOf(
                    "minute" to (System.currentTimeMillis() - start) / 60_000, "turns" to turns,
                    "tokPerS" to s.usage.tokensPerSecond?.let { String.format(Locale.US, "%.2f", it) },
                    "thermal" to Bench.thermal(ctx), "pssMiB" to (Debug.getPss() shr 10),
                ))
            }
        }
        Bench.record(ctx, "soak_done", mapOf("minutes" to minutes, "turns" to turns, "tokens" to tokens, "thermal" to Bench.thermal(ctx)))
        p.unload()
    }
}
