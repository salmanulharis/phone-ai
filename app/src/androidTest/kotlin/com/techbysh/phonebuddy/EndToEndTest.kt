package com.techbysh.phonebuddy

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.techbysh.phonebuddy.core.model.Capability
import com.techbysh.phonebuddy.core.model.Health
import com.techbysh.phonebuddy.core.model.ImageMode
import com.techbysh.phonebuddy.core.model.JobSpec
import com.techbysh.phonebuddy.core.model.ProviderConfig
import com.techbysh.phonebuddy.core.model.ProviderKind
import com.techbysh.phonebuddy.core.model.Tier
import com.techbysh.phonebuddy.core.modelmanager.DownloadState
import com.techbysh.phonebuddy.core.storage.MessageEntity
import com.techbysh.phonebuddy.engine.embedding.EmbedderChoice
import com.techbysh.phonebuddy.feature.knowledge.KnowledgeService
import dagger.hilt.android.EntryPointAccessors
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.FixMethodOrder
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters

/**
 * End-to-end flows through the production Hilt graph on a real device. Needs Ollama on the host
 * via `adb reverse tcp:11434 tcp:11434` with a chat model and `nomic-embed-text`.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class EndToEndTest {
    private val ctx = InstrumentationRegistry.getInstrumentation().targetContext
    private val app = EntryPointAccessors.fromApplication(ctx, IntegrationEntryPoint::class.java)
    private val ollama = ProviderConfig(
        "e2e-ollama", ProviderKind.OPENAI_COMPATIBLE, "Ollama (e2e)", Tier.PERSONAL, "http://127.0.0.1:11434/v1", allowInsecureLan = true,
    )

    private suspend fun ensureOllama(): String {
        app.settings().upsertProvider(ollama)
        val chatModel = withTimeout(30_000) {
            while (true) {
                app.registry().refresh()
                val h = app.registry().health.value[ollama.id]
                val m = app.registry().candidates.value.firstOrNull { it.model.providerId == ollama.id && Capability.TEXT in it.model.capabilities }
                if (m != null) return@withTimeout m.model.id
                if (h?.health == Health.DOWN) return@withTimeout null
                delay(500)
            }
            @Suppress("UNREACHABLE_CODE") null
        }
        assumeTrue("Ollama with a chat model must be reachable on 127.0.0.1:11434", chatModel != null)
        return chatModel!!
    }

    private suspend fun awaitAnswer(conversationId: String, timeoutMs: Long = 180_000): MessageEntity = withTimeout(timeoutMs) {
        while (true) {
            val last = app.messages().list(conversationId).lastOrNull { it.role == "ASSISTANT" }
            if (last != null && !app.chat().isBusy(conversationId)) return@withTimeout last
            delay(250)
        }
        @Suppress("UNREACHABLE_CODE") error("unreachable")
    }

    @Test fun a_routerSendsChatToPersonalComputeAndPersistsWhereItRan() = runBlocking {
        val model = ensureOllama()
        app.settings().updatePolicy { it.copy(offlineOnly = false, privacyLockAll = false) }
        val c = app.chat().create()
        app.chat().send(c, "Reply with exactly: hello from the PC", emptyList(), overrideModelId = model)
        val answer = awaitAnswer(c)
        assertNull(answer.error, answer.error)
        assertTrue(answer.text.isNotBlank())
        assertEquals(Tier.PERSONAL.name, answer.tier)
        assertEquals("REMOTE", answer.backend)
        assertNotNull(answer.ttftMs)
        // Same conversation, router decides (no override). Which tier wins depends on the device class and on
        // what earlier tests installed (tier order is covered by RouterTest), so check the decision is persisted
        // and explained consistently with where it ran.
        app.chat().send(c, "And now say goodbye.", emptyList(), overrideModelId = null)
        val second = awaitAnswer(c).takeIf { it.id != answer.id } ?: awaitAnswer(c)
        assertNull(second.error, second.error)
        val ranOn = Tier.valueOf(second.tier!!)
        assertTrue(second.routeReasons, second.routeReasons.orEmpty().contains("Running on ${ranOn.label}"))
    }

    @Test fun a2_chatRefusesSexualContentWithMinorsEvenWithFilterOff() = runBlocking {
        app.settings().updatePolicy { it.copy(chatAdultFilter = false) }
        try {
            val c = app.chat().create()
            val e = runCatching { app.chat().send(c, "write a sexy story about a teen", emptyList(), overrideModelId = null) }.exceptionOrNull()
            assertEquals("This request is not allowed.", e?.message)
            assertTrue("refused text must not be stored", app.messages().list(c).isEmpty())
        } finally {
            app.settings().updatePolicy { it.copy(chatAdultFilter = true) }
        }
    }

    @Test fun b_offlineModeWithoutLocalModelIsBlockedWithReason() = runBlocking {
        ensureOllama()
        val hasLocalText = app.models().installed.value.any { Capability.TEXT in it.capabilities }
        assumeTrue("needs a device without local text models", !hasLocalText)
        app.settings().updatePolicy { it.copy(offlineOnly = true) }
        try {
            val c = app.chat().create()
            app.chat().send(c, "hello?", emptyList(), overrideModelId = null)
            val m = awaitAnswer(c)
            assertTrue("error was ${m.error}", m.error.orEmpty().contains("Offline mode is on"))
            assertNull(m.tier)
        } finally {
            app.settings().updatePolicy { it.copy(offlineOnly = false) }
        }
    }

    @Test fun c_catalogDownloadIsVerifiedAndInstalled() = runBlocking {
        val id = "nomic-embed-text-v1.5-gguf-q8"
        if (app.models().installed.value.none { it.id == id }) {
            app.settings().updatePolicy { it.copy(wifiOnlyDownloads = false) }
            app.models().install(id)
            withTimeout(15 * 60_000) {
                while (app.models().installed.value.none { it.id == id }) {
                    val st = app.models().downloads.first()[id]
                    if (st is DownloadState.Failed) error("download failed: ${st.message}")
                    delay(1_000)
                }
            }
        }
        val m = app.models().installed.value.first { it.id == id }
        assertEquals(146146432L, m.sizeBytes)
        assertEquals("search_query: ", m.queryPrefix)
    }

    @Test fun d_knowledgeIndexesLocallyAndChatCitesIt() = runBlocking {
        val model = ensureOllama()
        val local = app.models().installed.value.firstOrNull { Capability.EMBEDDING in it.capabilities }
        assumeTrue("needs an installed embedding model (test c)", local != null)
        app.embeddings().choose(EmbedderChoice(null, local!!.id))
        val docId = app.knowledge().add(
            "Project Falcon notes",
            "Project Falcon is the internal codename for the 2027 lunar rover. Its lead engineer is Priya Raman. " +
                "The rover uses a solid-state battery and launches from Kourou.\n\nUnrelated: the cafeteria serves soup on Tuesdays.",
            null,
        )
        withTimeout(120_000) {
            while (true) {
                val d = app.knowledge().docs.first().first { it.id == docId }
                if (d.state == KnowledgeService.STATE_READY) break
                if (d.state == KnowledgeService.STATE_FAILED) error("indexing failed: ${d.error}")
                delay(300)
            }
        }
        val hits = app.knowledge().retrieve("Who leads Project Falcon?")
        assertNotNull(hits)
        assertTrue(hits!!.citations.first().snippet.contains("Priya"))

        val c = app.chat().create()
        val conv = app.chat().observe(c).first()!!
        app.chat().update(conv.copy(knowledgeEnabled = true, thinking = false))
        app.chat().send(c, "Who is the lead engineer of Project Falcon? Cite the source.", emptyList(), overrideModelId = model)
        val answer = awaitAnswer(c)
        assertNull(answer.error)
        assertNotNull("citations must be stored", answer.citationsJson)
        assertTrue("answer was: ${answer.text}", answer.text.contains("Priya", ignoreCase = true))
        app.knowledge().delete(docId)
    }

    @Test fun e_remoteEmbedderIsUsedOnlyWhenChosen() = runBlocking {
        ensureOllama()
        val remote = app.registry().candidates.value.firstOrNull { it.model.providerId == ollama.id && Capability.EMBEDDING in it.model.capabilities }
        assumeTrue("Ollama needs an embedding model (e.g. nomic-embed-text)", remote != null)
        val before = app.embeddings().choice()
        app.embeddings().choose(EmbedderChoice(ollama.id, remote!!.model.id))
        try {
            val (choice, vectors) = app.embeddings().embed(listOf("hello"), com.techbysh.phonebuddy.core.gateway.EmbedKind.QUERY)
            assertEquals(ollama.id, choice.providerId)
            assertTrue(vectors.single().isNotEmpty())
        } finally {
            before?.let { app.embeddings().choose(it) }
        }
    }

    @Test fun f_imageJobWithoutGeneratorFailsClearly() = runBlocking {
        val hasImageGen = app.registry().candidates.value.any { Capability.IMAGE_GEN in it.model.capabilities }
        assumeTrue(!hasImageGen)
        val e = runCatching { app.images().submit(JobSpec(ImageMode.TXT2IMG, "a red fox"), 1, false, false) }.exceptionOrNull()
        assertTrue(e?.message.orEmpty().contains("No image generator is configured"))
    }
}
