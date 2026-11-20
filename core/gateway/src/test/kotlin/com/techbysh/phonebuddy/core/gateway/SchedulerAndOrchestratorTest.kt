package com.techbysh.phonebuddy.core.gateway

import com.techbysh.phonebuddy.core.model.Backend
import com.techbysh.phonebuddy.core.model.Capability
import com.techbysh.phonebuddy.core.model.ChatMessage
import com.techbysh.phonebuddy.core.model.ChatRequest
import com.techbysh.phonebuddy.core.model.ConversationPolicy
import com.techbysh.phonebuddy.core.model.DeviceState
import com.techbysh.phonebuddy.core.model.EngineStatus
import com.techbysh.phonebuddy.core.model.HardwareProfile
import com.techbysh.phonebuddy.core.model.Health
import com.techbysh.phonebuddy.core.model.ModelDescriptor
import com.techbysh.phonebuddy.core.model.ProviderConfig
import com.techbysh.phonebuddy.core.model.ProviderHealth
import com.techbysh.phonebuddy.core.model.ProviderKind
import com.techbysh.phonebuddy.core.model.QualityTier
import com.techbysh.phonebuddy.core.model.Role
import com.techbysh.phonebuddy.core.model.TextEvent
import com.techbysh.phonebuddy.core.model.Tier
import com.techbysh.phonebuddy.core.model.Usage
import com.techbysh.phonebuddy.core.model.UserPolicy
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PrioritySchedulerTest {

    @Test fun highestPriorityWaiterRunsFirst() = runTest {
        val s = PriorityScheduler(1)
        val order = mutableListOf<String>()
        val gate = CompletableDeferred<Unit>()
        val holder = launch { s.run(WorkPriority.INDEXING) { gate.await(); order += "holder" } }
        yield()
        val idx = launch { s.run(WorkPriority.INDEXING) { order += "indexing" } }
        val img = launch { s.run(WorkPriority.IMAGE) { order += "image" } }
        val chat = launch { s.run(WorkPriority.INTERACTIVE_CHAT) { order += "chat" } }
        advanceUntilIdle()
        assertEquals(3, s.waiting)
        gate.complete(Unit)
        listOf(holder, idx, img, chat).forEach { it.join() }
        assertEquals(listOf("holder", "chat", "image", "indexing"), order)
        assertEquals(1, s.free)
    }

    @Test fun cancelledWaiterDoesNotLeakPermit() = runTest {
        val s = PriorityScheduler(1)
        val gate = CompletableDeferred<Unit>()
        val holder = launch { s.run(WorkPriority.IMAGE) { gate.await() } }
        advanceUntilIdle()
        val waiter = launch { s.run(WorkPriority.INTERACTIVE_CHAT) { error("must not run") } }
        advanceUntilIdle()
        waiter.cancel()
        advanceUntilIdle()
        assertEquals(0, s.waiting)
        gate.complete(Unit)
        holder.join()
        assertEquals(1, s.free)
        assertEquals("ok", s.run(WorkPriority.SPEECH) { "ok" })
    }

    @Test fun exceptionReleasesPermit() = runTest {
        val s = PriorityScheduler(1)
        runCatching { s.run(WorkPriority.IMAGE) { error("boom") } }
        assertEquals(1, s.free)
    }
}

class ChatOrchestratorTest {
    private val usage = Usage(promptTokens = 10, completionTokens = 5, timeToFirstTokenMs = 50, tokensPerSecond = 20.0)

    private class FakeEngine(
        override val providerId: String,
        private val tier: Tier,
        private val behaviour: suspend (ChatRequest) -> Flow<TextEvent>,
    ) : VisionTextEngine {
        override val capabilities = setOf(Capability.TEXT)
        override var status: EngineStatus? = null
        var loads = 0
        var unloads = 0
        var cancels = 0
        override suspend fun load(spec: ModelSpec) { loads++ }
        override fun stream(request: ChatRequest): Flow<TextEvent> = flow { behaviour(request).collect { emit(it) } }
        override fun cancel() { cancels++ }
        override suspend fun unload() { unloads++ }
    }

