package com.techbysh.phonebuddy.core.model

import org.junit.Assert.assertEquals
import org.junit.Test

class ThinkSplitterTest {
    private fun run(vararg chunks: String): Pair<String, String> {
        val s = ThinkSplitter()
        val events = chunks.flatMap { s.feed(it) } + s.finish()
        return events.filterIsInstance<TextEvent.Reasoning>().joinToString("") { it.text } to
            events.filterIsInstance<TextEvent.Token>().joinToString("") { it.text }
    }

    @Test fun plainTextPassesThrough() = assertEquals("" to "hello", run("hel", "lo"))

    @Test fun thinkBlockSeparated() = assertEquals("plan" to "\nanswer", run("<think>plan</think>\nanswer"))

    @Test fun tagsSplitAcrossChunks() = assertEquals("step 1" to "done", run("<th", "ink>step", " 1</th", "ink>", "done"))

    @Test fun unterminatedThinkIsReasoning() = assertEquals("still thinking" to "", run("<think>still ", "thinking"))

    @Test fun angleBracketThatIsNotATagIsKept() = assertEquals("" to "a < b and <tag>", run("a < b and <t", "ag>"))
}
