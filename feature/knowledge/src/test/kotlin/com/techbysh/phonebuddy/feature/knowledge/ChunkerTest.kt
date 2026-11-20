package com.techbysh.phonebuddy.feature.knowledge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ChunkerTest {
    @Test fun emptyTextHasNoChunks() = assertTrue(Chunker.chunk("   \n\n ").isEmpty())

    @Test fun shortTextIsOneChunk() = assertEquals(listOf("Hello world."), Chunker.chunk("Hello world."))

    @Test fun longTextIsSplitWithBoundedSizeAndOverlap() {
        val para = (1..40).joinToString(" ") { "Sentence number $it is here." }
        val text = (1..6).joinToString("\n\n") { "Paragraph $it. $para" }
        val chunks = Chunker.chunk(text, target = 900, overlap = 150)
        assertTrue(chunks.size > 3)
        chunks.forEach { assertTrue("chunk too long: ${it.length}", it.length <= 900 + 200) }
        val shared = chunks.zipWithNext().count { (a, b) -> a.takeLast(60).split(' ').any { w -> w.length > 4 && b.contains(w) } }
        assertTrue("consecutive chunks should overlap", shared > 0)
        assertTrue(chunks.joinToString(" ").contains("Paragraph 6."))
    }

    @Test fun hugeWordWithoutSpacesIsHardSplit() {
        val text = String(CharArray(5000) { 'a' + it % 26 })
        val chunks = Chunker.chunk(text, target = 900, overlap = 100)
        assertTrue("sizes=${chunks.map { it.length }}", chunks.size >= 5)
        chunks.forEach { assertTrue("sizes=${chunks.map { c -> c.length }}", it.length <= 901) }
        assertTrue("last chunk must contain new text", text.endsWith(chunks.last().substringAfterLast(' ')))
    }

    @Test fun htmlIsStripped() {
        val t = Chunker.plainText("<html><style>p{}</style><p>Hi &amp; bye</p><script>evil()</script></html>", "text/html")
        assertTrue(t.contains("Hi & bye"))
        assertFalse(t.contains("evil"))
        assertFalse(t.contains("<p>"))
    }
}
