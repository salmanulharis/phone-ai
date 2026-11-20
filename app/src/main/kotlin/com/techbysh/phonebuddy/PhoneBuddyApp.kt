package com.techbysh.phonebuddy

import android.app.Application
import androidx.hilt.work.HiltWorkerFactory
import androidx.work.Configuration
import com.techbysh.phonebuddy.core.gateway.ProviderRegistry
import com.techbysh.phonebuddy.core.gateway.Residency
import com.techbysh.phonebuddy.core.modelmanager.ModelManager
import com.techbysh.phonebuddy.core.resources.DeviceMonitor
import com.techbysh.phonebuddy.core.storage.AppScope
import com.techbysh.phonebuddy.core.storage.SettingsStore
import com.techbysh.phonebuddy.engine.embedding.EmbeddingService
import com.techbysh.phonebuddy.feature.image.ImageJobService
import com.techbysh.phonebuddy.feature.knowledge.KnowledgeService
import dagger.hilt.android.HiltAndroidApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import javax.inject.Inject

@HiltAndroidApp
class PhoneBuddyApp : Application(), Configuration.Provider {
    @Inject lateinit var workerFactory: HiltWorkerFactory
    @Inject lateinit var settings: SettingsStore
    @Inject lateinit var registry: ProviderRegistry
    @Inject lateinit var monitor: DeviceMonitor
    @Inject lateinit var knowledge: KnowledgeService
    @Inject lateinit var residency: Residency
    @Inject lateinit var models: ModelManager
    @Inject lateinit var embeddings: EmbeddingService
    @Inject @AppScope lateinit var scope: CoroutineScope

    override val workManagerConfiguration: Configuration
        get() = Configuration.Builder().setWorkerFactory(workerFactory).build()

    override fun onCreate() {
        super.onCreate()
        monitor.start()
        scope.launch {
            settings.ensureProviders(GatewayModule.DEFAULT_PROVIDERS)
            registry.start()
        }
        // Resident models: flag them for routing, protect them from LRU eviction, bump last-used.
        scope.launch {
            residency.loaded.collect { ids ->
                registry.loadedModelIds.value = ids
                models.protectedIds = ids
                ids.forEach(models::markUsed)
            }
        }
        // DeviceMonitor frees the resident chat model; the embedder is released here.
        registerComponentCallbacks(object : android.content.ComponentCallbacks2 {
            override fun onTrimMemory(level: Int) {
                @Suppress("DEPRECATION")
                if (level >= android.content.ComponentCallbacks2.TRIM_MEMORY_BACKGROUND) scope.launch { embeddings.release() }
            }
            override fun onConfigurationChanged(newConfig: android.content.res.Configuration) = Unit
            @Deprecated("Deprecated in Java") override fun onLowMemory() { scope.launch { embeddings.release() } }
        })
        knowledge.resumeUnfinished()
        ImageJobService.kick(this)
    }
}
