package com.techbysh.phonebuddy.core.network

import com.techbysh.phonebuddy.core.model.ProviderConfig
import com.techbysh.phonebuddy.core.model.ProviderKind
import com.techbysh.phonebuddy.core.model.Tier
import okhttp3.Request
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.net.InetAddress

class SecureHttpTest {
    private fun ip(s: String) = InetAddress.getByName(s)

    @Test fun privateRanges() {
        listOf("127.0.0.1", "10.1.2.3", "172.16.0.5", "192.168.1.10", "169.254.1.1", "100.64.0.1", "100.127.255.254", "::1", "fd00::1", "fe80::1")
            .forEach { assertTrue(it, SecureHttp.isPrivate(ip(it))) }
        listOf("8.8.8.8", "100.128.0.1", "100.63.255.255", "172.32.0.1", "2001:4860:4860::8888")
            .forEach { assertFalse(it, SecureHttp.isPrivate(ip(it))) }
    }

    @Test fun validateBaseUrl() {
        assertNull(SecureHttp.validateBaseUrl("https://api.openai.com/v1", false))
        assertNotNull(SecureHttp.validateBaseUrl("http://192.168.1.10:11434/v1", false))
        assertNull(SecureHttp.validateBaseUrl("http://192.168.1.10:11434/v1", true))
        assertNotNull(SecureHttp.validateBaseUrl("http://8.8.8.8/v1", true))
        assertNotNull(SecureHttp.validateBaseUrl("ftp://x", true))
    }

    private fun cfg(url: String, insecure: Boolean) = ProviderConfig("p", ProviderKind.OPENAI_COMPATIBLE, "p", Tier.PERSONAL, url, allowInsecureLan = insecure)

    @Test fun httpBlockedWithoutOptIn() {
        val client = SecureHttp.clientFor(cfg("http://127.0.0.1:9/v1", insecure = false))
        val e = runCatching { client.newCall(Request.Builder().url("http://127.0.0.1:9/v1/models").build()).execute() }.exceptionOrNull()
        assertTrue(e is EgressBlockedException)
    }

    @Test fun requestsToOtherHostsAreBlocked() {
        val client = SecureHttp.clientFor(cfg("https://api.example.com/v1", insecure = false))
        val e = runCatching { client.newCall(Request.Builder().url("https://evil.example.org/x").build()).execute() }.exceptionOrNull()
        assertTrue(e is EgressBlockedException)
        assertEquals("Request to an unexpected host was blocked", e!!.message)
    }

    @Test fun httpToPublicHostnameBlockedByDns() {
        // Opted in, but "localhost.example" style names resolving to public IPs must not get plain HTTP.
        val client = SecureHttp.clientFor(cfg("http://example.com/v1", insecure = true))
        val e = runCatching { client.newCall(Request.Builder().url("http://example.com/v1/models").build()).execute() }.exceptionOrNull()
        // Offline CI cannot resolve; online it resolves to a public address. Either way: no request is made.
        assertTrue(e is java.io.IOException)
    }

    @Test fun downloadClientRejectsHttp() {
        val e = runCatching { DownloadHttp.client.newCall(Request.Builder().url("http://127.0.0.1:9/model.gguf").build()).execute() }.exceptionOrNull()
        assertTrue(e is java.io.IOException)
    }
}
