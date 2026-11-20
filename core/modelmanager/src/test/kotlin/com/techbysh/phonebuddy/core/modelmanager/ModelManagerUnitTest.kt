package com.techbysh.phonebuddy.core.modelmanager

import com.techbysh.phonebuddy.core.gateway.ModelFormat
import com.techbysh.phonebuddy.core.model.Capability
import com.techbysh.phonebuddy.core.model.DeviceTier
import com.techbysh.phonebuddy.core.model.HardwareProfile
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
import okhttp3.OkHttpClient
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.security.MessageDigest

class CatalogTest {
    private val bundled = File("src/main/assets/model_catalog.json").readText()
    private val sha = "a".repeat(64)

    @Test fun bundledCatalogIsFullyValid() {
        val raw = Json { ignoreUnknownKeys = true }.decodeFromString(Catalog.serializer(), bundled)
        raw.models.forEach { assertNull(it.id, CatalogParser.validate(it)) }
        assertEquals(raw.models.size, CatalogParser.parse(bundled).models.size)
        assertTrue(raw.models.any { Capability.EMBEDDING in it.capabilities })
        assertTrue(raw.models.any { Capability.VISION in it.capabilities && it.format == ModelFormat.GGUF })
    }

    private fun entry(id: String, name: String, url: String, withSha: Boolean = true) =
        """{"id":"$id","displayName":"x","format":"GGUF","files":[{"name":"$name","url":"$url","sizeBytes":4${if (withSha) ",\"sha256\":\"$sha\"" else ""}}],""" +
            """"license":"MIT","requiredBackends":["CPU"],"capabilities":["TEXT"],"quality":"SMALL","contextTokens":2048,"memoryBytes":10}"""

    @Test fun invalidEntriesAreDropped() {
        val json = """{"version":1,"models":[""" + listOf(
            entry("ok", "a.gguf", "https://x/a.gguf"),
            entry("http", "a.gguf", "http://x/a.gguf"),
            entry("trav", "../../evil.so", "https://x/a"),
            entry("nosha", "a.gguf", "https://x/a", withSha = false),
            entry("Bad ID!", "a.gguf", "https://x/a"),
        ).joinToString(",") + "]}"
        assertEquals(listOf("ok"), CatalogParser.parse(json).models.map { it.id })
    }

    @Test fun socVariantReplacesModelFileOnMatchingChip() {
        val e = CatalogParser.parse(bundled).models.first { it.id == "qwen3-0.6b-litertlm" }
        fun profile(soc: String) = HardwareProfile("f", "m", "m", "MediaTek", soc, 36, emptyList(), 8L shl 30, 0, 8, false, null, null, "3.2", null, 10.0, DeviceTier.HIGH, 0)
        assertTrue(e.filesFor(profile("MT6993")).single().name.contains("mt6993"))
        assertEquals("Qwen3-0.6B.litertlm", e.filesFor(profile("Exynos 9611")).single().name)
        assertEquals("Qwen3-0.6B.litertlm", e.filesFor(null).single().name)
    }

    @Test fun visionModelKeepsProjectorWithVariantLogic() {
        val e = CatalogParser.parse(bundled).models.first { it.id == "smolvlm-500m-gguf-q8" }
        assertEquals(setOf("model", "mmproj"), e.filesFor(null).map { it.role }.toSet())
    }
}

class DownloaderTest {
    @get:Rule val tmp = TemporaryFolder()
    private val payload = "GGUF".toByteArray() + ByteArray(300_000) { (it % 251).toByte() }
    private val sha = MessageDigest.getInstance("SHA-256").digest(payload).joinToString("") { "%02x".format(it) }

    /** Test-only plain client: MockWebServer is HTTP (production DownloadHttp is HTTPS-only). */
    private val client = OkHttpClient()

