package com.techbysh.phonebuddy.core.storage

import org.junit.Assert.assertEquals
import org.junit.Test

class VectorStoreTest {
    @Test fun encodeNormalisesAndRoundTrips() {
        val v = VectorStore.decode(VectorStore.encode(floatArrayOf(3f, 4f)))
        assertEquals(0.6f, v[0], 1e-6f)
        assertEquals(0.8f, v[1], 1e-6f)
    }

    @Test fun dotIsCosine() {
        val q = VectorStore.normalize(floatArrayOf(1f, 0f))
        assertEquals(1f, VectorStore.dot(q, VectorStore.encode(floatArrayOf(5f, 0f))), 1e-6f)
        assertEquals(0f, VectorStore.dot(q, VectorStore.encode(floatArrayOf(0f, 2f))), 1e-6f)
        assertEquals(-1f, VectorStore.dot(q, VectorStore.encode(floatArrayOf(1f, 0f, 0f))), 0f) // dimension mismatch
    }

    @Test fun zeroVectorIsSafe() {
        assertEquals(0f, VectorStore.normalize(floatArrayOf(0f, 0f))[0])
    }
}
