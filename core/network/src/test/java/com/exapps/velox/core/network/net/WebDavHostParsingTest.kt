package com.exapps.velox.core.network.net

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * G-3a (security gate, audit v1.11): pins the `WebDavClient` credential
 * gate's host parser against the parser-differential shapes in the gate
 * report §4.3. The old hand-rolled parser split the authority on `/` and
 * took the substring after the last `@`, so `?@…`, `#@…` and `\@…` shapes
 * were misread as the configured host while OkHttp actually connects to
 * the attacker host. `httpHostOf`/`canonicalConfiguredHost` are internal
 * top-level functions backed by OkHttp `HttpUrl` (pure JVM), so these
 * tests need no Android classes and exercise the exact code `request()`
 * and `absoluteDavUrl` use.
 *
 * [gateAllows] mirrors the `request()` comparison: null host never
 * allows; otherwise canonical-vs-canonical, case-insensitive (port is
 * not compared — the gate is host-only by design).
 */
class WebDavHostParsingTest {

    private fun gateAllows(url: String, configuredHost: String = CONFIGURED_HOST): Boolean {
        val targetHost = httpHostOf(url) ?: return false
        return targetHost.equals(canonicalConfiguredHost(configuredHost), ignoreCase = true)
    }

    @Test
    fun `legitimate userinfo still resolves to the configured host`() {
        assertEquals("nas.local", httpHostOf("https://user@nas.local/music"))
        assertTrue(gateAllows("https://user@nas.local/music"))
        // Userinfo naming a different party does not change the real host.
        assertTrue(gateAllows("https://attacker@nas.local/music"))
    }

    @Test
    fun `userinfo pointing at a foreign host is blocked`() {
        assertEquals("attacker.example", httpHostOf("https://nas.local@attacker.example/music"))
        assertFalse(gateAllows("https://nas.local@attacker.example/music"))
    }

    @Test
    fun `question-mark at-sign shape resolves to the attacker host`() {
        // OkHttp terminates the authority at '?'; the old parser took the
        // substring after the last '@' and saw the configured host.
        assertEquals("attacker.example", httpHostOf("https://attacker.example?@nas.local/x"))
        assertFalse(gateAllows("https://attacker.example?@nas.local/x"))
    }

    @Test
    fun `hash at-sign shape resolves to the attacker host`() {
        assertEquals("attacker.example", httpHostOf("https://attacker.example#@nas.local/x"))
        assertFalse(gateAllows("https://attacker.example#@nas.local/x"))
    }

    @Test
    fun `backslash at-sign shape resolves to the attacker host`() {
        // OkHttp treats '\' as an authority terminator (path separator for
        // special schemes); the old parser split only on '/' and last '@'.
        assertEquals("attacker.example", httpHostOf("https://attacker.example\\@nas.local/x"))
        assertFalse(gateAllows("https://attacker.example\\@nas.local/x"))
    }

    @Test
    fun `dav and davs schemes map onto http and https for parsing`() {
        assertEquals("nas.local", httpHostOf("dav://nas.local/music"))
        assertEquals("nas.local", httpHostOf("davs://nas.local/music"))
        assertTrue(gateAllows("dav://nas.local/music"))
        assertTrue(gateAllows("davs://nas.local/music"))
        assertFalse(gateAllows("dav://attacker.example/music"))
        // Scheme matching is case-insensitive.
        assertEquals("nas.local", httpHostOf("DAV://nas.local/music"))
    }

    @Test
    fun `uppercase host canonicalises to the configured host`() {
        assertEquals("nas.local", httpHostOf("https://NAS.LOCAL/music"))
        assertTrue(gateAllows("https://NAS.LOCAL/music"))
        assertEquals("nas.local", canonicalConfiguredHost("NAS.LOCAL"))
    }

    @Test
    fun `ipv6 literal matches under both configured spellings`() {
        assertEquals("::1", httpHostOf("https://[::1]:8080/music"))
        assertEquals("::1", canonicalConfiguredHost("[::1]"))
        assertEquals("::1", canonicalConfiguredHost("::1"))
        assertTrue(gateAllows("https://[::1]:8080/music", configuredHost = "[::1]"))
        assertTrue(gateAllows("https://[::1]:8080/music", configuredHost = "::1"))
        assertFalse(gateAllows("https://[::2]:8080/music", configuredHost = "[::1]"))
    }

    @Test
    fun `unparseable and foreign-scheme urls fail closed`() {
        assertNull(httpHostOf("ftp://nas.local/music"))
        // OkHttp skips the empty authority segment, so host is "music";
        // the gate still denies via host mismatch (see below).
        assertEquals("music", httpHostOf("https:///music"))
        assertNull(httpHostOf("not a url"))
        assertNull(httpHostOf(""))
        assertFalse(gateAllows("ftp://nas.local/music"))
        assertFalse(gateAllows("https:///music"))
    }

    @Test
    fun `canonical configured host trims and lower-cases`() {
        assertEquals("nas.local", canonicalConfiguredHost("nas.local"))
        assertEquals("nas.local", canonicalConfiguredHost("  nas.local  "))
        // Host-only gate: an explicit port does not change the host match.
        assertTrue(gateAllows("https://nas.local:8080/music"))
    }

    private companion object {
        const val CONFIGURED_HOST = "nas.local"
    }
}
