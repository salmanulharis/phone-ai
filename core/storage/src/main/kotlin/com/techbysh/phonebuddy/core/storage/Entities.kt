package com.techbysh.phonebuddy.core.storage

import androidx.room.ColumnInfo
import androidx.room.Entity
import androidx.room.ForeignKey
import androidx.room.Index
import androidx.room.PrimaryKey

@Entity(tableName = "conversations")
data class ConversationEntity(
    @PrimaryKey val id: String,
    val title: String,
    val createdAt: Long,
    val updatedAt: Long,
    val privacyLocked: Boolean = false,
    val pinnedModelId: String? = null,
    val allowSwitching: Boolean = false,
    val systemPrompt: String? = null,
    /** Knowledge collection used for RAG in this conversation; null = none. */
    val knowledgeEnabled: Boolean = false,
    /** Let reasoning models think before answering (slower on phones, often better answers). */
    val thinking: Boolean = true,
)

@Entity(
    tableName = "messages",
    foreignKeys = [ForeignKey(ConversationEntity::class, ["id"], ["conversationId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("conversationId")],
)
data class MessageEntity(
    @PrimaryKey val id: String,
    val conversationId: String,
    /** Role enum name. */
    val role: String,
    val text: String,
    /** Model reasoning for assistant messages; display only, never resent as history. */
    val reasoning: String? = null,
    /** Image attachments stored as files in app-private storage. */
    val imagePaths: List<String> = emptyList(),
    val createdAt: Long,
    // "Where did this run" metadata for assistant messages.
    val modelId: String? = null,
    val modelName: String? = null,
    val tier: String? = null,
    val backend: String? = null,
    val ttftMs: Long? = null,
    val tokensPerSecond: Double? = null,
    val promptTokens: Int? = null,
    val completionTokens: Int? = null,
    val routeReasons: String? = null,
    val error: String? = null,
    /** JSON list of {chunkId, docTitle} citations. */
    val citationsJson: String? = null,
    /** Image job shown in this assistant message (chat "draw me…" requests). */
    val imageJobId: String? = null,
)

@Entity(tableName = "installed_models")
data class InstalledModelEntity(
    @PrimaryKey val id: String,
    val displayName: String,
    val format: String,
    val path: String,
    val sizeBytes: Long,
    val sha256: String,
    val capabilities: List<String>,
    val quality: String,
    val contextTokens: Int,
    val memoryBytes: Long,
    val installedAt: Long,
    val lastUsedAt: Long,
    val mmprojPath: String? = null,
    val queryPrefix: String = "",
    val documentPrefix: String = "",
    /** ImagePreset JSON for diffusion models. */
    val presetJson: String? = null,
)

@Entity(tableName = "knowledge_docs")
data class KnowledgeDocEntity(
    @PrimaryKey val id: String,
    val title: String,
    val sourceUri: String?,
    val addedAt: Long,
    /** Embedding model used; chunks must be re-embedded if this changes. */
    val embeddingModel: String,
    val chunkCount: Int,
    /** PENDING, INDEXING, READY, FAILED. */
    val state: String,
    val error: String? = null,
    /** Full text kept until indexing finishes so an interrupted job can resume. */
    val pendingText: String? = null,
)

@Entity(
    tableName = "chunks",
    foreignKeys = [ForeignKey(KnowledgeDocEntity::class, ["id"], ["docId"], onDelete = ForeignKey.CASCADE)],
    indices = [Index("docId")],
)
data class ChunkEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val docId: String,
    val ordinal: Int,
    val text: String,
    /** Little-endian float32, L2-normalised. */
    @ColumnInfo(typeAffinity = ColumnInfo.BLOB) val embedding: ByteArray,
    val dimensions: Int,
) {
    override fun equals(other: Any?) = other is ChunkEntity && other.id == id
    override fun hashCode() = id.hashCode()
}

@Entity(tableName = "image_jobs")
data class ImageJobEntity(
    @PrimaryKey val id: String,
    val createdAt: Long,
    val providerId: String,
    val modelId: String,
    /** JobSpec JSON without image bytes. */
    val specJson: String,
    val initImagePath: String? = null,
    val maskPath: String? = null,
    /** QUEUED, RUNNING, DONE, FAILED, CANCELLED. */
    val state: String,
    val step: Int = 0,
    val totalSteps: Int = 0,
    val resultPath: String? = null,
    val seed: Long? = null,
    val tier: String? = null,
    val backend: String? = null,
    val durationMs: Long? = null,
    val error: String? = null,
    /** Part of a batch deferred until charging (requeued to WAITING_CHARGER after a system stop). */
    val deferredBatch: Boolean = false,
)
