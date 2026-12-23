package no.rosbach.pass.git

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.GitIoFailure
import org.eclipse.jgit.errors.LargeObjectException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals

class GitFilesTest {
    @Test
    fun `an object that is too large to load is GitIoFailure`() {
        val result = git("test") { throw LargeObjectException.ExceedsLimit(1, 2) }

        assertEquals("test", assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(result).error).operation)
    }

    @Test
    fun `macOS takes names that differ in normalisation for the same, whatever it does with case`() {
        val [composed, decomposed] = "caf\u00e9.gpg" to "cafe\u0301.gpg"
        for (caseInsensitive in listOf(false, true)) {
            fun key(path: String) = nameKey(path, caseInsensitive, isMacOS = true)
            assertEquals(key(composed), key(decomposed), "$caseInsensitive")
            assertEquals(caseInsensitive, key("Example.com.gpg") == key("example.com.gpg"))
        }

        fun elsewhere(path: String) = nameKey(path, caseInsensitive = false, isMacOS = false)
        assertNotEquals(elsewhere(composed), elsewhere(decomposed))
    }
}
