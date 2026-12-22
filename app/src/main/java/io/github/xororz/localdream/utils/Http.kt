package io.github.xororz.localdream.utils

import io.github.xororz.localdream.network.NetworkAccessController
import okhttp3.Interceptor
import okhttp3.OkHttpClient

// Single OkHttp instance for the whole app. Per-use-case clients must be
// derived via newBuilder() so they share this instance's dispatcher and
// connection pool instead of each spawning their own thread pools.
object Http {
    val client: OkHttpClient by lazy {
        val accessGuard = Interceptor { chain ->
            NetworkAccessController.shared.authorize(chain.request().url)
            chain.proceed(chain.request())
        }
        OkHttpClient.Builder()
            .addInterceptor(accessGuard)
            // Redirect targets are separate origins and need their own approval.
            .addNetworkInterceptor(accessGuard)
            .build()
    }
}