    private fun server(honourRange: Boolean = true): Pair<MockWebServer, MutableList<String?>> {
        val ranges = mutableListOf<String?>()
        val s = MockWebServer()
        s.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val range = request.headers["Range"]
                ranges += range
                val start = range?.removePrefix("bytes=")?.removeSuffix("-")?.toIntOrNull() ?: 0
                val body = if (honourRange) payload.copyOfRange(start, payload.size) else payload
                return MockResponse.Builder().code(if (honourRange && start > 0) 206 else 200).body(Buffer().write(body)).build()
            }
        }
        s.start()
        return s to ranges
    }

    private fun file(url: String, size: Long = payload.size.toLong()) = CatalogFile("m.gguf", url, size, sha)

    @Test fun downloadsVerifiesAndMovesIntoPlace() = runBlocking {
        val (s, _) = server()
        val dest = File(tmp.root, "m.gguf")
        var last = 0L
        Downloader(client).download(file(s.url("/m.gguf").toString()), dest, sha, ModelFormat.GGUF) { d, _ -> last = d }
        assertEquals(payload.size.toLong(), dest.length())
        assertEquals(payload.size.toLong(), last)
        assertFalse(File(tmp.root, "m.gguf.part").exists())
        s.close()
    }

    @Test fun resumesWithRangeAfterPartialFile() = runBlocking {
        val (s, ranges) = server()
        val dest = File(tmp.root, "m.gguf")
        File(tmp.root, "m.gguf.part").writeBytes(payload.copyOfRange(0, 100_000))
        Downloader(client).download(file(s.url("/m.gguf").toString()), dest, sha, ModelFormat.GGUF) { _, _ -> }
        assertEquals("bytes=100000-", ranges.first())
        assertEquals(sha, Downloader.sha256(dest))
        s.close()
    }

    @Test fun restartsWhenServerIgnoresRange() = runBlocking {
        val (s, _) = server(honourRange = false)
        val dest = File(tmp.root, "m.gguf")
        File(tmp.root, "m.gguf.part").writeBytes(payload.copyOfRange(0, 1000))
        Downloader(client).download(file(s.url("/m.gguf").toString()), dest, sha, ModelFormat.GGUF) { _, _ -> }
        assertEquals(sha, Downloader.sha256(dest))
        s.close()
    }

    @Test fun alreadyInstalledFileIsNotRedownloaded() = runBlocking {
        val (s, ranges) = server()
        val dest = File(tmp.root, "m.gguf").apply { writeBytes(payload) }
        Downloader(client).download(file(s.url("/m.gguf").toString()), dest, sha, ModelFormat.GGUF) { _, _ -> }
        assertTrue(ranges.isEmpty())
        s.close()
    }

    @Test fun shaMismatchDeletesPartAndFails() = runBlocking {
        val (s, _) = server()
        val dest = File(tmp.root, "m.gguf")
        try {
            Downloader(client).download(file(s.url("/m.gguf").toString()), dest, "0".repeat(64), ModelFormat.GGUF) { _, _ -> }
            fail("expected mismatch")
        } catch (e: VerificationException) {
            assertTrue(e.message!!.contains("SHA-256"))
        }
        assertFalse(dest.exists())
        assertFalse(File(tmp.root, "m.gguf.part").exists())
        s.close()
    }

    @Test fun oversizedBodyIsRejected() = runBlocking {
        val (s, _) = server()
        try {
            Downloader(client).download(file(s.url("/m.gguf").toString(), size = 1000), File(tmp.root, "m.gguf"), sha, ModelFormat.GGUF) { _, _ -> }
            fail("expected rejection")
        } catch (e: VerificationException) {
            assertTrue(e.message!!.contains("more data"))
        }
        s.close()
    }

    @Test fun wrongMagicRejected() {
        val f = tmp.newFile("x.gguf").apply { writeBytes("NOPE1234".toByteArray()) }
        try {
            Downloader.checkMagic(f, ModelFormat.GGUF, "model")
            fail("expected rejection")
        } catch (e: VerificationException) {
            assertTrue(e.message!!.contains("GGUF"))
        }
        Downloader.checkMagic(f, ModelFormat.LITERTLM, "model") // validated by the engine on load instead
    }
}
