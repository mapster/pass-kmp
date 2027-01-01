package no.rosbach.pass.core.search

import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.throwIfError
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.measureTime

class EntrySearchTest {
    private fun name(path: String) = EntryName.parse(path).throwIfError()

    private fun search(query: String, vararg paths: String, score: (EntryName) -> Double = { 0.0 }) =
        EntrySearch.search(query, paths.map(::name), score)

    private fun found(query: String, vararg paths: String, score: (EntryName) -> Double = { 0.0 }) =
        search(query, *paths, score = score).map { it.name.path }

    /** The indices to highlight in [path], the only entry. */
    private fun matched(query: String, path: String) = search(query, path).single().matched

    @Test
    fun `the profile is the top-level folder`() {
        assertEquals("personal", name("personal/mail.example/alice").profile)
        assertNull(name("example.com").profile)
    }

    @Test
    fun `an empty query lists the most used first, then by name`() {
        // The shortest path is last, as the length only counts for a real query.
        val paths = arrayOf("z", "personal/example.com", "work/example.org", "personal/alice.example")
        for (query in listOf("", "  ")) {
            val hits = search(query, *paths) { if (it.path == "work/example.org") 2.0 else 0.0 }

            assertEquals(
                listOf("work/example.org", "personal/alice.example", "personal/example.com", "z"),
                hits.map { it.name.path },
            )
            assertTrue(hits.all { it.matched.isEmpty() })
        }
    }

    @Test
    fun `every word must match, in any order`() {
        val paths = arrayOf("personal/example.com", "personal/mail.example/alice", "work/mail.example/bob")

        assertEquals(listOf("personal/mail.example/alice"), found("alice mail", *paths))
        assertEquals(listOf("personal/mail.example/alice"), found("  mail   alice ", *paths))
        assertEquals(emptyList(), found("alice bob", *paths))
    }

    @Test
    fun `the start of a part beats the middle, which beats scattered letters`() {
        assertEquals(
            listOf("work/example.org", "work/hexa.test", "work/e-x-a.test"),
            found("exa", "work/e-x-a.test", "work/hexa.test", "work/example.org"),
        )
    }

    @Test
    fun `a part starts after each separator`() {
        // The use would put the middle match first.
        for (path in listOf("exa", "long/exa", "long.exa", "long-exa", "long_exa", "long exa")) {
            assertEquals(listOf(path, "hexa"), found("exa", "hexa", path) { if (it.path == "hexa") 1.0 else 0.0 })
        }
    }

    @Test
    fun `use decides within the same kind of match, but not across kinds`() {
        val scores = mapOf("work/example.org" to 1.0, "work/hexa.test" to 9.0)

        assertEquals(
            listOf("work/example.org", "personal/example.com", "work/hexa.test"),
            found("exa", "personal/example.com", "work/hexa.test", "work/example.org") { scores[it.path] ?: 0.0 },
        )
    }

    @Test
    fun `an entry ranks by its worst word`() {
        // One word starts a part in both, but the other is only in the middle of the first.
        assertEquals(
            listOf("work/mail.example", "work/gmail.example"),
            found("work mail", "work/gmail.example", "work/mail.example") { if ("gmail" in it.path) 5.0 else 0.0 },
        )
    }

    @Test
    fun `equal matches are ordered by the shorter path, then by name`() {
        assertEquals(
            listOf("work/exa", "work/exb", "personal/exa"),
            found("ex", "personal/exa", "work/exb", "work/exa"),
        )
    }

    @Test
    fun `matched indices are those of the best match`() {
        assertEquals(listOf(5, 6, 7), matched("exa", "work/example.org"))
        assertEquals(listOf(5, 6, 7), matched("exa", "hexa/example.org"), "the start of a part, not the middle")
        assertEquals(listOf(6, 7, 8), matched("exa", "work/hexa.test"))
        assertEquals(listOf(5, 7, 9), matched("exa", "work/e-x-a.test"))
        assertEquals(listOf(0, 1, 2), matched("exa", "exa/example.org"), "the first of several")
    }

    @Test
    fun `matched indices of several words are sorted, each once`() {
        assertEquals(listOf(0, 1, 5, 6, 7), matched("exa wo ex", "work/example.org"))
    }

