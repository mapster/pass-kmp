package no.rosbach.pass.app.text

import no.rosbach.pass.core.crypto.Fingerprint
import kotlin.test.Test
import kotlin.test.assertEquals

class DisplayTest {
    /** The text of a code point, which may be two characters. */
    private fun text(codePoint: Int) = String(Character.toChars(codePoint))

    private fun assertReplaced(vararg codePoints: Int) {
        for (codePoint in codePoints) {
            val hidden = text(codePoint)
            val expected = "a" + "\uFFFD".repeat(hidden.length) + "b"
            assertEquals(expected, "a${hidden}b".forDisplay(), "U+${codePoint.toString(16)}")
        }
    }

    private fun assertKept(vararg texts: String) = assertEquals(texts.toList(), texts.map { it.forDisplay() })

    @Test
    fun `characters that change the direction of the text are replaced`() =
        assertReplaced(
            0x061C, 0x200E, 0x200F, 0x202A, 0x202B, 0x202C, 0x202D, 0x202E, 0x2066, 0x2067, 0x2068, 0x2069,
        )

    @Test
    fun `characters that can't be seen are replaced`() =
        assertReplaced(
            0x00AD, 0x034F, 0x115F, 0x180E, 0x200B, 0x200C, 0x200D, 0x2060, 0x2064, 0x2065, 0x3164, 0xFEFF, 0xFFA0,
        )

    @Test
    fun `control characters and line breaks are replaced`() =
        assertReplaced(0x00, 0x09, 0x0A, 0x0D, 0x1B, 0x7F, 0x85, 0x9B, 0x2028, 0x2029)

    @Test
    fun `both halves of a tag character are replaced`() = assertReplaced(0xE0001, 0xE0041, 0xE007F, 0xE0100)

    @Test
    fun `half a surrogate pair is replaced`() {
        assertEquals("a\uFFFDb", "a\uD83Db".forDisplay())
        assertEquals("a\uFFFDb", "a\uDE00b".forDisplay())
        assertEquals("\uFFFD\uFFFD", "\uDE00\uD83D".forDisplay())
    }

    @Test
    fun `other text stays as it is`() =
        assertKept(
            "", "personal/example.com", "é", "e\u0301", "日本語", "한국어", "עברית", "العربية",
            "\uD83D\uDE00", "\uD83D\uDC4B\uD83C\uDFFD",
        )

    @Test
    fun `a variation selector is kept after a symbol only`() {
        assertKept("\u2764\uFE0F", "\uD83C\uDFD6\uFE0F")
        assertReplaced(0xFE0F, 0xFE0E, 0xFE00)
        assertEquals("\u2764\uFE0F\uFFFD", "\u2764\uFE0F\uFE0F".forDisplay())
    }

    @Test
    fun `indices still fit`() {
        val family = "\uD83D\uDC68\u200D\uD83D\uDC67/example"
        assertEquals("\uD83D\uDC68\uFFFD\uD83D\uDC67/example", family.forDisplay())
    }

    private fun assertExact(expected: String, text: String) {
        val shown = text.forExactDisplay()
        assertEquals(expected, shown.text)
        assertEquals(expected != text, shown.hasHidden)
    }

    @Test
    fun `in exact text, everything that looks like nothing is replaced`() {
        assertExact("correct horse", "correct horse")
        assertExact("a\uFFFDb", "a\u200Bb")
        assertExact("a\uFFFDb", "a\u202Eb")
        assertExact("\uFFFDab\uFFFD\uFFFD", " ab  ")
        assertExact("a\uFFFDb \uFFFDc", "a\u00A0b \u2003c")
        assertExact("\uFFFD\uFFFD", "  ")
        assertExact("", "")
    }

    @Test
    fun `a fingerprint is in groups of four`() {
        val fingerprint = Fingerprint("0123456789ABCDEF0123456789ABCDEF01234567")
        assertEquals("0123 4567 89AB CDEF 0123 4567 89AB CDEF 0123 4567", fingerprint.forDisplay())
    }
}
