package no.rosbach.pass.cardsim

import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.card.OpenPgpCard
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SerialGuardTest {
    private class Refused : RuntimeException()

    private val card = SoftwareOpenPgpCard(testKey, serial = "0000ABCD")
    private val reader = SimCardConnector(card)
    private val guard = SerialGuard(reader, serial = "0000ABCD") { throw Refused() }

    @Test
    fun `the right card is opened and ready to use`() {
        guard.open().throwIfError().use { transport ->
            assertFalse(card.closed)
            assertEquals("0000ABCD", OpenPgpCard(transport).info().throwIfError().serial)
        }
    }

    @Test
    fun `another card is refused and released, also when it was swapped in later`() {
        guard.open().throwIfError().close()
        val other = SoftwareOpenPgpCard(testKey, serial = "00001234")
        reader.card = other

        assertFailsWith<Refused> { guard.open() }

        assertTrue(other.closed)
        val instructions = other.transmitted.map { it[1].toHexString() }
        assertEquals(setOf("a4", "ca"), instructions.toSet(), "only SELECT and GET DATA")
    }

    @Test
    fun `without a card the error is passed on`() {
        reader.card = null

        assertEquals(CardUnavailable(CardUnavailableReason.NO_CARD).err(), guard.open())
    }

    private companion object {
        val testKey = TestKeys.rsa()
    }
}
