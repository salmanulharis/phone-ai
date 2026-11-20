package com.techbysh.phonebuddy.core.storage

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.PriorityQueue
import kotlin.math.sqrt

data class ScoredChunk(val chunk: ChunkEntity, val score: Float)

/**
 * Exact cosine search over chunk embeddings stored as BLOBs in the encrypted database.
 *
 * Why not sqlite-vec: Android's SQLite (and SQLCipher's build) cannot load extensions, and
 * shipping a custom SQLite would forfeit SQLCipher encryption. A paged exact scan over
 * L2-normalised vectors handles tens of thousands of chunks in well under a second on-device.
 */
class VectorStore(private val dao: KnowledgeDao) {

    suspend fun search(query: FloatArray, k: Int, minScore: Float = 0.2f): List<ScoredChunk> {
        val q = normalize(query)
        val top = PriorityQueue<Pair<Long, Float>>(compareBy { it.second })
        var after = 0L
        while (true) {
            val page = dao.scan(q.size, after, PAGE)
            if (page.isEmpty()) break
            for (c in page) {
                val s = dot(q, c.embedding)
                if (s < minScore) continue
                top.add(c.id to s)
                if (top.size > k) top.poll()
            }
            after = page.last().id
        }
        val scores = top.associate { it }
        if (scores.isEmpty()) return emptyList()
        return dao.chunks(scores.keys.toList())
            .map { ScoredChunk(it, scores.getValue(it.id)) }
            .sortedByDescending { it.score }
    }

    companion object {
        private const val PAGE = 512

        fun normalize(v: FloatArray): FloatArray {
            var n = 0.0
            for (x in v) n += x * x
            val inv = if (n > 0) (1.0 / sqrt(n)).toFloat() else 0f
            return FloatArray(v.size) { v[it] * inv }
        }

        fun encode(v: FloatArray): ByteArray {
            val nv = normalize(v)
            val buf = ByteBuffer.allocate(nv.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            nv.forEach { buf.putFloat(it) }
            return buf.array()
        }

        fun decode(bytes: ByteArray): FloatArray {
            val fb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            return FloatArray(fb.remaining()).also { fb.get(it) }
        }

        /** Dot product of a normalised query with an encoded normalised vector. */
        fun dot(q: FloatArray, encoded: ByteArray): Float {
            val fb = ByteBuffer.wrap(encoded).order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer()
            if (fb.remaining() != q.size) return -1f
            var s = 0f
            for (i in q.indices) s += q[i] * fb.get(i)
            return s
        }
    }
}
