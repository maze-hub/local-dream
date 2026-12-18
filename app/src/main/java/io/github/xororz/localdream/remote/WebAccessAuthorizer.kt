package io.github.xororz.localdream.remote

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class WebClientDecision {
    ALLOWED,
    PENDING,
    DENIED,
}

data class PendingWebClient(
    val ip: String,
    val userAgent: String,
    val requestedAt: Long,
)

/** Per-device authorization held only for one web-server run. */
class WebAccessAuthorizer(
    private val pendingTimeoutMs: Long = 60_000L,
    private val now: () -> Long = { System.currentTimeMillis() },
) {
    private val lock = Any()
    private val allowed = mutableSetOf<String>()
    private val denied = mutableSetOf<String>()
    private val pendingByIp = mutableMapOf<String, PendingWebClient>()
    private val queue = ArrayDeque<PendingWebClient>()
    private val _pendingClient = MutableStateFlow<PendingWebClient?>(null)
    val pendingClient: StateFlow<PendingWebClient?> = _pendingClient.asStateFlow()

    val allowedCount: Int
        get() = synchronized(lock) { allowed.size }

    fun isAllowed(ip: String): Boolean = synchronized(lock) { ip in allowed }

    fun check(ip: String, userAgent: String): WebClientDecision = synchronized(lock) {
        expireLocked()
        when {
            ip in allowed -> WebClientDecision.ALLOWED

            ip in denied -> WebClientDecision.DENIED

            ip in pendingByIp -> WebClientDecision.PENDING

            else -> {
                val pending = PendingWebClient(ip, userAgent, now())
                pendingByIp[ip] = pending
                queue.addLast(pending)
                _pendingClient.value = queue.firstOrNull()
                WebClientDecision.PENDING
            }
        }
    }

    fun allow(ip: String) {
        synchronized(lock) {
            denied.remove(ip)
            allowed.add(ip)
            pendingByIp.remove(ip)?.let { queue.remove(it) }
            _pendingClient.value = queue.firstOrNull()
        }
    }

    fun deny(ip: String) {
        synchronized(lock) {
            allowed.remove(ip)
            denied.add(ip)
            pendingByIp.remove(ip)?.let { queue.remove(it) }
            _pendingClient.value = queue.firstOrNull()
        }
    }

    fun clear() {
        synchronized(lock) {
            allowed.clear()
            denied.clear()
            pendingByIp.clear()
            queue.clear()
            _pendingClient.value = null
        }
    }

    private fun expireLocked() {
        val expired = queue.filter { now() - it.requestedAt >= pendingTimeoutMs }
        expired.forEach {
            pendingByIp.remove(it.ip)
            denied.add(it.ip)
            queue.remove(it)
        }
        if (expired.isNotEmpty()) {
            _pendingClient.value = queue.firstOrNull()
        }
    }
}
