package com.techbysh.phonebuddy.core.network

import com.techbysh.phonebuddy.core.model.ProviderConfig
import okhttp3.CertificatePinner
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.util.concurrent.TimeUnit

class EgressBlockedException(message: String) : IOException(message)

/**
 * Builds per-provider OkHttp clients that enforce the egress policy:
 *  - HTTPS always allowed (system trust + optional SPKI pins);
 *  - plain HTTP only when the provider opted in AND every resolved address is loopback,
 *    private (RFC 1918 / ULA), link-local or CGNAT (Tailscale-style VPN);
 *  - requests may only go to the provider's own host.
 */
object SecureHttp {

    private val base: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(10, TimeUnit.MINUTES) // long generations stream slowly on personal compute
            .writeTimeout(2, TimeUnit.MINUTES)
            .retryOnConnectionFailure(true)
            .build()
    }

    fun clientFor(config: ProviderConfig): OkHttpClient {
        val url = config.baseUrl.toHttpUrlOrNull()
            ?: throw IllegalArgumentException("Invalid base URL")
        val builder = base.newBuilder().addInterceptor(EgressInterceptor(url.host, config.allowInsecureLan))
        if (!url.isHttps) builder.dns(PrivateOnlyDns)
        if (url.isHttps && config.certPins.isNotEmpty()) {
            builder.certificatePinner(
                CertificatePinner.Builder().apply { config.certPins.forEach { add(url.host, it) } }.build(),
            )
        }
        return builder.build()
    }

    /** Validates a base URL before saving it; returns an error message or null. */
    fun validateBaseUrl(raw: String, allowInsecureLan: Boolean): String? {
        val url = raw.toHttpUrlOrNull() ?: return "Not a valid http(s) URL"
        if (url.isHttps) return null
        if (!allowInsecureLan) return "Plain HTTP is blocked. Use HTTPS, or enable \"Allow insecure LAN\" for a private-network host."
        if (isLiteralIp(url.host) && !isPrivate(InetAddress.getByName(url.host))) {
            return "Plain HTTP is only allowed to private-network addresses"
        }
        return null
    }

    private class EgressInterceptor(private val host: String, private val allowHttp: Boolean) : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val url = chain.request().url
            if (!url.host.equals(host, ignoreCase = true)) throw EgressBlockedException("Request to an unexpected host was blocked")
            if (!url.isHttps && !allowHttp) throw EgressBlockedException("Plain HTTP is not allowed for this provider")
            return chain.proceed(chain.request())
        }
    }

    private object PrivateOnlyDns : Dns {
        override fun lookup(hostname: String): List<InetAddress> {
            val all = Dns.SYSTEM.lookup(hostname)
            if (all.isEmpty() || !all.all(::isPrivate)) {
                throw EgressBlockedException("Plain HTTP is only allowed to private-network hosts")
            }
            return all
        }
    }

    private fun isLiteralIp(host: String) = host.all { it.isDigit() || it == '.' } || host.contains(':')

    fun isPrivate(a: InetAddress): Boolean {
        if (a.isLoopbackAddress || a.isSiteLocalAddress || a.isLinkLocalAddress) return true
        val b = a.address
        return when (a) {
            // 100.64.0.0/10 carrier-grade NAT, used by Tailscale and other VPN overlays.
            is Inet4Address -> (b[0].toInt() and 0xFF) == 100 && (b[1].toInt() and 0xC0) == 64
            // fc00::/7 unique local addresses.
            is Inet6Address -> (b[0].toInt() and 0xFE) == 0xFC
            else -> false
        }
    }
}
