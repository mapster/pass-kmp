package no.rosbach.pass.core

import no.rosbach.pass.core.crypto.Plaintext
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class EntryEditingTest {
    /** Each char is one byte, so that `\u00FF` is a byte that isn't UTF-8. */
    private fun parse(content: String) = Entry.parse(Plaintext(content.toByteArray(Charsets.ISO_8859_1)))

    private fun Entry.content() = toBytes().bytes.toString(Charsets.ISO_8859_1)

    private val sample = "pw\r\nnote \u00FF\r\nUsername:me\r\n\r\nURL:  https://example.com\r\notpauth://totp/x"

    @Test
    fun `the other lines are those that login and url don't come from`() {
        assertEquals(listOf("note \uFFFD", "", "otpauth://totp/x"), parse(sample).otherLines)
        assertEquals(
            listOf("email: e", "login: second", "url: second"),
            parse("pw\nemail: e\nlogin: first\nlogin: second\nurl:\nurl: second\n").otherLines,
        )
    }

    @Test
    fun `changing only the login changes only its value`() {
        val edited = parse(sample).withLogin("you")

        assertEquals(sample.replace("Username:me", "Username:you"), edited.content())
        assertEquals("you", edited.login)
    }

    @Test
    fun `the login changes on the line that it is read from`() {
        assertEquals(
            "pw\nemail: e\nlogin: you\nlogin: b\nuser: u\n",
            parse("pw\nemail: e\nlogin: a\nlogin: b\nuser: u\n").withLogin("you").content(),
        )
    }

    @Test
    fun `the URL keeps the spaces before it`() {
        assertEquals(
            sample.replace("https://example.com", "https://example.org"),
            parse(sample).withUrl("https://example.org").content(),
        )
    }

    @Test
    fun `spaces around the key and after the value are kept`() {
        assertEquals("pw\n Login :\tyou \t\n", parse("pw\n Login :\tme \t\n").withLogin(" you ").content())
    }

    @Test
    fun `an empty value can be filled in`() {
        assertEquals("pw\nlogin:you\n", parse("pw\nlogin:\n").withLogin("you").content())
        assertEquals("pw\nlogin: you\n", parse("pw\nlogin: \n").withLogin("you").content())
    }

    @Test
    fun `a value that starts with two slashes is still read as the URL`() {
        val edited = parse("pw\nurl:x\n").withUrl("//example.com")

        assertEquals("pw\nurl: //example.com\n", edited.content())
        assertEquals("//example.com", edited.url)
    }

    @Test
    fun `the value that is there already changes nothing`() {
        val content = "pw\nlogin: m\u00FF\n"
        val entry = parse(content)

        assertEquals(content, entry.withLogin(entry.login).content())
    }

    @Test
    fun `a cleared login removes its line`() {
        for (cleared in listOf(null, "", " \t")) {
            val edited = parse(sample).withLogin(cleared)

            assertEquals(sample.replace("Username:me\r\n", ""), edited.content())
            assertNull(edited.login)
        }
        assertEquals("pw\nuser: b\n", parse("pw\nlogin: a\nuser: b\n").withLogin(null).content())
        assertEquals("pw\n", parse("pw\n").withLogin(null).content())
    }

    @Test
    fun `a login that wasn't there comes last`() {
        assertEquals("pw\nnote\nlogin: me\n", parse("pw\nnote\n").withLogin("me").content())
        assertEquals("pw\r\nnote\r\nurl: x\r\n", parse("pw\r\nnote\r\n").withUrl("x").content())
        assertEquals("pw\nlogin: me\n", parse("pw\n").withLogin("me").content())
    }

    @Test
    fun `an entry without a line break at the end gets one before a new line, and still ends without`() {
        assertEquals("pw\r\nnote\r\nlogin: me", parse("pw\r\nnote").withLogin("me").content())
        assertEquals("pw\nlogin: me", parse("pw").withLogin("me").content())
        assertEquals("pw\nnote\nmore", parse("pw\nnote").withOtherLines(listOf("note", "more")).content())
    }

    @Test
    fun `an empty line that becomes the last one is still there`() {
        val edited = parse("pw\nnote\n\nlogin: me").withLogin(null)

        assertEquals("pw\nnote\n\n", edited.content())
        assertEquals(listOf("note", ""), parse(edited.content()).lines)
    }

    @Test
    fun `a CR at the end of the content stays a part of its line`() {
        assertEquals("pw\nnote\r\r\nlogin: me", parse("pw\nnote\r").withLogin("me").content())
        assertEquals("pw\r\r\nlogin: me", parse("pw\r").withLogin("me").content())
    }

    @Test
    fun `the same other lines give the same bytes`() {
        val entry = parse(sample)

        assertEquals(sample, entry.withOtherLines(entry.otherLines).content())
    }

    @Test
    fun `a line added at the end leaves the others`() {
        val entry = parse(sample)

        assertEquals("$sample\r\nnew", entry.withOtherLines(entry.otherLines + "new").content())
    }

    @Test
    fun `a line removed above the login keeps the login's place`() {
        assertEquals(
            "pw\na\nlogin: me\nurl: x\nc\n",
            parse("pw\na\nb\nlogin: me\nurl: x\nc\n").withOtherLines(listOf("a", "c")).content(),
        )
    }

    @Test
    fun `without a kept line before them, login and URL come first`() {
        assertEquals(
            "pw\nurl: x\nlogin: me\nnew\nb\n",
            parse("pw\na\nurl: x\nlogin: me\nb\n").withOtherLines(listOf("new", "b")).content(),
        )
    }

    @Test
    fun `a line with bytes that aren't UTF-8 survives between two edited ones`() {
        val edited = parse("pw\na\nnote \u00FF\r\nb\n").withOtherLines(listOf("a2", "note \uFFFD", "b2"))

        assertEquals("pw\na2\nnote \u00FF\r\nb2\n", edited.content())
    }

    @Test
    fun `as many lines as possible are kept, also when some are the same`() {
        val edited = parse("pw\nx \u00FF\na \u00FF\n\nb \u00FF\n\nc \u00FF\ny \u00FF\n")
            .withOtherLines(listOf("new", "a \uFFFD", "", "", "c \uFFFD", "b \uFFFD", "y"))

        assertEquals("pw\nnew\na \u00FF\n\n\nc \u00FF\nb \uFFFD\ny\n".encodeLatin(), edited.content())
    }

    /** [content] gives bytes, so U+FFFD that was typed is three of them. */
    private fun String.encodeLatin() = replace("\uFFFD", "\u00EF\u00BF\u00BD")

    @Test
    fun `of very many lines, those at the start and the end are kept`() {
        val middle = List(3000) { "line $it" }
        val entry = parse("pw\nfirst \u00FF\n${middle.joinToString("\n")}\nlast \u00FF\n")
        val edited = entry.withOtherLines(listOf("first \uFFFD", "new") + middle.drop(1) + "last \uFFFD")

        assertEquals("pw\nfirst \u00FF\nnew\n${middle.drop(1).joinToString("\n")}\nlast \u00FF\n", edited.content())
    }

    @Test
    fun `a new line may have a CR, but not an LF`() {
        val edited = parse("pw\nlogin: me\n").withOtherLines(listOf("a\rb", "c\r"))

        assertEquals(listOf("login: me", "a\rb", "c\r"), parse(edited.content()).lines)
        assertFailsWith<IllegalArgumentException> { parse("pw").withOtherLines(listOf("a\nb")) }
        assertFailsWith<IllegalArgumentException> { parse("pw").withLogin("a\nb") }
        assertFailsWith<IllegalArgumentException> { parse("pw\nurl: x").withUrl("a\nb") }
    }

    @Test
    fun `a password line that isn't UTF-8 survives a change of the login`() {
        val entry = parse("p\u00FFw\nlogin: me\n")

        assertEquals("p\u00FFw\nlogin: you\n", entry.withLogin("you").content())
        assertEquals("p\u00FFw\nlogin: me\nnew\n", entry.withOtherLines(listOf("new")).content())
        assertEquals("p\u00FFw\nlogin: me\n", entry.copy().content())
    }

    @Test
    fun `a password line that isn't UTF-8 isn't exact until there is a new password`() {
        val entry = parse("p\u00FFw\nlogin: me\n")
        assertFalse(entry.isPasswordExact)
        assertFalse(entry.withLogin("you").isPasswordExact)

        val edited = entry.withPassword("new".toCharArray())
        assertTrue(edited.isPasswordExact)
        assertEquals("new\nlogin: me\n", edited.content())
        assertTrue(parse("p\u00C3\u00A6w").isPasswordExact)
        assertTrue(parse("\u00EF\u00BF\u00BD").isPasswordExact, "U+FFFD itself is UTF-8")
        assertTrue(parse("").isPasswordExact)

        val lines = parse("pw\n\u00FF\ntext\n\u00EF\u00BF\u00BD\n")
        assertEquals(listOf(false, true, true), lines.lines.indices.map { lines.isLineExact(it) })
    }

    @Test
    fun `clearing the entry wipes the raw password line too`() {
        val entry = parse("p\u00FFw\nlogin: me\n")
        entry.clear()

        assertTrue(entry.password.all { it == '\u0000' })
        assertEquals("\u0000\u0000\u0000\nlogin: me\n", entry.content())
    }

    @Test
    fun `clearing one of two copies leaves the other`() {
        val edits = listOf<(Entry) -> Entry>(
            { it.copy() }, { it.withLogin("me") }, { it.withLogin(null) }, { it.withUrl("x") },
            { it.withOtherLines(it.otherLines) }, { it.withOtherLines(listOf("a")) },
        )
        for (password in listOf("pw", "p\u00FFw")) for (edit in edits) {
            val original = parse("$password\nlogin: me\n")
            val edited = edit(original)
            val before = edited.content()
            original.clear()
            assertEquals(before, edited.content())

            val other = edit(edited)
            edited.clear()
            assertTrue(other.content().startsWith("$password\n"))
            assertContentEquals(CharArray(password.length), edited.password)
        }
    }

    @Test
    fun `any edit parses back to what was asked for`() {
        val random = Random(4)
        repeat(1000) {
            val content = random.content()
            var entry = parse(content)
            assertEquals(content, entry.content())
            repeat(4) {
                val before = entry
                val case = "${content.show()}: ${before.content().show()}"
                when (random.nextInt(3)) {
                    0 -> {
                        val value = VALUES.random(random)
                        entry = before.withLogin(value)
                        assertSet(value, before, entry, Entry::login, case)
                    }
                    1 -> {
                        val value = VALUES.random(random)
                        entry = before.withUrl(value)
                        assertSet(value, before, entry, Entry::url, case)
                    }
                    else -> {
                        val wanted = random.edited(before.otherLines)
                        entry = before.withOtherLines(wanted)
                        val special = before.lines.toMutableList().apply { before.otherLines.forEach { remove(it) } }
                        assertEquals((wanted + special).sorted(), entry.lines.sorted(), case)
                        assertSubsequence(wanted, entry.lines, case)
                    }
                }
                val parsed = parse(entry.content())
                assertEquals(entry.lines, parsed.lines, case)
                assertContentEquals(before.password, parsed.password, case)
                assertEquals(before.isPasswordExact, parsed.isPasswordExact, case)
                assertEquals(before.content().passwordLine(), entry.content().passwordLine(), case)
                assertEquals(entry.content(), entry.withOtherLines(entry.otherLines).content(), case)
                entry = parsed
            }
        }
    }

    private fun assertSet(value: String?, before: Entry, after: Entry, field: (Entry) -> String?, case: String) {
        val old = field(before)
        when {
            value.isNullOrBlank() -> {
                assertEquals(before.lines.size - if (old == null) 0 else 1, after.lines.size, case)
                assertSubsequence(after.lines, before.lines, case)
            }
            old == null -> {
                assertEquals(value.trim(), field(after), case)
                assertEquals(before.lines, after.lines.dropLast(1), case)
            }
            else -> {
                assertEquals(value.trim(), field(after), case)
                assertEquals(before.otherLines, after.otherLines, case)
                val changed = before.lines.zip(after.lines).filter { [a, b] -> a != b }
                assertEquals(before.lines.size, after.lines.size, case)
                assertEquals(if (old == value.trim()) 0 else 1, changed.size, case)
            }
        }
    }

    private fun assertSubsequence(part: List<String>, whole: List<String>, case: String) {
        var found = 0
        for (line in whole) if (found < part.size && part[found] == line) found++
        assertEquals(part.size, found, "$part in $whole, $case")
    }

    private fun String.passwordLine() = substringBefore('\n').trimEnd('\r')

    private fun String.show() = replace("\r", "\\r").replace("\n", "\\n")

    private fun Random.content(): String = buildString {
        append(listOf("", "pw", "p\u00FFw", "p\rw", "pw\r").random(this@content))
        repeat(nextInt(8)) {
            append(listOf("\n", "\r\n").random(this@content))
            append(LINES.random(this@content))
        }
        if (nextBoolean()) append(listOf("\n", "\r\n").random(this@content))
    }

    private fun Random.edited(lines: List<String>): List<String> = buildList {
        for (line in lines) {
            if (nextInt(4) == 0) add(NEW_LINES.random(this@edited))
            if (nextInt(4) != 0) add(line)
        }
        if (nextInt(4) == 0) add(NEW_LINES.random(this@edited))
    }

    private companion object {
        val LINES = listOf(
            "", "", "  ", "note \u00FF", "a\rb", "c\r", "login: me", "Username:m\u00FF", " user : u ", "email:",
            "login:", "URL:  https://example.com", "url:", "url: b\t", "https://example.com", "otpauth://totp/x", ": x",
            "note: y",
        )
        val NEW_LINES = listOf("", " ", "new", "new\r", "n\u00E6w", "login: new", "url: new", "note: new", "a\rb")
        val VALUES = listOf(
            null, "", " ", "you", " y ou ", "//example.com", "https://example.org", "a\rb", "\u00E5", "a: b",
        )
    }
}
