package com.techbysh.phonebuddy

import android.util.Log
import com.techbysh.phonebuddy.core.gateway.ChatOrchestrator
import com.techbysh.phonebuddy.core.gateway.DeviceStateSource
import com.techbysh.phonebuddy.core.gateway.InstalledModels
import com.techbysh.phonebuddy.core.gateway.PolicySource
import com.techbysh.phonebuddy.core.gateway.PriorityScheduler
import com.techbysh.phonebuddy.core.gateway.ProviderConfigSource
import com.techbysh.phonebuddy.core.gateway.ProviderFactory
import com.techbysh.phonebuddy.core.gateway.ProviderRegistry
import com.techbysh.phonebuddy.core.gateway.Residency
import com.techbysh.phonebuddy.core.gateway.Router
import com.techbysh.phonebuddy.core.model.ProviderConfig
import com.techbysh.phonebuddy.core.model.ProviderKind
import com.techbysh.phonebuddy.core.model.Tier
import com.techbysh.phonebuddy.core.modelmanager.ModelManager
import com.techbysh.phonebuddy.core.resources.DeviceMonitor
import com.techbysh.phonebuddy.core.storage.AppScope
import com.techbysh.phonebuddy.engine.litertlm.LiteRtLmProviderFactory
import com.techbysh.phonebuddy.engine.imagelocal.LocalSdProviderFactory
import com.techbysh.phonebuddy.engine.llamacpp.LlamaProviderFactory
import com.techbysh.phonebuddy.remote.comfyui.ComfyUiProviderFactory
import com.techbysh.phonebuddy.remote.openai.OpenAiProviderFactory
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoSet
import kotlinx.coroutines.CoroutineScope
import javax.inject.Singleton

@Module
@InstallIn(SingletonComponent::class)
object GatewayModule {
    private const val TAG = "Gateway"

    /** Built-in on-device providers; remote ones are added by the user. */
    val DEFAULT_PROVIDERS = listOf(
        ProviderConfig(id = "local-litertlm", kind = ProviderKind.LITERT_LM, name = "On-device (LiteRT-LM)", tier = Tier.ON_DEVICE),
        ProviderConfig(id = "local-llamacpp", kind = ProviderKind.LLAMA_CPP, name = "On-device (llama.cpp)", tier = Tier.ON_DEVICE),
        ProviderConfig(id = "local-sd", kind = ProviderKind.LOCAL_IMAGE, name = "On-device images (stable-diffusion.cpp)", tier = Tier.ON_DEVICE),
    )

    @Provides @Singleton fun router() = Router()

    /** One heavy compute job at a time; interactive chat jumps the queue. */
    @Provides @Singleton fun scheduler() = PriorityScheduler(permits = 1)

    @Provides @Singleton
    fun registry(
        factories: Set<@JvmSuppressWildcards ProviderFactory>,
        configs: ProviderConfigSource,
        installed: InstalledModels,
        @AppScope scope: CoroutineScope,
    ) = ProviderRegistry(factories, configs, installed, scope) { Log.w(TAG, it) }

    @Provides @Singleton fun residency() = Residency()

    @Provides @Singleton
    fun orchestrator(
        router: Router, registry: ProviderRegistry, residency: Residency, scheduler: PriorityScheduler,
        policy: PolicySource, device: DeviceStateSource,
    ) = ChatOrchestrator(router, registry, residency, scheduler, policy, device) { Log.w(TAG, it) }
}

@Module
@InstallIn(SingletonComponent::class)
abstract class BindingsModule {
    @Binds abstract fun deviceState(m: DeviceMonitor): DeviceStateSource
    @Binds abstract fun installedModels(m: ModelManager): InstalledModels

    @Binds @IntoSet abstract fun openAi(f: OpenAiProviderFactory): ProviderFactory
    @Binds @IntoSet abstract fun comfy(f: ComfyUiProviderFactory): ProviderFactory
    @Binds @IntoSet abstract fun liteRt(f: LiteRtLmProviderFactory): ProviderFactory
    @Binds @IntoSet abstract fun llama(f: LlamaProviderFactory): ProviderFactory
    @Binds @IntoSet abstract fun localSd(f: LocalSdProviderFactory): ProviderFactory
}
