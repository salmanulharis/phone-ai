package com.techbysh.phonebuddy.core.storage

import android.content.Context
import com.techbysh.phonebuddy.core.gateway.PolicySource
import com.techbysh.phonebuddy.core.gateway.ProviderConfigSource
import com.techbysh.phonebuddy.core.gateway.SecretSource
import dagger.Binds
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import javax.inject.Qualifier
import javax.inject.Singleton

/** Process-wide scope for long-lived state holders. */
@Qualifier
@Retention(AnnotationRetention.BINARY)
annotation class AppScope

@Module
@InstallIn(SingletonComponent::class)
object StorageModule {
    @Provides @Singleton @AppScope
    fun appScope(): CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    @Provides @Singleton
    fun database(@ApplicationContext ctx: Context): AppDatabase = AppDatabase.open(ctx)

    @Provides fun conversationDao(db: AppDatabase) = db.conversations()
    @Provides fun messageDao(db: AppDatabase) = db.messages()
    @Provides fun installedModelDao(db: AppDatabase) = db.installedModels()
    @Provides fun knowledgeDao(db: AppDatabase) = db.knowledge()
    @Provides fun imageJobDao(db: AppDatabase) = db.imageJobs()

    @Provides @Singleton
    fun vectorStore(dao: KnowledgeDao) = VectorStore(dao)

    @Provides @Singleton
    fun settings(@ApplicationContext ctx: Context, @AppScope scope: CoroutineScope) = SettingsStore(ctx, scope)

    @Provides @Singleton
    fun secrets(@ApplicationContext ctx: Context) = SecretStore(ctx)
}

@Module
@InstallIn(SingletonComponent::class)
abstract class StorageBindings {
    @Binds abstract fun secretSource(s: SecretStore): SecretSource
    @Binds abstract fun policySource(s: SettingsStore): PolicySource
    @Binds abstract fun providerSource(s: SettingsStore): ProviderConfigSource
}
