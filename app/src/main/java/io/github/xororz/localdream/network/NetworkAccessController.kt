package io.github.xororz.localdream.network

import android.content.Context
import android.os.Looper
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import okhttp3.HttpUrl

/** A single user decision shared by every thread waiting for the same origin. */
class PendingNetworkRequest internal constructor(
    val origin: String,
    val displayUrl: String,
) {
    internal val latch = CountDownLatch(1)

    @Volatile
    internal var allowed = false
}

/**
 * Default-deny outbound HTTP policy. Grants apply to one exact origin and expire
 * automatically. Loopback traffic is always allowed for the native backend.
 */
class NetworkAccessController private constructor(context: Context) {
    companion object {
        const val FOREVER = -1L
        private const val PREFS = "network_access_grants"
        private const val WAIT_TIMEOUT_MS = 120_000L

        @Volatile
        private var instance: NetworkAccessController? = null

        fun initialize(context: Context) {
            if (instance == null) {
                synchronized(this) {
                    if (instance == null) {
                        instance = NetworkAccessController(context.applicationContext)
                    }
                }
            }
        }

        val shared: NetworkAccessController
            get() = checkNotNull(instance) { "NetworkAccessController is not initialized" }
    }

    private val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private val lock = Any()
    private val queue = ArrayDeque<PendingNetworkRequest>()
    private val pendingByOrigin = mutableMapOf<String, PendingNetworkRequest>()
    private val _pendingRequest = MutableStateFlow<PendingNetworkRequest?>(null)
    val pendingRequest: StateFlow<PendingNetworkRequest?> = _pendingRequest.asStateFlow()

    @Volatile
    private var uiAvailable = false

    fun setUiAvailable(available: Boolean) {
        synchronized(lock) {
            uiAvailable = available
            if (!available) {
                pendingByOrigin.values.forEach {
                    it.allowed = false
                    it.latch.countDown()
                }
                pendingByOrigin.clear()
                queue.clear()
                _pendingRequest.value = null
            }
        }
    }

    /** Returns only after the request is authorized; otherwise throws [IOException]. */
    fun authorize(url: HttpUrl) {
        if (NetworkOrigin.isLoopback(url.host)) return
        val origin = NetworkOrigin.of(url)
        if (isAllowed(origin)) return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            throw IOException("Network authorization requires a background thread: $origin")
        }

        val pending = synchronized(lock) {
            if (isAllowed(origin)) return
            if (!uiAvailable) {
                throw IOException("Network authorization is unavailable without app UI: $origin")
            }
            pendingByOrigin.getOrPut(origin) {
                PendingNetworkRequest(origin, NetworkOrigin.displayUrl(url)).also {
                    queue.addLast(it)
                    _pendingRequest.value = queue.firstOrNull()
                }
            }
        }

        val answered = try {
            pending.latch.await(WAIT_TIMEOUT_MS, TimeUnit.MILLISECONDS)
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            deny(origin)
            throw IOException("Interrupted while waiting for network authorization: $origin", e)
        }
        if (!answered) deny(origin)
        if (!pending.allowed || !isAllowed(origin)) {
            throw IOException("Network access denied: $origin")
        }
    }

    fun allow(origin: String, durationMillis: Long) {
        val expiresAt = if (durationMillis == FOREVER) {
            Long.MAX_VALUE
        } else {
            System.currentTimeMillis() + durationMillis
        }
        synchronized(lock) {
            prefs.edit().putLong(origin, expiresAt).apply()
            completeLocked(origin, allowed = true)
        }
    }

    fun deny(origin: String) {
        synchronized(lock) {
            completeLocked(origin, allowed = false)
        }
    }

    private fun completeLocked(origin: String, allowed: Boolean) {
        val pending = pendingByOrigin.remove(origin) ?: return
        queue.remove(pending)
        pending.allowed = allowed
        pending.latch.countDown()
        _pendingRequest.value = queue.firstOrNull()
    }

    private fun isAllowed(origin: String): Boolean {
        val expiresAt = prefs.getLong(origin, 0L)
        if (expiresAt == 0L) return false
        if (expiresAt == FOREVER || expiresAt > System.currentTimeMillis()) return true
        prefs.edit().remove(origin).apply()
        return false
    }
}

object NetworkOrigin {
    fun of(url: HttpUrl): String {
        val host = if (":" in url.host) "[${url.host}]" else url.host
        return "${url.scheme}://$host:${url.port}"
    }

    fun displayUrl(url: HttpUrl): String = of(url) + url.encodedPath

    fun isLoopback(host: String): Boolean {
        if (host.equals("localhost", ignoreCase = true) || host == "::1") return true
        val parts = host.split('.')
        return parts.size == 4 && parts[0] == "127" && parts.all { part ->
            part.toIntOrNull() in 0..255
        }
    }
}
