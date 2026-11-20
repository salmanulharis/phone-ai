package com.techbysh.phonebuddy.remote.openai

import com.techbysh.phonebuddy.core.model.Capability
import com.techbysh.phonebuddy.core.model.ChatMessage
import com.techbysh.phonebuddy.core.model.ChatRequest
import com.techbysh.phonebuddy.core.model.Role
import com.techbysh.phonebuddy.core.model.StructuredOutput
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class StructuredOutputTest {
    private val format = StructuredOutput("check", """{"type":"object","properties":{"answer":{"type":"string"}},"required":["answer"]}""", "root ::= \"x\"")

    @Test fun sendsJsonSchemaResponseFormat() {
        val body = OpenAiWire.chatBody(ChatRequest("m", listOf(ChatMessage.text(Role.USER, "hi")), responseFormat = format), stream = true)
        val rf = body["response_format"]!!.jsonObject
        assertEquals("json_schema", rf["type"]!!.jsonPrimitive.content)
        val js = rf["json_schema"]!!.jsonObject
        assertEquals("check", js["name"]!!.jsonPrimitive.content)
        assertEquals("object", js["schema"]!!.jsonObject["type"]!!.jsonPrimitive.content)
    }

    @Test fun omittedWithoutFormat() {
        assertNull(OpenAiWire.chatBody(ChatRequest("m", listOf(ChatMessage.text(Role.USER, "hi"))), stream = false)["response_format"])
    }

    @Test fun textModelsAdvertiseStructuredOutput() {
        assertTrue(Capability.STRUCTURED_OUTPUT in OpenAiWire.capabilitiesFor("qwen3:4b"))
        assertTrue(Capability.STRUCTURED_OUTPUT !in OpenAiWire.capabilitiesFor("nomic-embed-text"))
    }
}
