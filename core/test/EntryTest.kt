package no.rosbach.pass.core

import no.rosbach.pass.core.crypto.Plaintext
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EntryTest {
    private fun bytes(s: String) = s.encodeToByteArray()

    private fun parse(bytes: ByteArray) = Entry.parse(Plaintext(bytes))

    private fun assertRoundTrip(input: ByteArray) {
        assertContentEquals(input, parse(input).toBytes().bytes)
    }

    @Test
    fun `parse reads password, login and url`() {
        val entry = parse(bytes("s3cret\nlogin: alice\nurl: https://example.com\n"))
        assertContentEquals("s3cret".toCharArray(), entry.password)
        assertEquals("alice", entry.login)
        assertEquals("https://example.com", entry.url)
        assertEquals(listOf("login: alice", "url: https://example.com"), entry.lines)
    }

    @Test
    fun `field lookup is case-insensitive`() {
        val entry = parse(bytes("s3cret\nlogin: alice\n"))
        assertEquals("alice", entry.field("LOGIN"))
    }

    @Test
    fun `field returns the first match with the value trimmed`() {
        val entry = parse(bytes("pw\nLogin:   alice  \nlogin: bob\n"))
        assertEquals("alice", entry.field("login"))
        assertNull(entry.field("missing"))
    }

    @Test
    fun `login falls back through username, user and email`() {
        assertEquals("u1", parse(bytes("pw\nusername: u1\n")).login)
        assertEquals("u2", parse(bytes("pw\nuser: u2\n")).login)
        assertEquals("u3", parse(bytes("pw\nemail: u3\n")).login)
        assertEquals("first", parse(bytes("pw\nemail: e\nuser: x\nlogin: first\n")).login)
        assertEquals("x", parse(bytes("pw\nemail: e\nuser: x\n")).login)
        assertNull(parse(bytes("pw\nnotes: none\n")).login)
    }

    @Test
    fun `lines without a colon and otpauth lines are preserved and are not fields`() {
        val content = "pw\njust a note\notpauth://totp/example.com:alice?secret=JBSWY3DPEHPK3PXP\n"
        val entry = parse(bytes(content))
        assertEquals(listOf("just a note", "otpauth://totp/example.com:alice?secret=JBSWY3DPEHPK3PXP"), entry.lines)
        assertNull(entry.field("just a note"))
        assertNull(entry.field("otpauth"))
        assertContentEquals(bytes(content), entry.toBytes().bytes)
    }

    @Test
    fun `round-trip is byte-exact for LF with a trailing newline`() =
        assertRoundTrip(bytes("s3cret\nlogin: alice\nurl: https://example.com\n"))

    @Test
    fun `round-trip is byte-exact for CRLF`() =
        assertRoundTrip(bytes("s3cret\r\nlogin: alice\r\nurl: https://example.com\r\n"))

    @Test
    fun `round-trip is byte-exact without a trailing newline`() =
        assertRoundTrip(bytes("s3cret\nlogin: alice"))

    @Test
    fun `round-trip is byte-exact for a password only without newline`() =
        assertRoundTrip(bytes("s3cret"))

    @Test
    fun `round-trip is byte-exact for a password only with newline`() =
        assertRoundTrip(bytes("s3cret\n"))

    @Test
    fun `round-trip is byte-exact for an empty file`() {
        val entry = parse(ByteArray(0))
        assertEquals(0, entry.password.size)
        assertEquals(emptyList(), entry.lines)
        assertContentEquals(ByteArray(0), entry.toBytes().bytes)
    }

    @Test
    fun `round-trip is byte-exact for a later line containing byte 0xFF`() {
        val input = bytes("s3cret\nnote: ") + byteArrayOf(0xFF.toByte()) + bytes("\nlogin: alice\n")
        val entry = parse(input)
        assertEquals("note: \uFFFD", entry.lines[0])
        assertContentEquals(input, entry.toBytes().bytes)
    }

    @Test
    fun `round-trip is byte-exact for mixed line endings and blank lines`() =
        assertRoundTrip(bytes("s3cret\r\nlogin: alice\n\n\r\nurl: x\r\n\n"))

    @Test
    fun `withField on a CRLF entry keeps CRLF and replaces only that line`() {
        val entry = parse(bytes("s3cret\r\nnote: a\r\nlogin: alice\r\nurl: https://example.com\r\n"))
        val edited = entry.withField("login", "bob")
        assertContentEquals(
            bytes("s3cret\r\nnote: a\r\nlogin: bob\r\nurl: https://example.com\r\n"),
            edited.toBytes().bytes,
        )
        assertEquals("bob", edited.login)
        assertEquals("alice", entry.login)
    }

    @Test
    fun `withField appends a missing field`() {
        val entry = parse(bytes("s3cret\nlogin: alice\n"))
        val edited = entry.withField("url", "https://example.com")
        assertContentEquals(bytes("s3cret\nlogin: alice\nurl: https://example.com\n"), edited.toBytes().bytes)
        assertEquals("https://example.com", edited.url)
    }

    @Test
    fun `withField appends after a last line without trailing newline`() {
        val entry = parse(bytes("s3cret\r\nlogin: alice"))
        val edited = entry.withField("url", "https://example.com")
        assertContentEquals(bytes("s3cret\r\nlogin: alice\r\nurl: https://example.com"), edited.toBytes().bytes)
    }

    @Test
    fun `withField appends to a password-only entry`() {
        assertContentEquals(bytes("pw\nurl: x"), parse(bytes("pw")).withField("url", "x").toBytes().bytes)
        assertContentEquals(bytes("pw\nurl: x\n"), parse(bytes("pw\n")).withField("url", "x").toBytes().bytes)
    }

    @Test
    fun `withPassword keeps the other lines byte-exact`() {
        val rest = bytes("\r\nnote: ") + byteArrayOf(0xFF.toByte()) + bytes("\r\nlogin: alice\r\n")
        val entry = parse(bytes("old") + rest)
        val newPassword = "n3w".toCharArray()
        val edited = entry.withPassword(newPassword)
        newPassword.fill('x')
        assertContentEquals("n3w".toCharArray(), edited.password)
        assertContentEquals(bytes("n3w") + rest, edited.toBytes().bytes)
        assertContentEquals("old".toCharArray(), entry.password)
    }

    @Test
    fun `new builds an LF entry with a trailing newline`() {
        val entry = Entry.new("pw".toCharArray(), "alice", null)
        assertEquals("pw\nlogin: alice\n", entry.toBytes().bytes.decodeToString())
        assertEquals(
            "pw\nlogin: alice\nurl: https://example.com\n",
            Entry.new("pw".toCharArray(), "alice", "https://example.com").toBytes().bytes.decodeToString(),
        )
        assertEquals("pw\n", Entry.new("pw".toCharArray(), null, null).toBytes().bytes.decodeToString())
    }

    @Test
    fun `password decodes multi-byte UTF-8`() {
        val entry = parse(bytes("pæss€\nlogin: alice\n"))
        assertContentEquals("pæss€".toCharArray(), entry.password)
        assertContentEquals(bytes("pæss€\nlogin: alice\n"), entry.toBytes().bytes)
    }

    @Test
    fun `clear zeroes the password`() {
        val entry = parse(bytes("s3cret\nlogin: alice\n"))
        entry.clear()
        assertTrue(entry.password.all { it == '\u0000' })
    }
}
