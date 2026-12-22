package no.rosbach.pass.crypto

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.core.errors.NoMatchingKey
import no.rosbach.pass.core.errors.PinBlocked
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.ok
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.crypto.card.CardTransport
import no.rosbach.pass.crypto.keys.TEST_KEY_BITS
import no.rosbach.pass.crypto.pin.CachingPinProvider
import no.rosbach.pass.crypto.pin.PinCachePolicy
import no.rosbach.pass.crypto.pin.PinProvider
import no.rosbach.pass.crypto.pin.PinPurpose
import no.rosbach.pass.crypto.pin.PinRequest
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CardSessionTest {
    private val events: MutableList<String> = Collections.synchronizedList(mutableListOf())
    private val card = SoftwareOpenPgpCard(testKey)
    private val connector = SimCardConnector(card)
    private val accepted = setOf(testKey.encryptionKeyId)

    /** Records when the card is opened and closed. */
    private val recordingConnector = CardConnector {
        events += "open"
        when (val opened = connector.open()) {
            is Outcome.Err -> opened
            is Outcome.Ok -> object : CardTransport by opened.value {
                override fun close() {
                    events += "close"
                    opened.value.close()
                }
            }.ok()
        }
    }

    private inner class RecordingPinProvider(private val pin: String?) : PinProvider {
        val requests = mutableListOf<PinRequest>()
        val handedOut = mutableListOf<CharArray>()
        var rejections = 0

        override suspend fun requestPin(request: PinRequest): CharArray? {
            events += "pin"
            requests += request
            // Gives a concurrent session the chance to interleave.
            delay(20)
            return pin?.toCharArray()?.also { handedOut += it }
        }

        override fun pinRejected() {
            rejections++
        }

        fun assertZeroed() {
            assertTrue(handedOut.isNotEmpty(), "no PIN was handed out")
            assertTrue(handedOut.all { pin -> pin.all { it == '\u0000' } }, "the PIN must be zeroed")
        }
    }

    private fun session(pins: PinProvider) = CardSession(recordingConnector, pins)

    private fun verifyCommands() = card.transmitted.count { it[1] == 0x20.toByte() }

    private suspend fun CardSession.run(accept: Set<Long> = accepted) =
        withUnlockedCard(accept, PinPurpose.DECRYPT) { _, info ->
            events += "block"
            info.serial.ok()
        }

    @Test
    fun `the PIN is requested before the card is opened`() = runBlocking {
        val pins = RecordingPinProvider("123456")

        assertEquals("0000ABCD".ok(), session(pins).run())

        assertEquals(listOf("pin", "open", "block", "close"), events)
        assertEquals(listOf(PinRequest(PinPurpose.DECRYPT, null)), pins.requests)
        pins.assertZeroed()
    }

    @Test
    fun `cancelling PIN entry never opens the card`() = runBlocking {
        assertEquals(PinEntryCancelled.err(), session(RecordingPinProvider(null)).run())

        assertEquals(listOf("pin"), events)
    }

    @Test
    fun `an empty PIN counts as cancelled`() = runBlocking {
        assertEquals(PinEntryCancelled.err(), session(RecordingPinProvider("")).run())

        assertEquals(listOf("pin"), events)
        assertTrue(card.transmitted.isEmpty())
    }

    @Test
    fun `without a card the PIN is still zeroed`() = runBlocking {
        connector.card = null
        val pins = RecordingPinProvider("123456")

        assertEquals(CardUnavailable(CardUnavailableReason.NO_CARD).err(), session(pins).run())

        pins.assertZeroed()
    }

    @Test
    fun `a card with another key is NoMatchingKey, without spending a PIN attempt`() = runBlocking {
        val pins = RecordingPinProvider("123456")

        assertEquals(
            NoMatchingKey(listOf("00000000000000AB"), testKey.encryptionKeyId.toHexString(HexFormat.UpperCase)).err(),
            session(pins).run(accept = setOf(0xABL)),
        )

        assertEquals(0, verifyCommands())
        assertTrue(card.closed)
        pins.assertZeroed()
    }

    @Test
    fun `any card is accepted for a hidden recipient or an empty set`() = runBlocking {
        val session = session(RecordingPinProvider("123456"))

        assertEquals("0000ABCD".ok(), session.run(accept = setOf(0xABL, 0L)))
        assertEquals("0000ABCD".ok(), session.run(accept = emptySet()))
    }

    @Test
    fun `a blocked PIN is reported without sending the PIN`() = runBlocking {
        card.userPinRetriesLeft = 0
        val pins = RecordingPinProvider("123456")

        assertEquals(PinBlocked.err(), session(pins).run())

        assertEquals(0, verifyCommands())
        assertTrue(card.closed)
        pins.assertZeroed()
    }

    @Test
    fun `a wrong PIN is rejected, zeroed and not cached`() = runBlocking {
        val pins = RecordingPinProvider("000000")
        val cache = CachingPinProvider(pins, PinCachePolicy.UntilCleared)
        val session = session(cache)

        assertEquals(WrongPin(2).err(), session.run())

        assertFalse(cache.isCached)
        assertEquals(1, pins.rejections)
        assertFalse("block" in events)
        assertTrue(card.closed)
        pins.assertZeroed()

        assertEquals(WrongPin(1).err(), session.run())
        assertEquals(listOf(null, 2), pins.requests.map { it.lastKnownRetriesLeft })
    }

    @Test
    fun `an accepted PIN resets the known retries, since the card resets its counter`() = runBlocking {
        card.userPinRetriesLeft = 1
        val pins = RecordingPinProvider("123456")
        val session = session(pins)

        assertEquals("0000ABCD".ok(), session.run())
        assertEquals("0000ABCD".ok(), session.run())

        assertEquals(listOf<Int?>(null, null), pins.requests.map { it.lastKnownRetriesLeft })
    }

    @Test
    fun `a cached PIN that the card rejects is dropped`() = runBlocking {
        val cache = CachingPinProvider(RecordingPinProvider("123456"), PinCachePolicy.UntilCleared)
        val session = session(cache)
        assertEquals("0000ABCD".ok(), session.run())
        connector.card = SoftwareOpenPgpCard(testKey, pin = "654321")

        assertEquals(WrongPin(2).err(), session.run())

        assertFalse(cache.isCached)
    }

    @Test
    fun `a correct PIN is cached`() = runBlocking {
        val pins = RecordingPinProvider("123456")
        val cache = CachingPinProvider(pins, PinCachePolicy.UntilCleared)
        val session = session(cache)

        assertEquals("0000ABCD".ok(), session.run())
        assertTrue(cache.isCached)
        assertEquals("0000ABCD".ok(), session.run())

        assertEquals(1, pins.requests.size)
        pins.assertZeroed()
    }

    @Test
    fun `removing the card inside the block is REMOVED, and the transport is closed`() = runBlocking {
        val pins = RecordingPinProvider("123456")

        val result = session(pins).withUnlockedCard(accepted, PinPurpose.DECRYPT) { openPgpCard, _ ->
            card.removed = true
            openPgpCard.decipher(ByteArray(129))
        }

        assertEquals(CardUnavailable(CardUnavailableReason.REMOVED).err(), result)
        assertTrue(card.closed)
        pins.assertZeroed()
    }

    @Test
    fun `an exception from the block still zeroes the PIN and closes the card`(): Unit = runBlocking {
        val pins = RecordingPinProvider("123456")

        assertFailsWith<CancellationException> {
            session(pins).withUnlockedCard<Unit>(accepted, PinPurpose.DECRYPT) { _, _ -> throw CancellationException() }
        }

        assertTrue(card.closed)
        pins.assertZeroed()
    }

    @Test
    fun `concurrent sessions don't interleave`() = runBlocking {
        val session = session(RecordingPinProvider("123456"))

        val results = List(2) { async(Dispatchers.Default) { session.run() } }.awaitAll()

        assertEquals(List(2) { "0000ABCD".ok() }, results)
        val oneSession = listOf("pin", "open", "block", "close")
        assertEquals(oneSession + oneSession, events)
    }

    private companion object {
        val testKey = TestKeys.rsa(bits = TEST_KEY_BITS)
    }
}
