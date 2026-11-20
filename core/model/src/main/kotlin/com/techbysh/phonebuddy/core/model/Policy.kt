package com.techbysh.phonebuddy.core.model

import kotlinx.serialization.Serializable

/** Global user policy; per-conversation settings refine it. */
@Serializable
data class UserPolicy(
    /** Blocks CLOUD for every conversation. */
    val privacyLockAll: Boolean = false,
    val offlineOnly: Boolean = false,
    /** Monthly cloud spend cap in US cents; null = no cap. Enforced via [spentThisMonthCents]. */
    val cloudCostCapCents: Int? = null,
    val spentThisMonthCents: Int = 0,
    /** Let resident models exceed the 30%-of-RAM budget. */
    val allowLargeResidentModels: Boolean = false,
    val wifiOnlyDownloads: Boolean = true,
    val telemetryOptIn: Boolean = false,
    val deferImageBatchesUntilCharging: Boolean = true,
    /** Refuse image prompts with explicit sexual content (keyword filter; see PromptFilter). */
    val nsfwFilter: Boolean = true,
    /** Tell chat models to decline sexually explicit content (see PromptFilter.CHAT_INSTRUCTION). */
    val chatAdultFilter: Boolean = true,
    /** Check AI-planned images against the plan with a vision model and refine them (slow on phones). */
    val autoCheckImages: Boolean = false,
)

/** Per-conversation routing settings. */
@Serializable
data class ConversationPolicy(
    val privacyLocked: Boolean = false,
    /** When set, every turn uses this model unless [allowSwitching]. */
    val pinnedModelId: String? = null,
    val allowSwitching: Boolean = false,
)
