package no.rosbach.pass.core.site

import java.nio.file.Path
import kotlin.io.path.exists
import kotlin.io.path.readLines
import kotlin.io.path.useLines
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PublicSuffixesTest {
    private fun check(host: String, registrable: String?) = assertEquals(registrable, ALL.registrable(host), host)

    /** Those of tests/test_psl.txt in https://github.com/publicsuffix/list, which is in the public domain. */
    @Test
    fun `the cases of the list's own tests`() {
        // Mixed case.
        check("COM", null)
        check("example.COM", "example.com")
        check("WwW.example.COM", "example.com")
        // A leading dot.
        check(".com", null)
        check(".example", null)
        check(".example.com", null)
        check(".example.example", null)
        // A top-level domain that isn't listed.
        check("example", null)
        check("example.example", "example.example")
        check("b.example.example", "example.example")
        check("a.b.example.example", "example.example")
        // One with only one rule.
        check("biz", null)
        check("domain.biz", "domain.biz")
        check("b.domain.biz", "domain.biz")
        check("a.b.domain.biz", "domain.biz")
        // One with some rules of two levels.
        check("com", null)
        check("example.com", "example.com")
        check("b.example.com", "example.com")
        check("a.b.example.com", "example.com")
        check("uk.com", null)
        check("example.uk.com", "example.uk.com")
        check("b.example.uk.com", "example.uk.com")
        check("a.b.example.uk.com", "example.uk.com")
        check("test.ac", "test.ac")
        // One with only a wildcard.
        check("mm", null)
        check("c.mm", null)
        check("b.c.mm", "b.c.mm")
        check("a.b.c.mm", "b.c.mm")
        // More complex ones.
        check("jp", null)
        check("test.jp", "test.jp")
        check("www.test.jp", "test.jp")
        check("ac.jp", null)
        check("test.ac.jp", "test.ac.jp")
        check("www.test.ac.jp", "test.ac.jp")
        check("kyoto.jp", null)
        check("test.kyoto.jp", "test.kyoto.jp")
        check("ide.kyoto.jp", null)
        check("b.ide.kyoto.jp", "b.ide.kyoto.jp")
        check("a.b.ide.kyoto.jp", "b.ide.kyoto.jp")
        check("c.kobe.jp", null)
        check("b.c.kobe.jp", "b.c.kobe.jp")
        check("a.b.c.kobe.jp", "b.c.kobe.jp")
        check("city.kobe.jp", "city.kobe.jp")
        check("www.city.kobe.jp", "city.kobe.jp")
        // A wildcard and exceptions.
        check("ck", null)
        check("test.ck", null)
        check("b.test.ck", "b.test.ck")
        check("a.b.test.ck", "b.test.ck")
        check("www.ck", "www.ck")
        check("www.www.ck", "www.ck")
        // US K12.
        check("us", null)
        check("test.us", "test.us")
        check("www.test.us", "test.us")
        check("ak.us", null)
        check("test.ak.us", "test.ak.us")
        check("www.test.ak.us", "test.ak.us")
        check("k12.ak.us", null)
        check("test.k12.ak.us", "test.k12.ak.us")
        check("www.test.k12.ak.us", "test.k12.ak.us")
        // In both forms, which here give the same.
        check("食狮.com.cn", "xn--85x722f.com.cn")
        check("食狮.公司.cn", "xn--85x722f.xn--55qx5d.cn")
        check("www.食狮.公司.cn", "xn--85x722f.xn--55qx5d.cn")
        check("shishi.公司.cn", "shishi.xn--55qx5d.cn")
        check("公司.cn", null)
        check("食狮.中国", "xn--85x722f.xn--fiqs8s")
        check("www.食狮.中国", "xn--85x722f.xn--fiqs8s")
        check("中国", null)
        check("xn--85x722f.com.cn", "xn--85x722f.com.cn")
        check("www.xn--85x722f.xn--55qx5d.cn", "xn--85x722f.xn--55qx5d.cn")
        check("shishi.xn--55qx5d.cn", "shishi.xn--55qx5d.cn")
        check("xn--55qx5d.cn", null)
        check("xn--85x722f.xn--fiqs8s", "xn--85x722f.xn--fiqs8s")
        check("xn--fiqs8s", null)
    }

    @Test
    fun `sites of others under a private suffix are apart`() {
        check("a.b.example.co.uk", "example.co.uk")
        check("co.uk", null)
        check("github.io", null)
        check("login.alice.github.io", "alice.github.io")
    }

    @Test
    fun `a trailing dot is the same host`() {
        check("www.example.com.", "example.com")
        check("co.uk.", null)
        check("example.com..", null)
    }

    @Test
    fun `an address, a name without a dot and what is no host have none`() {
        for (host in listOf("192.0.2.1", "localhost", "[2001:db8::1]", "", ".", "example.com:443", "a@example.com")) {
            check(host, null)
        }
    }

    @Test
    fun `it says whether the list knows the end of a host`() {
        for (host in listOf("com", "example.com", "a.b.test.ck", "www.ck", "alice.github.io", "食狮.中国")) {
            assertTrue(ALL.isListed(host), host)
        }
        for (host in listOf("nas.lan", "a.example.example", "localhost", "192.0.2.1", "example.com:443", "", "ck")) {
            assertFalse(ALL.isListed(host), host)
        }
    }

    @Test
    fun `comments, spaces and what follows a rule are skipped`() {
        val suffixes = PublicSuffixes.parse(sequenceOf("// org", "", "  ", "com and more", "co.uk\t// this", " net "))

        assertEquals("example.co.uk", suffixes.registrable("a.example.co.uk"))
        assertTrue(suffixes.isListed("example.com"))
        assertTrue(suffixes.isListed("example.net"))
        assertFalse(suffixes.isListed("example.org"))
    }

    @Test
    fun `a rule that can't be read is refused, as without it others would share a site`() {
        for (rule in listOf("a.*.com", "*", "!", "!*.com", "a..com", "*com", "co_m!", "192.0.2.1")) {
            assertFailsWith<IllegalArgumentException>(rule) { PublicSuffixes.parse(sequenceOf("com", rule)) }
        }
    }

    @Test
    fun `without a list, nothing is listed`() {
        val none = PublicSuffixes.parse(emptySequence())

        assertFalse(none.isListed("example.com"))
        assertNull(none.registrable("com"))
    }

    @Test
    fun `the list is whole, with its licence`() {
        val lines = LIST.readLines()

        assertTrue(lines.first().startsWith("// This Source Code Form is subject to the terms of the Mozilla Public"))
        assertEquals("// ===END PRIVATE DOMAINS===", lines.last { it.isNotBlank() })
        val markers = lines.filter { "===" in it }.map { it.removePrefix("// ===").removeSuffix("===") }
        assertEquals(
            listOf("BEGIN ICANN DOMAINS", "END ICANN DOMAINS", "BEGIN PRIVATE DOMAINS", "END PRIVATE DOMAINS"), markers,
        )
        assertTrue(lines.count { it.isNotBlank() && !it.startsWith("//") } > 10_000)
    }

    private companion object {
        /** The one that the Android apps have. The tests start in a directory of the project. */
        val LIST: Path = generateSequence(Path.of("").toAbsolutePath()) { it.parent }
            .map { it.resolve("phone/resources/no/rosbach/pass/phone/public_suffix_list.dat") }.first { it.exists() }

        val ALL = LIST.useLines(block = PublicSuffixes::parse)
    }
}
