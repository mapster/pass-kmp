package no.rosbach.pass.core

import no.rosbach.pass.core.errors.InvalidEntryName
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull

class NameRulesTest {
    private fun name(path: String) = EntryName.parse(path).throwIfError()

    private fun input(text: String, vararg existing: String) =
        EntryName.fromInput(text, existing.map(::name)).throwIfError().path

    @Test
    fun `spaces around each part are left out`() {
        assertEquals("personal/example.com", input(" personal / example.com "))
        assertEquals("personal/my bank", input("personal/\u00A0my bank\u00A0"))
    }

    @Test
    fun `a new name is NFC`() = assertEquals("$NFC/$NFC", input("$NFD/$NFD"))

    @Test
    fun `a folder keeps the form that it is stored in, but a new name in it doesn't get it`() {
        assertEquals("$NFD/$NFC", input("$NFC/$NFC", "$NFD/other"))
        assertEquals("$NFD/$NFC", input("$NFD/$NFD", "$NFD/other"))
        assertEquals("a/$NFD/x", input("a/$NFC/x", "a/$NFD/deep/other"))
        // That folder is in another one, and an entry isn't a folder.
        assertEquals("b/$NFC/x", input("b/$NFC/x", "a/$NFD/other"))
        assertEquals("$NFC/x", input("$NFC/x", NFD))
    }

    @Test
    fun `of two forms of a folder, the one that is NFC is taken`() {
        assertEquals("$NFC/x", input("$NFD/x", "$NFD/other", "$NFC/other"))
        assertEquals("$NFC/x", input("$NFD/x", "$NFC/other", "$NFD/other"))
    }

    @Test
    fun `the case is left as it was typed`() = assertEquals("Personal/x", input("Personal/x", "personal/other"))

    @Test
    fun `what can't be a name is InvalidEntryName`() {
        val invalid = listOf(
            "", " ", "a//b", "a/ /b", "/a", "a/", ".git", " .git", "a/ .hidden", "a\nb", "a\n", "a\u2028", "a\tb",
            "a\\b",
        )
        for (text in invalid) {
            val error = assertIs<Outcome.Err<*>>(EntryName.fromInput(text, emptyList()), "'$text'").error
            assertIs<InvalidEntryName>(error)
        }
    }

    @Test
    fun `names that Windows can't have have a problem`() {
        val names = listOf(
            "a:b", "a<b", "a>b", "a\"b", "a|b", "a?", "a*", "x/a:b/c", "con", "CON", "x/Nul", "aux.txt/x", "com1",
            "LPT9.x", "prn .x", "conin$", "a.", "a ", "a./x", "a /x",
        )
        for (name in names) assertNotNull(name(name).portabilityProblem(), "'$name'")
    }

    @Test
    fun `the problem says what it is about`() {
        assertEquals("Windows doesn't allow ':' in a name", name("a:b").portabilityProblem())
        assertEquals("Windows keeps the name aux for itself", name("aux.txt/x").portabilityProblem())
        assertEquals("Windows doesn't allow a dot or a space at the end of a name", name("a.").portabilityProblem())
    }

    @Test
    fun `other names have none`() {
        val names = listOf("mail.example/alice", NFC, NFD, "a b", "console", "com", "com10", "x.con", "a.b/c@d")
        for (name in names) assertNull(name(name).portabilityProblem(), "'$name'")
    }

    private companion object {
        const val NFC = "\u00E5"
        const val NFD = "a\u030A"
    }
}