    private class FakeProvider(override val config: ProviderConfig, private val models: List<ModelDescriptor>, val engine: FakeEngine) : Provider {
        override val text get() = engine
        override suspend fun listModels() = models
        override suspend fun healthCheck() = ProviderHealth(Health.OK)
    }

    private class Sources(override val configs: Flow<List<ProviderConfig>>) : ProviderConfigSource
    private class NoModels : InstalledModels {
        override val installed = MutableStateFlow(emptyList<InstalledModel>())
        override fun markUsed(modelId: String) = Unit
    }
    private class Policy(p: UserPolicy = UserPolicy()) : PolicySource {
        override val policy = MutableStateFlow(p)
        var spent = 0
        override suspend fun recordCloudSpend(cents: Int) { spent += cents }
    }
    private class Device : DeviceStateSource {
        override val state: StateFlow<DeviceState> = MutableStateFlow(DeviceState(availableRamBytes = 8L shl 30, totalRamBytes = 8L shl 30))
        override val profile: StateFlow<HardwareProfile?> = MutableStateFlow(null)
        override fun residentBudgetBytes() = 4L shl 30
    }

    private fun desc(id: String, tier: Tier, q: QualityTier) =
        ModelDescriptor(id, "prov-$id", id, tier, setOf(Capability.TEXT), q, 8192, if (tier == Tier.ON_DEVICE) 1L shl 29 else 0)

    private suspend fun kotlinx.coroutines.test.TestScope.setup(
        vararg specs: Triple<ModelDescriptor, Int, suspend (ChatRequest) -> Flow<TextEvent>>,
        policy: Policy = Policy(),
    ): Pair<ChatOrchestrator, Map<String, FakeEngine>> {
        val engines = mutableMapOf<String, FakeEngine>()
        val providers = specs.map { (m, price, b) ->
            val cfg = ProviderConfig(m.providerId, if (m.tier == Tier.ON_DEVICE) ProviderKind.LLAMA_CPP else ProviderKind.OPENAI_COMPATIBLE, m.id, m.tier, centsPerMillionTokens = price)
            val e = FakeEngine(cfg.id, m.tier, b).also { engines[m.id] = it }
            FakeProvider(cfg, listOf(m), e)
        }
        val factory = object : ProviderFactory {
            override fun supports(config: ProviderConfig) = true
            override fun create(config: ProviderConfig) = providers.first { it.config.id == config.id }
        }
        val registry = ProviderRegistry(setOf(factory), Sources(flowOf(providers.map { it.config })), NoModels(), backgroundScope)
        registry.start()
        runCurrent() // registry collectors live in backgroundScope, which advanceUntilIdle ignores
        registry.refresh()
        val o = ChatOrchestrator(Router(), registry, Residency(), PriorityScheduler(1), policy, Device())
        return o to engines
    }

    private fun ok(text: String, tier: Tier): suspend (ChatRequest) -> Flow<TextEvent> = {
        flowOf(TextEvent.Token(text), TextEvent.Stats(Usage(10, 5, 50, 20.0), EngineStatus(tier, Backend.CPU, Backend.CPU)))
    }

    private val history = listOf(ChatMessage.text(Role.USER, "hello"))

    @Test fun streamsTokensAndLoadsLocalModelOnce() = runTest {
        val (o, engines) = setup(Triple(desc("local", Tier.ON_DEVICE, QualityTier.SMALL), 0, ok("hi", Tier.ON_DEVICE)))
        val events = o.send(history, RouteRequest(TaskKind.CHAT, 5)).toList()
        assertTrue(events.toString(), events[0] is ChatEvent.Routed)
        assertEquals(ChatEvent.Token("hi"), events[1])
        assertTrue(events[2] is ChatEvent.Completed)
        o.send(history, RouteRequest(TaskKind.CHAT, 5)).toList()
        assertEquals(1, engines.getValue("local").loads)
        assertEquals("local", o.lastCompleted.value?.model?.id)
    }

