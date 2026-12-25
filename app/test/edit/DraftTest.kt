package no.rosbach.pass.app.edit

import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.crypto.Plaintext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertNotNull

/** Each char of a content is one byte, so that `\u00FF` is a byte that isn't UTF-8. */
class DraftTest {
    private fun edit(content: String, password: String? = null, change: (Draft) -> Draft): String {
        val entry = Entry.parse(Plaintext(content.toByteArray(Charsets.ISO_8859_1)))
        val before = Draft.of("personal/example.com", entry)
        val after = before.changed(change)
        return after.applyTo(entry, before, password?.toCharArray()).toBytes().bytes.toString(Charsets.ISO_8859_1)
    }

    private fun new(draft: Draft): String =
        draft.toNewEntry("pw".toCharArray()).toBytes().bytes.toString(Charsets.ISO_8859_1)

    private val empty = Draft("personal/new", "", "", "")

    @Test
    fun `what isn't changed keeps its bytes`() {
        val contents = listOf(
            "", "pw", "pw\n", "pw\nlogin:\n", "pw\nlogin:", "pw\n\n", "pw\r\nlogin: a \r\nn\u00FFte\r\n\r\nurl:x",
            "p\u00FFw\nlogin: m\u00FF\n", "pw\nlogin:\nusername: b\n", "pw\nurl: a\nurl: b\nnote\r",
        )
        for (content in contents) {
            assertEquals(content, edit(content) { it })
            val rest = Regex("\r?\n[\\s\\S]*").find(content)?.value.orEmpty()
            assertEquals("new$rest", edit(content, "new") { it })
        }
    }

    @Test
    fun `a cleared login leaves the line that is a login after it, also when other lines change`() {
        val content = "pw\nlogin: a\nusername: b\nnote\n"
        assertEquals("pw\nusername: b\nnote\n", edit(content) { it.copy(login = "") })
        assertEquals(
            "pw\nusername: b\nnote\nmore\n",
            edit(content) { it.copy(login = "", otherLines = it.otherLines + "\nmore") },
        )
        assertEquals("pw\nnote\n", edit(content) { it.copy(login = "", otherLines = "note") })
        assertEquals("pw\nusername: c\nnote\n", edit(content) { it.copy(login = "", otherLines = "username: c\nnote") })
        assertEquals("pw\n", edit("pw\nlogin: a\nusername: b\nemail: c\n") { it.copy(login = "", otherLines = "") })
    }

    @Test
    fun `an empty login above a username loses neither`() {
        val content = "pw\nlogin:\nusername: b\n"
        assertEquals("pw\nlogin:\nusername: b\nurl: x\n", edit(content) { it.copy(url = "x") })
        assertEquals("pw\nlogin:\nusername: b\nmore\n", edit(content) { it.copy(otherLines = "username: b\nmore") })
        assertEquals("pw\nlogin:a\nusername: b\n", edit(content) { it.copy(login = "a") })
    }

    @Test
    fun `a cleared URL leaves the second one`() {
        val content = "pw\nurl: a\nurl: b\nnote\n"
        assertEquals("pw\nurl: b\nnote\n", edit(content) { it.copy(url = "") })
        assertEquals("pw\nurl: b\nmore\n", edit(content) { it.copy(url = "", otherLines = "url: b\nmore") })
        assertEquals("pw\nmore\n", edit(content) { it.copy(url = "", otherLines = "more") })
        assertEquals(
            "pw\nurl: b\nurl: b\n",
            edit("pw\nurl: a\nurl: b\n") { it.copy(url = "", otherLines = "url: b\nurl: b") },
        )
    }

    @Test
    fun `both can be cleared at once`() {
        val content = "pw\nlogin: a\nurl: a\nuser: b\nurl: b\n"
        assertEquals("pw\nuser: b\nurl: b\n", edit(content) { it.copy(login = "", url = " ") })
        assertEquals("pw\nuser: b\n", edit(content) { it.copy(login = "", url = "", otherLines = "user: b") })
    }

    @Test
    fun `other lines are split at line feeds only, and an empty text is no lines`() {
        assertEquals("pw\na\n\nb\n", edit("pw\n") { it.copy(otherLines = "a\n\nb") })
        assertEquals("pw\n", edit("pw\na\n") { it.copy(otherLines = "") })
        assertEquals("pw\na\u000Bb\rc\n", edit("pw\n") { it.copy(otherLines = "a\u000Bb\rc") })
    }

    @Test
    fun `lines that are pasted with CRLF don't keep the CR`() {
        assertEquals("pw\na\nb\n", edit("pw\n") { it.copy(otherLines = "a\r\nb\r") })
        // This one was there.
        assertEquals("pw\nnote\r\r\nmore", edit("pw\nnote\r") { it.copy(otherLines = it.otherLines + "\nmore") })
    }

    @Test
    fun `line breaks in a login or URL become spaces, but only where it was changed`() {
        assertEquals("pw\nlogin: a b\nurl: c\n", edit("pw\n") { it.copy(login = "a\r\nb\n", url = "\rc") })
        assertEquals("pw\nlogin: a\rb\nurl: x\n", edit("pw\nlogin: a\rb\n") { it.copy(url = "x") })
    }

    @Test
    fun `a new entry has the fields first, and only those that aren't blank`() {
        assertEquals("pw\n", new(empty))
        assertEquals("pw\n", new(empty.copy(login = " ")))
        assertEquals(
            "pw\nlogin: me\nurl: https://example.com\nnote\nlogin: b\n",
            new(empty.copy(login = "me ", url = "https://example.com", otherLines = "note\nlogin: b")),
        )
    }

    @Test
    fun `nothing that was typed is in what is logged`() =
        assertEquals("Draft", Draft("name", "login", "url", "lines").toString())

    @Test
    fun `a password can't have control characters or half a character`() {
        assertNull("pæss wörd 😀".toCharArray().passwordProblem())
        for (bad in listOf("a\nb", "a\r", "\t", "\u0000", "\u0085", "a\uD83D", "\uDE00b")) {
            val problem = assertNotNull(bad.toCharArray().passwordProblem())
            assertFalse(bad in problem)
        }
    }
}
