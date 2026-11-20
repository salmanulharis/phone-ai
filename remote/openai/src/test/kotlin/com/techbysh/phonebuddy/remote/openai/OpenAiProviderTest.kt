package com.techbysh.phonebuddy.remote.openai

import com.techbysh.phonebuddy.core.gateway.EmbedKind
import com.techbysh.phonebuddy.core.gateway.SecretSource
import com.techbysh.phonebuddy.core.model.Capability
import com.techbysh.phonebuddy.core.model.ChatMessage
import com.techbysh.phonebuddy.core.model.ChatRequest
import com.techbysh.phonebuddy.core.model.Health
import com.techbysh.phonebuddy.core.model.Part
import com.techbysh.phonebuddy.core.model.ProviderConfig
import com.techbysh.phonebuddy.core.model.ProviderKind
import com.techbysh.phonebuddy.core.model.QualityTier
import com.techbysh.phonebuddy.core.model.Role
import com.techbysh.phonebuddy.core.model.TextEvent
import com.techbysh.phonebuddy.core.model.Tier
import com.techbysh.phonebuddy.core.model.ToolSpec
import com.techbysh.phonebuddy.core.network.SecureHttp
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import java.io.IOException

class OpenAiProviderTest {
    private val server = MockWebServer()
    private lateinit var provider: OpenAiProvider

    private val secrets = object : SecretSource {
        override suspend fun secret(alias: String) = if (alias == "k") "sk-test" else null
    }

    @Before fun setUp() {
        server.start()
        val cfg = ProviderConfig(
            "pc", ProviderKind.OPENAI_COMPATIBLE, "PC", Tier.PERSONAL, server.url("/v1").toString(),
            apiKeyAlias = "k", allowInsecureLan = true, extraModels = listOf("manual-model"),
        )
        provider = OpenAiProvider(cfg, SecureHttp.clientFor(cfg), secrets)
    }

    @After fun tearDown() = server.close()

    private fun sse(vararg chunks: String) = chunks.joinToString("") { "data: $it\n\n" } + "data: [DONE]\n\n"

