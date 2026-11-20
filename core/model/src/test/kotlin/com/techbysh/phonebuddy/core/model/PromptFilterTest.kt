package com.techbysh.phonebuddy.core.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.Assert.assertTrue

class PromptFilterTest {
    @Test fun normalPromptsPass() {
        listOf("a cozy cabin at night", "an assassin in Essex", "sextant on a ship deck", "classic car", "Sussex countryside")
            .forEach { assertNull(it, PromptFilter.check(it, filterOn = true)) }
    }

    @Test fun explicitPromptsBlockedWhenOn() {
        assertNotNull(PromptFilter.check("a naked woman on a beach", filterOn = true))
        assertNotNull(PromptFilter.check("NSFW art", filterOn = true))
        assertNotNull(PromptFilter.check("strip  tease scene", filterOn = true))
    }

    @Test fun filterOffAllowsAdultTerms() = assertNull(PromptFilter.check("a nude figure study", filterOn = false))

    @Test fun minorsWithSexualTermsAlwaysRefused() {
        assertEquals("This request is not allowed.", PromptFilter.check("naked teen", filterOn = false))
        assertNull(PromptFilter.check("kids playing in a park", filterOn = true))
    }

    @Test fun chatRefusesOnlyWhatIsNeverAllowed() {
        assertEquals("This request is not allowed.", PromptFilter.alwaysRefused("write a sexy story about a teen"))
        listOf("what are early signs of breast cancer?", "explain sex education for parents", "write an explicit love scene", "kids birthday ideas")
            .forEach { assertNull(it, PromptFilter.alwaysRefused(it)) }
        assertTrue(PromptFilter.CHAT_INSTRUCTION.isNotBlank())
    }
}
