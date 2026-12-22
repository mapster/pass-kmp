package no.rosbach.pass.core

import no.rosbach.pass.core.errors.InvalidEntryName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.test.fail

class EntryNameTest {
    @Test
    fun `parse splits a nested path into segments, leaf and parent`() {
        val name = EntryName.parse("a/b/c").throwIfError()
        assertEquals("a/b/c", name.path)
        assertEquals(listOf("a", "b", "c"), name.segments)
        assertEquals("c", name.leaf)
        assertEquals("a/b", name.parent)
    }

    @Test
    fun `a root-level name has no parent`() {
        val name = EntryName.parse("x").throwIfError()
        assertNull(name.parent)
        assertEquals("x", name.leaf)
    }

    @Test
    fun `invalid names are rejected with a reason`() {
        for (raw in listOf("", "/a", "a/", "a//b", "a/../b", ".", "a/.hidden", "a\\b", "a\u0000b")) {
            when (val result = EntryName.parse(raw)) {
                is Outcome.Ok -> fail("expected '$raw' to be rejected, got ${result.value}")
                is Outcome.Err -> {
                    val error: InvalidEntryName = result.error
                    assertEquals(raw, error.raw)
                    assertTrue(error.reason.isNotBlank(), "reason for '$raw' must not be blank")
                }
            }
        }
    }

    @Test
    fun `spaces, punctuation and unicode are accepted`() {
        assertEquals("personal/my bank #2", EntryName.parse("personal/my bank #2").throwIfError().path)
        assertEquals("personal/ærøy.no", EntryName.parse("personal/ærøy.no").throwIfError().path)
        assertEquals("personal/example.com:8080", EntryName.parse("personal/example.com:8080").throwIfError().path)
    }

    @Test
    fun `sorting is case-insensitive with a case-sensitive tiebreak`() {
        val sorted = listOf("b", "A", "a").map { EntryName.parse(it).throwIfError() }.sorted().map { it.path }
        assertEquals(listOf("A", "a", "b"), sorted)
    }
}