    @Test fun streamsTokensUsageAndSendsAuth() = runBlocking {
        server.enqueue(
            MockResponse.Builder().addHeader("Content-Type", "text/event-stream").body(
                sse(
                    """{"choices":[{"delta":{"role":"assistant"}}]}""",
                    """{"choices":[{"delta":{"content":"Hel"}}]}""",
                    """{"choices":[{"delta":{"content":"lo"}}]}""",
                    """{"choices":[],"usage":{"prompt_tokens":7,"completion_tokens":2}}""",
                ),
            ).build(),
        )
        val events = provider.stream(ChatRequest("qwen3:4b", listOf(ChatMessage.text(Role.USER, "hi")))).toList()
        assertEquals(listOf("Hel", "lo"), events.filterIsInstance<TextEvent.Token>().map { it.text })
        val stats = events.last() as TextEvent.Stats
        assertEquals(7, stats.usage.promptTokens)
        assertEquals(2, stats.usage.completionTokens)
        assertEquals(Tier.PERSONAL, stats.status.tier)
        val req = server.takeRequest()
        assertEquals("/v1/chat/completions", req.url.encodedPath)
        assertEquals("Bearer sk-test", req.headers["Authorization"])
        val body = Json.parseToJsonElement(req.body!!.utf8()).jsonObject
        assertEquals("true", body["stream"]!!.jsonPrimitive.content)
        assertEquals("hi", body["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonPrimitive.content)
    }

    @Test fun accumulatesToolCallDeltas() = runBlocking {
        server.enqueue(
            MockResponse.Builder().body(
                sse(
                    """{"choices":[{"delta":{"tool_calls":[{"index":0,"id":"c1","function":{"name":"get_weather","arguments":"{\"ci"}}]}}]}""",
                    """{"choices":[{"delta":{"tool_calls":[{"index":0,"function":{"arguments":"ty\":\"Oslo\"}"}}]}}]}""",
                ),
            ).build(),
        )
        val req = ChatRequest("m", listOf(ChatMessage.text(Role.USER, "weather?")), tools = listOf(ToolSpec("get_weather", "w", """{"type":"object"}""")))
        val call = provider.stream(req).toList().filterIsInstance<TextEvent.ToolCall>().single()
        assertEquals("c1", call.id)
        assertEquals("get_weather", call.name)
        assertEquals("""{"city":"Oslo"}""", call.argumentsJson)
        val sent = Json.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject
        assertEquals("get_weather", sent["tools"]!!.jsonArray[0].jsonObject["function"]!!.jsonObject["name"]!!.jsonPrimitive.content)
    }

    @Test fun imagesAreSentAsDataUrls() = runBlocking {
        server.enqueue(MockResponse.Builder().body(sse("""{"choices":[{"delta":{"content":"a cat"}}]}""")).build())
        val msg = ChatMessage(Role.USER, listOf(Part.Image("image/jpeg", byteArrayOf(1, 2, 3)), Part.Text("what is this?")))
        provider.stream(ChatRequest("llava", listOf(msg))).toList()
        val content = Json.parseToJsonElement(server.takeRequest().body!!.utf8()).jsonObject["messages"]!!.jsonArray[0].jsonObject["content"]!!.jsonArray
        assertEquals("image_url", content[0].jsonObject["type"]!!.jsonPrimitive.content)
        assertEquals("data:image/jpeg;base64,AQID", content[0].jsonObject["image_url"]!!.jsonObject["url"]!!.jsonPrimitive.content)
    }

    @Test fun httpErrorSurfacesServerMessage() = runBlocking {
        server.enqueue(MockResponse.Builder().code(404).body("""{"error":{"message":"model 'x' not found"}}""").build())
        try {
            provider.stream(ChatRequest("x", listOf(ChatMessage.text(Role.USER, "hi")))).toList()
            fail("expected error")
        } catch (e: IOException) {
            assertEquals("HTTP 404: model 'x' not found", e.message)
        }
    }

    @Test fun inStreamErrorIsRaised() = runBlocking {
        server.enqueue(MockResponse.Builder().body(sse("""{"error":{"message":"overloaded"}}""")).build())
        try {
            provider.stream(ChatRequest("x", listOf(ChatMessage.text(Role.USER, "hi")))).toList()
            fail("expected error")
        } catch (e: IOException) {
            assertEquals("overloaded", e.message)
        }
    }

    @Test fun listModelsMergesDiscoveredAndManualWithHeuristics() = runBlocking {
        server.enqueue(MockResponse.Builder().body("""{"data":[{"id":"qwen3:4b"},{"id":"nomic-embed-text"},{"id":"llava:7b"}]}""").build())
        val models = provider.listModels().associateBy { it.id }
        assertEquals(setOf("qwen3:4b", "nomic-embed-text", "llava:7b", "manual-model"), models.keys)
        assertEquals(setOf(Capability.EMBEDDING), models.getValue("nomic-embed-text").capabilities)
        assertTrue(Capability.VISION in models.getValue("llava:7b").capabilities)
        assertFalse(Capability.VISION in models.getValue("qwen3:4b").capabilities)
        assertEquals(QualityTier.MEDIUM, models.getValue("qwen3:4b").quality)
        assertEquals(QualityTier.LARGE, models.getValue("manual-model").quality)
    }

    @Test fun healthCheckReportsDownOnFailure() = runBlocking {
        server.enqueue(MockResponse.Builder().code(500).build())
        assertEquals(Health.DOWN, provider.healthCheck().health)
        server.enqueue(MockResponse.Builder().body("""{"data":[]}""").build())
        assertEquals(Health.OK, provider.healthCheck().health)
    }

    @Test fun embeddingsAreOrderedByIndex() = runBlocking {
        server.enqueue(MockResponse.Builder().body("""{"data":[{"index":1,"embedding":[0.5,0.5]},{"index":0,"embedding":[1,0]}]}""").build())
        val v = provider.embed(listOf("a", "b"), "nomic-embed-text", EmbedKind.DOCUMENT)
        assertEquals(1f, v[0][0])
        assertEquals(0.5f, v[1][0])
        assertEquals(2, provider.dimensions)
    }

    @Test fun transcriptionUsesMultipartAndConfiguredModel() = runBlocking {
        server.enqueue(MockResponse.Builder().body("""{"text":"hello world"}""").build())
        assertEquals("hello world", provider.transcribe(byteArrayOf(0, 1), "audio/wav"))
        val r = server.takeRequest()
        assertEquals("/v1/audio/transcriptions", r.url.encodedPath)
        assertTrue(r.body!!.utf8().contains("whisper-1"))
    }

    @Test fun noAuthHeaderWithoutKey() = runBlocking {
        val cfg = ProviderConfig("o", ProviderKind.OPENAI_COMPATIBLE, "O", Tier.PERSONAL, server.url("/v1").toString(), allowInsecureLan = true)
        val p = OpenAiProvider(cfg, SecureHttp.clientFor(cfg), secrets)
        server.enqueue(MockResponse.Builder().body("""{"data":[]}""").build())
        p.healthCheck()
        assertNull(server.takeRequest().headers["Authorization"])
    }
}
