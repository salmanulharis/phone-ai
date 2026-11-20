package com.techbysh.phonebuddy

import com.techbysh.phonebuddy.core.gateway.ProviderRegistry
import com.techbysh.phonebuddy.core.modelmanager.ModelManager
import com.techbysh.phonebuddy.core.storage.MessageDao
import com.techbysh.phonebuddy.core.storage.SettingsStore
import com.techbysh.phonebuddy.engine.embedding.EmbeddingService
import com.techbysh.phonebuddy.feature.chat.ChatService
import com.techbysh.phonebuddy.feature.image.ImageJobService
import com.techbysh.phonebuddy.feature.knowledge.KnowledgeService
import dagger.hilt.EntryPoint
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent

/** Access to the production object graph for end-to-end device tests (no test doubles). */
@EntryPoint
@InstallIn(SingletonComponent::class)
interface IntegrationEntryPoint {
    fun settings(): SettingsStore
    fun registry(): ProviderRegistry
    fun chat(): ChatService
    fun messages(): MessageDao
    fun knowledge(): KnowledgeService
    fun embeddings(): EmbeddingService
    fun models(): ModelManager
    fun images(): ImageJobService
    fun planner(): com.techbysh.phonebuddy.feature.image.ImagePlanner
    fun studio(): com.techbysh.phonebuddy.feature.image.ImageStudio
}
