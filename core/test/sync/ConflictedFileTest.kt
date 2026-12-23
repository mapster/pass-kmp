package no.rosbach.pass.core.sync

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class ConflictedFileTest {
    @Test
    fun `only the file of an entry has one`() {
        val version = ConflictVersion(deleted = false, changedAt = Instant.fromEpochSeconds(0))
        val expected = mapOf(
            "example.com.gpg" to "example.com",
            "personal/example.com.gpg" to "personal/example.com",
            ".gpg-id" to null,
            "personal/.gpg-id" to null,
            ".passkmp/sites/example.json" to null,
            ".gpg-identities/test.gpg" to null,
            "readme" to null,
            ".gpg" to null,
        )
        for ([path, entry] in expected) assertEquals(entry, ConflictedFile(path, version, version).entry?.path, path)
    }
}
