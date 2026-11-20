package com.techbysh.phonebuddy.core.storage

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import androidx.room.Transaction
import androidx.room.Upsert
import kotlinx.coroutines.flow.Flow

@Dao
interface ConversationDao {
    @Query("SELECT * FROM conversations ORDER BY updatedAt DESC")
    fun observeAll(): Flow<List<ConversationEntity>>

    @Query("SELECT * FROM conversations WHERE id = :id")
    fun observe(id: String): Flow<ConversationEntity?>

    @Query("SELECT * FROM conversations WHERE id = :id")
    suspend fun get(id: String): ConversationEntity?

    @Upsert suspend fun upsert(c: ConversationEntity)

    @Query("DELETE FROM conversations WHERE id = :id")
    suspend fun delete(id: String)

    @Query("UPDATE conversations SET updatedAt = :at WHERE id = :id")
    suspend fun touch(id: String, at: Long)
}

@Dao
interface MessageDao {
    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY createdAt ASC")
    fun observe(conversationId: String): Flow<List<MessageEntity>>

    @Query("SELECT * FROM messages WHERE conversationId = :conversationId ORDER BY createdAt ASC")
    suspend fun list(conversationId: String): List<MessageEntity>

    @Upsert suspend fun upsert(m: MessageEntity)

    @Query("DELETE FROM messages WHERE id = :id")
    suspend fun delete(id: String)
}

@Dao
interface InstalledModelDao {
    @Query("SELECT * FROM installed_models ORDER BY lastUsedAt DESC")
    fun observeAll(): Flow<List<InstalledModelEntity>>

    @Query("SELECT * FROM installed_models ORDER BY lastUsedAt ASC")
    suspend fun leastRecentlyUsedFirst(): List<InstalledModelEntity>

    @Upsert suspend fun upsert(m: InstalledModelEntity)

    @Query("UPDATE installed_models SET lastUsedAt = :at WHERE id = :id")
    suspend fun touch(id: String, at: Long)

    @Query("DELETE FROM installed_models WHERE id = :id")
    suspend fun delete(id: String)
}

@Dao
interface KnowledgeDao {
    @Query("SELECT * FROM knowledge_docs ORDER BY addedAt DESC")
    fun observeDocs(): Flow<List<KnowledgeDocEntity>>

    @Query("SELECT * FROM knowledge_docs WHERE id = :id")
    suspend fun doc(id: String): KnowledgeDocEntity?

    @Upsert suspend fun upsertDoc(d: KnowledgeDocEntity)

    @Query("SELECT * FROM knowledge_docs WHERE state IN ('PENDING','INDEXING')")
    suspend fun unfinishedDocs(): List<KnowledgeDocEntity>

    @Query("DELETE FROM knowledge_docs WHERE id = :id")
    suspend fun deleteDoc(id: String)

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insertChunks(chunks: List<ChunkEntity>)

    @Query("DELETE FROM chunks WHERE docId = :docId")
    suspend fun deleteChunks(docId: String)

    @Transaction
    suspend fun replaceChunks(docId: String, chunks: List<ChunkEntity>) {
        deleteChunks(docId)
        insertChunks(chunks)
    }

    @Query("SELECT COUNT(*) FROM chunks")
    suspend fun chunkCount(): Int

    /** Paged scan for brute-force similarity search; keeps peak memory bounded. */
    @Query(
        "SELECT c.* FROM chunks c JOIN knowledge_docs d ON d.id = c.docId " +
            "WHERE d.state = 'READY' AND c.dimensions = :dims AND c.id > :afterId ORDER BY c.id LIMIT :limit",
    )
    suspend fun scan(dims: Int, afterId: Long, limit: Int): List<ChunkEntity>

    @Query("SELECT * FROM chunks WHERE id IN (:ids)")
    suspend fun chunks(ids: List<Long>): List<ChunkEntity>
}

@Dao
interface ImageJobDao {
    @Query("SELECT * FROM image_jobs ORDER BY createdAt DESC")
    fun observeAll(): Flow<List<ImageJobEntity>>

    @Query("SELECT * FROM image_jobs WHERE id = :id")
    suspend fun get(id: String): ImageJobEntity?

    @Query("SELECT * FROM image_jobs WHERE state IN ('QUEUED','RUNNING','WAITING_CHARGER') ORDER BY createdAt ASC")
    suspend fun unfinished(): List<ImageJobEntity>

    @Upsert suspend fun upsert(j: ImageJobEntity)

    /** Atomically moves a job from waiting to RUNNING; returns 1 if this caller won the claim. */
    @Query("UPDATE image_jobs SET state = 'RUNNING', error = NULL WHERE id = :id AND state IN ('QUEUED','WAITING_CHARGER')")
    suspend fun claim(id: String): Int

    @Query("UPDATE image_jobs SET state = :state, step = :step, totalSteps = :total WHERE id = :id")
    suspend fun progress(id: String, state: String, step: Int, total: Int)

    @Query("DELETE FROM image_jobs WHERE id = :id")
    suspend fun delete(id: String)
}
