package no.rosbach.pass.core.site

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotEquals
import kotlin.test.assertNull

class SiteTest {
    @Test
    fun `a host is compared in lower case, as ASCII and without a trailing dot`() {
        val hosts = mapOf(
            "example.com" to "example.com",
            "LOGIN.Example.COM" to "login.example.com",
            "example.com." to "example.com",
            "localhost" to "localhost",
            "my_host-1.example.com" to "my_host-1.example.com",
            "bl\u00e5b\u00e6r.example" to "xn--blbr-roah.example",
            "BL\u00c5B\u00c6R.example" to "xn--blbr-roah.example",
            "bla\u030ab\u00e6r.example" to "xn--blbr-roah.example",
            "XN--BLBR-ROAH.example" to "xn--blbr-roah.example",
            "b\u00fccher.example" to "xn--bcher-kva.example",
            "\u98df\u72ee.example" to "xn--85x722f.example",
            "\ud83d\udca9.example" to "xn--ls8h.example",
            "192.0.2.1" to "192.0.2.1",
            "192.0.2.1." to "192.0.2.1",
        )
        for ([text, host] in hosts) {
            assertEquals(host, normalizedHost(text), text)
            assertEquals(host, normalizedHost(host), "again: $text")
        }
    }

    @Test
    fun `the sharp s and the final sigma are letters of their own, as in browsers`() {
        assertEquals("xn--strae-oqa.example", normalizedHost("stra\u00dfe.example"))
        assertEquals("xn--strae-oqa.example", normalizedHost("xn--strae-oqa.example"))
        assertNotEquals(normalizedHost("\u03bf\u03c2"), normalizedHost("\u03bf\u03c3"))
        assertNull(normalizedHost("STRA\u1e9eE.example"), "browsers don't agree on this one")
    }

    @Test
    fun `what is more or less than a host is none`() {
        val texts = listOf(
            "", ".", "..", ".example.com", "example.com..", "a..example.com",
            "example.com:443", "alice@example.com", "alice:x@example.com", "https://example.com", "example.com/",
            "//example.com", "example.com?a", "example.com#a", "example%2ecom", "example.com%00", "ex%61mple.com",
            "example.com\\", "example .com", " example.com", "example.com\n", "example.com\u0000", "*.example.com",
            "a".repeat(64) + ".example", List(64) { "abc" }.joinToString("."), "a".repeat(100_000),
        )
        for (text in texts) assertNull(normalizedHost(text), text.take(80))
    }

    @Test
    fun `letters that stand for others aren't guessed at`() {
        val texts = listOf(
            "\uff45xample.com", // a full-width e
            "example\u3002com", "example\uff0ecom", "example\uff61com", // dots
            "\u212aelvin.example", "\u0130stanbul.example", // these have the lower case of an ASCII letter
            "exam\u200dple.com", "exam\u00adple.com", "\u202eexample.com", // not visible
            "\u2100.example", "\ufb01sh.example", "\ud800.example",
        )
        for (text in texts) assertNull(normalizedHost(text), text)
    }

    @Test
    fun `a punycode label must be the one that its letters give`() {
        val labels = listOf(
            "xn--", "xn---", "xn--example-", "xn--example", "xn--a", "xn--99999999", "xn--a-\u00e5",
            // Letters that a browser would have changed: a capital, a full-width one, and an a with a separate ring.
            "xn--blbr-dka8p", "xn--xample-hy68a", "xn--blabr-vra849a",
        )
        for (label in labels) assertNull(normalizedHost("$label.example"), label)
    }

    @Test
    fun `a look-alike is another host`() {
        // The first letter is Cyrillic.
        assertNotEquals("example.com", normalizedHost("\u0435xample.com"))
        assertEquals("xn--xample-2of.com", normalizedHost("\u0435xample.com"))
    }

    @Test
    fun `an address is only one in its usual notation`() {
        val texts = listOf(
            "127.1", "2130706433", "0x7f.0.0.1", "0x7f000001", "0177.0.0.1", "127.0.0.01", "256.0.0.1", "1.2.3",
            "1.2.3.4.5", "example.1", "example.0x1", "a.0x", "[::1]", "::1", "[2001:db8::1]", "2001:db8::1",
            "\uff11.2.3.4", "\u0661.2.3.4",
        )
        for (text in texts) assertNull(normalizedHost(text), text)
        assertEquals("1.example", normalizedHost("1.example"))
        assertEquals("0x1.example", normalizedHost("0x1.example"))
    }

    @Test
    fun `a target only takes a host in the form that is compared`() {
        val id = AppId("com.example.android", "0".repeat(64))
        for (host in listOf("Example.com", "example.com.", "example.com:443", "")) {
            val _ = assertFailsWith<IllegalArgumentException> { FillTarget.Website(host, isSecure = true, id) }
            val _ = assertFailsWith<IllegalArgumentException> { FillTarget.Claimed(id, host, isSecure = true) }
        }
    }

    @Test
    fun `a certificate has one form`() {
        for (text in listOf("AB".repeat(32), "ab:".repeat(32), "ab".repeat(31), "xy".repeat(32))) {
            val _ = assertFailsWith<IllegalArgumentException>(text) { AppId("com.example.android", text) }
        }
    }

    @Test
    fun `an app is known by the certificate that it is signed with`() {
        val [one, other] = listOf("one".encodeToByteArray(), "other".encodeToByteArray())
        fun certificate(vararg signers: ByteArray) = AppId.of("com.example.android", signers.toList()).certificate

        // printf one | sha256sum
        assertEquals("7692c3ad3540bb803c020b3aee66cd8887123234ea0c6e7143c0add73ff431ed", certificate(one))
        assertNotEquals(certificate(one), certificate(other))
        // With several, it is all of them, in any order, and none of them alone.
        assertEquals(certificate(one, other), certificate(other, one))
        assertEquals(3, setOf(certificate(one, other), certificate(one), certificate(other)).size)
        assertEquals(AppId.UNKNOWN, certificate())
    }
}