    @Test
    fun `case is ignored, also for letters whose case changes their length`() {
        assertEquals(listOf(5, 6, 7), matched("EXA", "work/example.org"))
        assertEquals(listOf(5, 6, 7), matched("exa", "work/EXAMPLE.org"))
        assertEquals(listOf(3, 4, 5), matched("exa", "İİ/example"))
        assertEquals(listOf(0, 1), matched("is", "İstanbul.example"))
        assertEquals(listOf(0, 1), matched("ÆR", "ærøy.example"))
        assertEquals(listOf(3, 4, 5), matched("exa", "ßŉ/example"))
    }

    @Test
    fun `a character outside the basic plane is matched and highlighted whole`() {
        // U+1F600 and U+1F601 share their first half, and U+1FA00 has the second half of U+1F600.
        assertEquals(listOf(0, 1), matched("\uD83D\uDE00", "\uD83D\uDE00/x"))
        assertEquals(emptyList(), found("\uD83D\uDE00", "\uD83D\uDE01/\uD83E\uDE00"))
        assertEquals(emptyList(), found("\uD83D", "\uD83D\uDE00/x"))
        assertEquals(listOf(3, 4, 5), matched("exa", "\uD83D\uDE00/exa"))
        assertEquals(listOf(0, 1), matched("\uD801\uDC28", "\uD801\uDC00/x"), "case is ignored there too")
    }

    @Test
    fun `å typed in either form finds a name stored in either form`() {
        val nfc = "\u00E5"
        val nfd = "a\u030A"
        for (stored in listOf(nfc, nfd)) {
            for (typed in listOf(nfc, nfd, "\u00C5", "A\u030A", "\u212B")) {
                assertEquals(listOf("p/$stored.example"), found("p $typed.ex", "p/$stored.example", "p/a.example"))
            }
        }
    }

    @Test
    fun `the matched indices are those of the name as it is stored`() {
        assertEquals(listOf(2, 3), matched("\u00E5b", "x/\u00E5bc"))
        assertEquals(listOf(2, 3, 4), matched("\u00E5b", "x/a\u030Abc"), "the letter and its ring")
        assertEquals(listOf(4, 5, 6), matched("exa", "a\u030A./example"), "after a letter in two parts")
        assertEquals(listOf(0, 1, 4), matched("\u00E5e", "A\u030A./e"), "scattered")
        assertEquals(listOf(2, 3, 4, 5), matched("\u00E5\uD83D\uDE00", "x/a\u030A\uD83D\uDE00"))
    }

    @Test
    fun `letters of several parts are matched whole, whatever the order of the parts`() {
        // Hangul has letters of two or three parts, none of which is a mark.
        assertEquals(listOf(1, 2, 3), matched("\uD55C", "x\u1112\u1161\u11ABy"))
        assertEquals(listOf(4), matched("y", "x\u1112\u1161\u11ABy"))
        // The acute belongs to the letter, though there is a cedilla between them, which has no letter with it.
        assertEquals(listOf(1, 2, 3), matched("\u00E1\u0327", "xa\u0327\u0301y"))
        // The dot above and the dot below, in the wrong order.
        assertEquals(listOf(1, 2, 3), matched("q\u0323\u0307", "xq\u0307\u0323y"))
        // Next to a letter in two parts, one that can't be a single character is as in any other name.
        assertEquals(listOf(2), matched("q", "a\u030Aq\u0307"))
    }

    @Test
    fun `the score of an entry is asked for once`() {
        var asked = 0
        val hits = search("e", *Array(50) { "example-$it" }) { (asked++).toDouble() }

        assertEquals(50, asked)
        assertEquals("example-49", hits.first().name.path)
    }

    @Test
    fun `a thousand entries are searched in no time`() {
        // Long names that almost match everywhere, which is the most work.
        val names = List(1000) { name("personal/${"exampl".repeat(30)}/mail.example-$it") }
        val inTwoParts = List(1000) { name("personal/${"exa\u030Ampl".repeat(20)}/mail.example-$it") }

        for (names in listOf(names, inTwoParts)) for (query in listOf("", "example", "mail exa 9", "examplexamplez")) {
            // The fastest of several, so that neither warming up nor other processes count.
            val fastest = List(20) {
                measureTime { check(EntrySearch.search(query, names) { 0.0 }.size <= names.size) }
            }.min()
            // It is 2 to 20 ms on a computer that does nothing else, and GitHub's are slow.
            assertTrue(fastest < 250.milliseconds, "'$query' took $fastest")
        }
    }
}
