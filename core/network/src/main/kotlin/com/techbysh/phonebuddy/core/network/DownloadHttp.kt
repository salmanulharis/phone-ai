package com.techbysh.phonebuddy.core.network

import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/** HTTPS-only client for model and catalog downloads (follows redirects to CDNs, still HTTPS-only). */
object DownloadHttp {
    val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(20, TimeUnit.SECONDS)
            .readTimeout(60, TimeUnit.SECONDS)
            .followSslRedirects(false)
            .addNetworkInterceptor { chain ->
                if (!chain.request().url.isHttps) throw EgressBlockedException("Downloads must use HTTPS")
                chain.proceed(chain.request())
            }
            .build()
    }
}
