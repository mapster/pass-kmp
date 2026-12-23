package no.rosbach.pass.core.crypto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.time.Instant

class KeyHealthTest {
    /** Exhaustive, no `else`: adding a [SubkeyState] without updating this breaks the build. */
    private fun describe(state: SubkeyState): String = when (state) {
        is SubkeyState.Valid -> "Valid"
        is SubkeyState.ExpiringSoon -> "ExpiringSoon"
        is SubkeyState.Expired -> "Expired"
        is SubkeyState.Revoked -> "Revoked"
        SubkeyState.Missing -> "Missing"
    }

    @Test
    fun `when over SubkeyState is exhaustive without else`() {
        val at = Instant.parse("2027-01-01T00:00:00Z")
        val states = listOf(
            SubkeyState.Valid("0123456789ABCDEF", null),
            SubkeyState.ExpiringSoon("0123456789ABCDEF", at, 10),
            SubkeyState.Expired("0123456789ABCDEF", at),
            SubkeyState.Revoked("0123456789ABCDEF"),
            SubkeyState.Missing,
        )
        assertEquals(
            listOf("Valid", "ExpiringSoon", "Expired", "Revoked", "Missing"),
            states.map(::describe),
        )
    }

    @Test
    fun `KeyHealth equality is structural`() {
        val at = Instant.parse("2027-01-01T00:00:00Z")
        fun health(encryptionKeyId: String) = KeyHealth(
            recipient = "test@example.invalid",
            primaryFingerprint = Fingerprint("0123456789ABCDEF0123456789ABCDEF01234567"),
            encryption = SubkeyState.Valid(encryptionKeyId, at),
            authentication = SubkeyState.Missing,
        )
        assertEquals(health("0123456789ABCDEF"), health("0123456789ABCDEF"))
        assertEquals(health("0123456789ABCDEF").hashCode(), health("0123456789ABCDEF").hashCode())
        assertNotEquals(health("0123456789ABCDEF"), health("FEDCBA9876543210"))
    }
}