    @Test fun fallsBackOnceWhenFirstEngineFailsBeforeOutput() = runTest {
        val (o, _) = setup(
            Triple(desc("pc", Tier.PERSONAL, QualityTier.LARGE), 0, { throw java.io.IOException("connection refused") }),
            Triple(desc("cloud", Tier.CLOUD, QualityTier.FRONTIER), 0, ok("from cloud", Tier.CLOUD)),
        )
        val events = o.send(history, RouteRequest(TaskKind.CODING, 5)).toList()
        val routed = events.filterIsInstance<ChatEvent.Routed>()
        assertEquals(listOf("pc", "cloud"), routed.map { it.model.id })
        assertTrue(routed[1].reasons.single().startsWith("Fallback"))
        assertEquals(ChatEvent.Token("from cloud"), events.filterIsInstance<ChatEvent.Token>().single())
    }

    @Test fun noFallbackAfterPartialOutput() = runTest {
        val (o, _) = setup(
            Triple(desc("pc", Tier.PERSONAL, QualityTier.LARGE), 0, { flow { emit(TextEvent.Token("par")); throw java.io.IOException("dropped") } }),
            Triple(desc("cloud", Tier.CLOUD, QualityTier.FRONTIER), 0, ok("x", Tier.CLOUD)),
        )
        val events = o.send(history, RouteRequest(TaskKind.CODING, 5)).toList()
        assertEquals(1, events.filterIsInstance<ChatEvent.Routed>().size)
        val failed = events.last() as ChatEvent.Failed
        assertEquals("dropped", failed.message)
        assertTrue(failed.canEscalate)
    }

    @Test fun pinnedConversationDoesNotFallBack() = runTest {
        val (o, _) = setup(
            Triple(desc("pc", Tier.PERSONAL, QualityTier.LARGE), 0, { throw java.io.IOException("down") }),
            Triple(desc("cloud", Tier.CLOUD, QualityTier.FRONTIER), 0, ok("x", Tier.CLOUD)),
        )
        val events = o.send(history, RouteRequest(TaskKind.CODING, 5, conversation = ConversationPolicy(pinnedModelId = "pc"))).toList()
        assertEquals(1, events.filterIsInstance<ChatEvent.Routed>().size)
        assertTrue(events.last() is ChatEvent.Failed)
    }

    @Test fun blockedDecisionIsReported() = runTest {
        val (o, _) = setup(Triple(desc("cloud", Tier.CLOUD, QualityTier.FRONTIER), 0, ok("x", Tier.CLOUD)))
        val events = o.send(history, RouteRequest(TaskKind.CHAT, 5, conversation = ConversationPolicy(privacyLocked = true))).toList()
        assertTrue(events.single() is ChatEvent.Blocked)
    }

    @Test fun cloudSpendIsRecordedFromProviderPrice() = runTest {
        val policy = Policy()
        val (o, _) = setup(Triple(desc("cloud", Tier.CLOUD, QualityTier.FRONTIER), 1_000_000, ok("x", Tier.CLOUD)), policy = policy)
        o.send(history, RouteRequest(TaskKind.CHAT, 5)).toList()
        assertEquals(15, policy.spent) // (10 + 5) tokens × 1,000,000 ¢/M
    }

    @Test fun cancellingCollectorCancelsEngine() = runTest {
        val (o, engines) = setup(Triple(desc("pc", Tier.PERSONAL, QualityTier.LARGE), 0, { flow { emit(TextEvent.Token("a")); awaitCancellation() } }))
        val job = async { o.send(history, RouteRequest(TaskKind.CHAT, 5)).toList() }
        advanceUntilIdle()
        job.cancel()
        advanceUntilIdle()
        assertEquals(1, engines.getValue("pc").cancels)
    }

    @Test fun localModelSwitchUnloadsPrevious() = runTest {
        val (o, engines) = setup(
            Triple(desc("a", Tier.ON_DEVICE, QualityTier.SMALL), 0, ok("a", Tier.ON_DEVICE)),
            Triple(desc("b", Tier.ON_DEVICE, QualityTier.MEDIUM), 0, ok("b", Tier.ON_DEVICE)),
        )
        o.send(history, RouteRequest(TaskKind.CHAT, 5, userOverrideModelId = "a")).toList()
        o.send(history, RouteRequest(TaskKind.CHAT, 5, userOverrideModelId = "b")).toList()
        assertEquals(1, engines.getValue("a").unloads)
        assertEquals(1, engines.getValue("b").loads)
    }

    @Suppress("unused") private val unusedEmpty = emptyFlow<Unit>()
}
