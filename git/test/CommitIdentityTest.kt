package no.rosbach.pass.git

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CommitIdentityTest {
    private val alice = CommitIdentity("Alice Example", "alice@example.invalid")

    @Test
    fun `a user ID with a name and an email parses`() {
        assertEquals(alice, CommitIdentity.fromUserId("Alice Example <alice@example.invalid>"))
        assertEquals(
            alice.copy(name = "Alice Example (test)"),
            CommitIdentity.fromUserId(" Alice Example (test)  <alice@example.invalid> "),
        )
    }

    @Test
    fun `without an email there is no identity`() {
        val userIds = listOf("", "Alice Example", "Alice Example <>", "Alice <alice>", "Alice <a@b", "Alice <a\n@b>")
        for (userId in userIds) {
            assertNull(CommitIdentity.fromUserId(userId), userId)
        }
    }

    @Test
    fun `an email alone is also the name`() {
        val expected = CommitIdentity("alice@example.invalid", "alice@example.invalid")

        assertEquals(expected, CommitIdentity.fromUserId("alice@example.invalid"))
        assertEquals(expected, CommitIdentity.fromUserId("<alice@example.invalid>"))
    }

    @Test
    fun `characters that would break a commit are dropped from the name`() {
        assertEquals(alice, CommitIdentity.fromUserId("Alice\r\n Exa<mp>le\u0000 <alice@example.invalid>"))
    }
}
