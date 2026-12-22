package io.github.xororz.localdream.network

import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkOriginTest {
    @Test
    fun originIncludesEffectivePortAndScheme() {
        assertEquals("https://example.com:443", NetworkOrigin.of("https://example.com/a".toHttpUrl()))
        assertEquals("http://example.com:8080", NetworkOrigin.of("http://example.com:8080/a".toHttpUrl()))
        assertEquals("https://example.com:8443", NetworkOrigin.of("https://example.com:8443/a".toHttpUrl()))
    }

    @Test
    fun ipv6OriginIsBracketed() {
        assertEquals("http://[2001:db8::1]:8080", NetworkOrigin.of("http://[2001:db8::1]:8080/a".toHttpUrl()))
    }

    @Test
    fun displayUrlOmitsQueryAndCredentials() {
        assertEquals(
            "https://example.com:443/path",
            NetworkOrigin.displayUrl("https://user:pass@example.com/path?token=secret".toHttpUrl()),
        )
    }

    @Test
    fun onlyLoopbackIsBypassed() {
        assertTrue(NetworkOrigin.isLoopback("localhost"))
        assertTrue(NetworkOrigin.isLoopback("LOCALHOST"))
        assertTrue(NetworkOrigin.isLoopback("127.0.0.1"))
        assertTrue(NetworkOrigin.isLoopback("127.0.1.2"))
        assertTrue(NetworkOrigin.isLoopback("::1"))
        assertFalse(NetworkOrigin.isLoopback("192.168.1.2"))
        assertFalse(NetworkOrigin.isLoopback("127.0.0.1.evil.com"))
        assertFalse(NetworkOrigin.isLoopback("127.0.0.999"))
        assertFalse(NetworkOrigin.isLoopback("localhost.example.com"))
        assertFalse(NetworkOrigin.isLoopback("example.com"))
    }
}
