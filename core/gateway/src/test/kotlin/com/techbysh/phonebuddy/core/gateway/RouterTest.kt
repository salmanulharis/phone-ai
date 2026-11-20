package com.techbysh.phonebuddy.core.gateway

import com.techbysh.phonebuddy.core.model.Capability
import com.techbysh.phonebuddy.core.model.ConversationPolicy
import com.techbysh.phonebuddy.core.model.DeviceState
import com.techbysh.phonebuddy.core.model.DeviceTier
import com.techbysh.phonebuddy.core.model.Health
import com.techbysh.phonebuddy.core.model.ModelDescriptor
import com.techbysh.phonebuddy.core.model.NetworkQuality
import com.techbysh.phonebuddy.core.model.QualityTier
import com.techbysh.phonebuddy.core.model.ThermalStatus
import com.techbysh.phonebuddy.core.model.Tier
import com.techbysh.phonebuddy.core.model.UserPolicy
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class RouterTest {
    private val router = Router()
    private val gb = 1L shl 30

    private fun model(
        id: String, tier: Tier, quality: QualityTier = QualityTier.SMALL, mem: Long = 0,
        caps: Set<Capability> = setOf(Capability.TEXT), ctx: Int = 8192,
    ) = ModelDescriptor(id, "p-$id", id, tier, caps, quality, ctx, mem)

    private val small = model("small", Tier.ON_DEVICE, QualityTier.SMALL, gb / 2)
    private val medium = model("medium", Tier.ON_DEVICE, QualityTier.MEDIUM, gb)
    private val pc = model("pc", Tier.PERSONAL, QualityTier.LARGE, ctx = 32768)
    private val cloud = model("cloud", Tier.CLOUD, QualityTier.FRONTIER, ctx = 128000)
    private val all = listOf(small, medium, pc, cloud).map { Candidate(it, Health.OK) }

    private fun ctx(
        policy: UserPolicy = UserPolicy(),
        device: DeviceState = DeviceState(availableRamBytes = 4 * gb, totalRamBytes = 8 * gb),
        tier: DeviceTier = DeviceTier.HIGH,
        candidates: List<Candidate> = all,
        budget: Long = (8 * gb * 0.3).toLong(),
    ) = RouteContext(policy, device, tier, budget, candidates)

    private fun selected(d: RouteDecision) = (d as RouteDecision.Selected).model.id

    @Test fun extraRequirementsAreHardFilters() {
        val grammar = model("grammar", Tier.ON_DEVICE, QualityTier.SMALL, gb / 2, setOf(Capability.TEXT, Capability.STRUCTURED_OUTPUT))
        val c = ctx(candidates = (all + Candidate(grammar, Health.OK)))
        val req = RouteRequest(TaskKind.SUMMARIZE_REWRITE, 100, requires = setOf(Capability.STRUCTURED_OUTPUT))
        assertEquals("grammar", selected(router.route(req, c)))
        assertTrue(router.route(req, ctx()) is RouteDecision.Blocked)
    }

    @Test fun shortChatPrefersBestLocalModel() {
        assertEquals("medium", selected(router.route(RouteRequest(TaskKind.CHAT, 100), ctx())))
    }

    @Test fun longReasoningPrefersPersonalCompute() {
        assertEquals("pc", selected(router.route(RouteRequest(TaskKind.LONG_REASONING, 500), ctx())))
    }

    @Test fun longReasoningFallsBackToCloudWhenPersonalDown() {
        val c = all.map { if (it.model.id == "pc") it.copy(health = Health.DOWN) else it }
        assertEquals("cloud", selected(router.route(RouteRequest(TaskKind.CODING, 500), ctx(candidates = c))))
    }

    @Test fun longPromptExceedsLocalLimitGoesRemote() {
        assertEquals("pc", selected(router.route(RouteRequest(TaskKind.CHAT, 5000), ctx())))
    }

    @Test fun privacyLockBlocksCloud() {
        val c = all.filter { it.model.tier == Tier.CLOUD }
        val d = router.route(RouteRequest(TaskKind.CHAT, 10, conversation = ConversationPolicy(privacyLocked = true)), ctx(candidates = c))
        assertTrue(d is RouteDecision.Blocked)
    }

    @Test fun privacyLockedHeavyTaskUsesPersonalNotCloud() {
        val d = router.route(RouteRequest(TaskKind.RESEARCH, 10, conversation = ConversationPolicy(privacyLocked = true)), ctx())
        assertEquals("pc", selected(d))
    }

    @Test fun globalPrivacyLockAlsoBlocksCloud() {
        val c = all.filter { it.model.id == "cloud" }
        assertTrue(router.route(RouteRequest(TaskKind.CHAT, 10), ctx(policy = UserPolicy(privacyLockAll = true), candidates = c)) is RouteDecision.Blocked)
    }

    @Test fun offlineOnlyAllowsOnDevice() {
        val d = router.route(RouteRequest(TaskKind.LONG_REASONING, 10), ctx(policy = UserPolicy(offlineOnly = true)))
        assertEquals("medium", selected(d))
    }

    @Test fun noNetworkAllowsOnDevice() {
        val d = router.route(RouteRequest(TaskKind.CODING, 10), ctx(device = DeviceState(network = NetworkQuality.OFFLINE, availableRamBytes = 4 * gb, totalRamBytes = 8 * gb)))
        assertEquals("medium", selected(d))
    }

    @Test fun costCapReachedBlocksCloud() {
        val c = all.filter { it.model.id in setOf("cloud", "small") }
        val d = router.route(
            RouteRequest(TaskKind.LONG_REASONING, 10),
            ctx(policy = UserPolicy(cloudCostCapCents = 500, spentThisMonthCents = 500), candidates = c),
        )
        assertEquals("small", selected(d))
    }

    @Test fun hotDeviceOffloadsToRemote() {
        val d = router.route(RouteRequest(TaskKind.CHAT, 10), ctx(device = DeviceState(thermal = ThermalStatus.SEVERE, availableRamBytes = 4 * gb, totalRamBytes = 8 * gb)))
        assertEquals("pc", selected(d))
    }

    @Test fun headroomNearThrottleCountsAsHot() {
        val d = router.route(RouteRequest(TaskKind.CHAT, 10), ctx(device = DeviceState(thermalHeadroom = 0.9f, availableRamBytes = 4 * gb, totalRamBytes = 8 * gb)))
        assertEquals("pc", selected(d))
    }

    @Test fun hotDeviceWithoutRemotePicksSmallestLocal() {
        val c = all.filter { it.model.tier == Tier.ON_DEVICE }
        val d = router.route(RouteRequest(TaskKind.CHAT, 10), ctx(device = DeviceState(batteryPercent = 10, availableRamBytes = 4 * gb, totalRamBytes = 8 * gb), candidates = c))
        assertEquals("small", selected(d))
    }

    @Test fun chargingDeviceIsNotBatteryLow() {
        val d = router.route(RouteRequest(TaskKind.CHAT, 10), ctx(device = DeviceState(batteryPercent = 10, charging = true, availableRamBytes = 4 * gb, totalRamBytes = 8 * gb)))
        assertEquals("medium", selected(d))
    }

    @Test fun lowTierDevicePrefersRemote() {
        assertEquals("pc", selected(router.route(RouteRequest(TaskKind.CHAT, 10), ctx(tier = DeviceTier.LOW))))
    }

    @Test fun modelOverMemoryBudgetIsSkipped() {
        val big = model("big", Tier.ON_DEVICE, QualityTier.LARGE, 4 * gb)
        val d = router.route(RouteRequest(TaskKind.CHAT, 10), ctx(candidates = listOf(Candidate(big), Candidate(small))))
        assertEquals("small", selected(d))
    }

    @Test fun allowLargeModelsLiftsBudgetButNotFreeRam() {
        val big = model("big", Tier.ON_DEVICE, QualityTier.LARGE, 3 * gb)
        val d = router.route(RouteRequest(TaskKind.CHAT, 10), ctx(policy = UserPolicy(allowLargeResidentModels = true), candidates = listOf(Candidate(big), Candidate(small))))
        assertEquals("big", selected(d))
        val tight = DeviceState(availableRamBytes = 2 * gb, totalRamBytes = 8 * gb)
        val d2 = router.route(RouteRequest(TaskKind.CHAT, 10), ctx(policy = UserPolicy(allowLargeResidentModels = true), device = tight, candidates = listOf(Candidate(big), Candidate(small))))
        assertEquals("small", selected(d2))
    }

    @Test fun loadedModelIgnoresMemoryCheck() {
        val big = model("big", Tier.ON_DEVICE, QualityTier.LARGE, 4 * gb)
        val d = router.route(RouteRequest(TaskKind.CHAT, 10), ctx(candidates = listOf(Candidate(big, loaded = true), Candidate(small))))
        assertEquals("big", selected(d))
    }

    @Test fun visionRequiresVisionCapability() {
        val vlm = model("vlm", Tier.ON_DEVICE, QualityTier.SMALL, gb / 2, setOf(Capability.TEXT, Capability.VISION))
        val d = router.route(RouteRequest(TaskKind.CHAT, 10, needsVision = true), ctx(candidates = all + Candidate(vlm)))
        assertEquals("vlm", selected(d))
    }

    @Test fun contextWindowTooSmallIsSkipped() {
        val d = router.route(RouteRequest(TaskKind.CHAT, 40000), ctx())
        assertEquals("cloud", selected(d))
    }

    @Test fun userOverrideWins() {
        assertEquals("cloud", selected(router.route(RouteRequest(TaskKind.CHAT, 10, userOverrideModelId = "cloud"), ctx())))
    }

    @Test fun userOverrideCannotBypassPrivacyLock() {
        val d = router.route(RouteRequest(TaskKind.CHAT, 10, conversation = ConversationPolicy(privacyLocked = true), userOverrideModelId = "cloud"), ctx())
        assertTrue(d is RouteDecision.Blocked)
        assertTrue((d as RouteDecision.Blocked).reason.contains("blocked by your settings"))
    }

    @Test fun pinnedModelIsUsedEvenWhenAnotherIsPreferred() {
        val d = router.route(RouteRequest(TaskKind.CODING, 10, conversation = ConversationPolicy(pinnedModelId = "small")), ctx())
        assertEquals("small", selected(d))
    }

    @Test fun pinnedModelUnavailableBlocksUnlessSwitchingAllowed() {
        val c = all.map { if (it.model.id == "pc") it.copy(health = Health.DOWN) else it }
        val pinned = ConversationPolicy(pinnedModelId = "pc")
        assertTrue(router.route(RouteRequest(TaskKind.CHAT, 10, conversation = pinned), ctx(candidates = c)) is RouteDecision.Blocked)
        val d = router.route(RouteRequest(TaskKind.CHAT, 10, conversation = pinned.copy(allowSwitching = true)), ctx(candidates = c))
        assertTrue(d is RouteDecision.Selected)
    }

    @Test fun escalationPicksStrongerRemoteModel() {
        val d = router.route(RouteRequest(TaskKind.CHAT, 10, escalateFromModelId = "medium"), ctx())
        assertEquals("pc", selected(d))
    }

    @Test fun escalationWithNothingStrongerIsBlocked() {
        val d = router.route(RouteRequest(TaskKind.CHAT, 10, escalateFromModelId = "cloud"), ctx())
        assertTrue(d is RouteDecision.Blocked)
    }

    @Test fun imageDraftPrefersLocalHighQualityPrefersRemote() {
        val localImg = model("sd-local", Tier.ON_DEVICE, QualityTier.SMALL, gb, setOf(Capability.IMAGE_GEN))
        val comfy = model("comfy", Tier.PERSONAL, QualityTier.LARGE, 0, setOf(Capability.IMAGE_GEN))
        val c = listOf(Candidate(localImg), Candidate(comfy))
        assertEquals("sd-local", selected(router.route(RouteRequest(TaskKind.IMAGE_DRAFT, 0), ctx(candidates = c))))
        assertEquals("comfy", selected(router.route(RouteRequest(TaskKind.IMAGE_HIGH_QUALITY, 0), ctx(candidates = c))))
        assertEquals("comfy", selected(router.route(RouteRequest(TaskKind.IMAGE_EDIT, 0), ctx(candidates = c))))
    }

    @Test fun reasonsExplainTheDecision() {
        val d = router.route(RouteRequest(TaskKind.CHAT, 10), ctx(device = DeviceState(thermal = ThermalStatus.CRITICAL, availableRamBytes = 4 * gb, totalRamBytes = 8 * gb))) as RouteDecision.Selected
        assertTrue(d.reasons.any { "hot" in it })
        assertTrue(d.reasons.last().contains("Personal compute"))
    }

    @Test fun noCandidatesExplainsWhatToDo() {
        val d = router.route(RouteRequest(TaskKind.CHAT, 10), ctx(candidates = emptyList()))
        assertTrue((d as RouteDecision.Blocked).reason.contains("Install a model"))
    }

    @Test fun blockedMessageExplainsPolicyCause() {
        val c = all.filter { it.model.tier != Tier.ON_DEVICE }
        val d = router.route(RouteRequest(TaskKind.CHAT, 10), ctx(policy = UserPolicy(offlineOnly = true), candidates = c)) as RouteDecision.Blocked
        assertTrue(d.reason, d.reason.startsWith("Offline mode is on."))
    }

    @Test fun classifierHeuristics() {
        assertEquals(TaskKind.SUMMARIZE_REWRITE, TaskClassifier.classify("Summarize this article"))
        assertEquals(TaskKind.CODING, TaskClassifier.classify("Why does this Kotlin function crash?"))
        assertEquals(TaskKind.LONG_REASONING, TaskClassifier.classify("Compare these two plans step by step"))
        assertEquals(TaskKind.CHAT, TaskClassifier.classify("hi there"))
    }
}
