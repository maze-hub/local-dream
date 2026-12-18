package io.github.xororz.localdream.remote

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WebAccessAuthorizerTest {
    @Test
    fun newClientIsPendingAndDuplicateChecksDoNotQueueTwice() {
        val authorizer = WebAccessAuthorizer()
        assertEquals(WebClientDecision.PENDING, authorizer.check("192.168.1.2", "browser"))
        assertEquals(WebClientDecision.PENDING, authorizer.check("192.168.1.2", "browser"))
        assertEquals("192.168.1.2", authorizer.pendingClient.value?.ip)
    }

    @Test
    fun allowPersistsUntilClear() {
        val authorizer = WebAccessAuthorizer()
        authorizer.check("192.168.1.2", "browser")
        assertEquals(false, authorizer.isAllowed("192.168.1.2"))
        authorizer.allow("192.168.1.2")
        assertEquals(true, authorizer.isAllowed("192.168.1.2"))
        assertEquals(WebClientDecision.ALLOWED, authorizer.check("192.168.1.2", "browser"))
        assertEquals(1, authorizer.allowedCount)
        authorizer.clear()
        assertEquals(WebClientDecision.PENDING, authorizer.check("192.168.1.2", "browser"))
        assertEquals(0, authorizer.allowedCount)
    }

    @Test
    fun denyDoesNotLeakIntoAnotherDevice() {
        val authorizer = WebAccessAuthorizer()
        authorizer.check("192.168.1.2", "browser")
        authorizer.deny("192.168.1.2")
        assertEquals(WebClientDecision.DENIED, authorizer.check("192.168.1.2", "browser"))
        assertEquals(WebClientDecision.PENDING, authorizer.check("192.168.1.3", "browser"))
    }

    @Test
    fun pendingRequestTimesOutAsDenied() {
        var time = 1_000L
        val authorizer = WebAccessAuthorizer(pendingTimeoutMs = 50L) { time }
        authorizer.check("192.168.1.2", "browser")
        time += 49L
        assertEquals(WebClientDecision.PENDING, authorizer.check("192.168.1.2", "browser"))
        time += 1L
        assertEquals(WebClientDecision.DENIED, authorizer.check("192.168.1.2", "browser"))
        assertNull(authorizer.pendingClient.value)
    }

    @Test
    fun allowCanOverrideAnExpiredDecision() {
        var time = 0L
        val authorizer = WebAccessAuthorizer(pendingTimeoutMs = 10L) { time }
        authorizer.check("192.168.1.2", "browser")
        time = 20L
        authorizer.check("192.168.1.2", "browser")
        authorizer.allow("192.168.1.2")
        assertEquals(WebClientDecision.ALLOWED, authorizer.check("192.168.1.2", "browser"))
    }
}
