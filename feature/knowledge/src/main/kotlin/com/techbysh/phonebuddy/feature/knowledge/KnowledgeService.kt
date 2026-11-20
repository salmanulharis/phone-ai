package com.techbysh.phonebuddy.feature.knowledge

import android.util.Log
import com.techbysh.phonebuddy.core.gateway.EmbedKind
import com.techbysh.phonebuddy.core.storage.AppScope
import com.techbysh.phonebuddy.core.storage.ChunkEntity
import com.techbysh.phonebuddy.core.storage.KnowledgeDao
import com.techbysh.phonebuddy.core.storage.KnowledgeDocEntity
import com.techbysh.phonebuddy.core.storage.VectorStore
import com.techbysh.phonebuddy.engine.embedding.EmbeddingService
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import javax.inject.Inject
import javax.inject.Singleton

@Serializable
data class Citation(val index: Int, val chunkId: Long, val docId: String, val docTitle: String, val snippet: String)

data class RetrievedContext(val prompt: String, val citations: List<Citation>)

/** Paragraph-aware chunking with overlap, so citations point at readable passages. */
object Chunker {
    fun chunk(text: String, target: Int = 900, overlap: Int = 150): List<String> {
        val clean = text.replace("\r\n", "\n").replace(Regex("[ \t]+"), " ").trim()
        if (clean.isEmpty()) return emptyList()
        val paragraphs = clean.split(Regex("\n\\s*\n")).map { it.trim() }.filter { it.isNotEmpty() }
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        var carried = 0 // length of overlap text copied from the previous chunk
        fun flush() {
            if (cur.length > carried && cur.isNotBlank()) out += cur.toString().trim()
            val tail = cur.takeLast(overlap).toString()
            cur.clear()
            // Start the next chunk at a word boundary inside the overlap.
            if (tail.isNotBlank()) cur.append(tail.substringAfter(' ', tail)).append(' ')
            carried = cur.length
        }
        for (p in paragraphs) {
            if (p.length > target) {
                for (sentence in p.split(Regex("(?<=[.!?])\\s+"))) {
                    if (cur.length + sentence.length > target && cur.length > carried) flush()
                    // Hard split: leave room for the carried-over overlap so chunks stay within target.
                    if (sentence.length > target) sentence.chunked(target - overlap).forEach { piece -> cur.append(piece); flush() }
                    else cur.append(sentence).append(' ')
                }
            } else {
                if (cur.length + p.length > target && cur.length > carried) flush()
                cur.append(p).append("\n\n")
            }
        }
        if (cur.length > carried || out.isEmpty()) out += cur.toString().trim()
        return out.filter { it.isNotBlank() }
    }

    /** Strips tags from HTML; leaves other text as is. */
    fun plainText(raw: String, mime: String?): String =
        if (mime?.contains("html") == true || raw.trimStart().startsWith("<")) {
            raw.replace(Regex("(?is)<(script|style)[^>]*>.*?</\\1>"), " ").replace(Regex("<[^>]+>"), " ")
                .replace("&nbsp;", " ").replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
        } else raw
}

/** On-device RAG: ingestion → chunk → embed (INDEXING priority) → encrypted vector store → cited retrieval. */
@Singleton
class KnowledgeService @Inject constructor(
    private val dao: KnowledgeDao,
    private val vectors: VectorStore,
    private val embeddings: EmbeddingService,
    @AppScope private val scope: CoroutineScope,
) {
    private val jobs = ConcurrentHashMap<String, Job>()
    private val resumeLock = Mutex()

    val docs: Flow<List<KnowledgeDocEntity>> = dao.observeDocs()

    suspend fun add(title: String, text: String, sourceUri: String?): String {
        require(text.isNotBlank()) { "Document is empty" }
        require(text.length <= MAX_CHARS) { "Document is too large (max ${MAX_CHARS / 1_000_000} M characters)" }
        val id = UUID.randomUUID().toString()
        dao.upsertDoc(
            KnowledgeDocEntity(id, title.take(200), sourceUri, System.currentTimeMillis(), "", 0, STATE_PENDING, pendingText = text),
        )
        index(id)
        return id
    }

    /** Resumes documents left PENDING/INDEXING by a previous process. */
    fun resumeUnfinished() {
        scope.launch {
            resumeLock.withLock { dao.unfinishedDocs().forEach { index(it.id) } }
        }
    }

    fun cancel(id: String) {
        jobs.remove(id)?.cancel()
    }

    suspend fun delete(id: String) {
        cancel(id)
        dao.deleteDoc(id)
    }

    private fun index(id: String) {
        if (jobs[id]?.isActive == true) return
        jobs[id] = scope.launch {
            val doc = dao.doc(id) ?: return@launch
            val text = doc.pendingText ?: return@launch
            try {
                dao.upsertDoc(doc.copy(state = STATE_INDEXING, error = null))
                val pieces = Chunker.chunk(text)
                val chunks = mutableListOf<ChunkEntity>()
                var model = ""
                for (batch in pieces.chunked(BATCH).withIndex()) {
                    val (choice, vecs) = embeddings.embed(batch.value, EmbedKind.DOCUMENT)
                    model = choice.key
                    batch.value.forEachIndexed { i, t ->
                        chunks += ChunkEntity(
                            docId = id, ordinal = batch.index * BATCH + i, text = t,
                            embedding = VectorStore.encode(vecs[i]), dimensions = vecs[i].size,
                        )
                    }
                }
                dao.replaceChunks(id, chunks)
                dao.upsertDoc(doc.copy(state = STATE_READY, embeddingModel = model, chunkCount = chunks.size, pendingText = null, error = null))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "Indexing failed: ${e.javaClass.simpleName}")
                dao.upsertDoc(doc.copy(state = STATE_FAILED, error = e.message ?: e.javaClass.simpleName))
            } finally {
                jobs.remove(id)
            }
        }
    }

    suspend fun retry(id: String) {
        val d = dao.doc(id) ?: return
        if (d.pendingText != null) {
            dao.upsertDoc(d.copy(state = STATE_PENDING, error = null))
            index(id)
        }
    }

    /** Embeds [query] on the chosen embedder and returns the best chunks as a numbered context block. */
    suspend fun retrieve(query: String, k: Int = 4): RetrievedContext? {
        if (dao.chunkCount() == 0) return null
        val (_, vecs) = embeddings.embed(listOf(query), EmbedKind.QUERY)
        val hits = vectors.search(vecs.first(), k)
        if (hits.isEmpty()) return null
        val titles = hits.map { it.chunk.docId }.distinct().associateWith { dao.doc(it)?.title ?: "Document" }
        val citations = hits.mapIndexed { i, h ->
            Citation(i + 1, h.chunk.id, h.chunk.docId, titles.getValue(h.chunk.docId), h.chunk.text.take(240))
        }
        val prompt = buildString {
            appendLine("Use the following sources from the user's knowledge base when relevant. Cite them as [n].")
            hits.forEachIndexed { i, h -> appendLine("[${i + 1}] (${titles[h.chunk.docId]}) ${h.chunk.text}") }
        }
        return RetrievedContext(prompt, citations)
    }

    companion object {
        private const val TAG = "Knowledge"
        const val STATE_PENDING = "PENDING"
        const val STATE_INDEXING = "INDEXING"
        const val STATE_READY = "READY"
        const val STATE_FAILED = "FAILED"
        private const val BATCH = 16
        const val MAX_CHARS = 5_000_000
    }
}
