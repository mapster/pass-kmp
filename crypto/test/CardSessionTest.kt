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
import no.rosbach.pass.core.errors.CardFailure
import no.rosbach.pass.core.errors.CardStatusError
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.core.errors.NoMatchingKey
import no.rosbach.pass.core.errors.PinBlocked
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.PinKdfUnsupported
import no.rosbach.pass.core.errors.PinTooLong
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.map
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.crypto.card.CardTransport
import no.rosbach.pass.crypto.card.ResponseApdu
import no.rosbach.pass.crypto.keys.TEST_KEY_BITS
import no.rosbach.pass.crypto.pin.CachingPinProvider
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinCachePolicy
import no.rosbach.pass.crypto.pin.PinProvider
import no.rosbach.pass.crypto.pin.PinPurpose
import no.rosbach.pass.crypto.pin.PinRequest
import java.util.Collections
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.test.fail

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

    private inner class RecordingPinProvider(var pin: String?) : PinProvider {
        val requests = mutableListOf<PinRequest>()
        val handedOut = mutableListOf<Pin>()
        var rejections = 0

        override suspend fun requestPin(request: PinRequest): Pin? {
            events += "pin"
            requests += request
            // Gives a concurrent session the chance to interleave.
            delay(20)
            return pin?.let { Pin(it.toCharArray()) }?.also { handedOut += it }
        }

        override fun pinRejected() {
            rejections++
        }

        fun assertZeroed() {
            assertTrue(handedOut.isNotEmpty(), "no PIN was handed out")
            assertTrue(handedOut.all { pin -> pin.chars.all { it == '\u0000' } }, "the PIN must be zeroed")
        }
    }

    private fun session(pins: PinProvider) = CardSession(recordingConnector, pins)

    private fun verifyCommands() = card.transmitted.count { it[1] == 0x20.toByte() }

    private suspend fun CardSession.run(accept: Set<Long> = accepted) =
        withUnlockedCard(accept, PinPurpose.DECRYPT) { _, info ->
            events += "block"
            info.serial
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
    fun `AUTHENTICATE matches the authentication key, not the decryption key`() = runBlocking {
        val pins = RecordingPinProvider("123456")
        val session = session(pins)
        val authenticate: suspend (Long) -> Outcome<String, CardFailure> = { keyId ->
            session.withUnlockedCard(setOf(keyId), PinPurpose.AUTHENTICATE) { _, info -> info.serial }
        }

        val encryptionHexId = testKey.encryptionKeyId.toHexString(HexFormat.UpperCase)
        val authenticationHexId = authenticationKeyId.toHexString(HexFormat.UpperCase)
        assertEquals(
            NoMatchingKey(listOf(encryptionHexId), authenticationHexId).err(),
            authenticate(testKey.encryptionKeyId),
        )
        assertEquals(0, verifyCommands())
        assertTrue(card.closed)

        assertEquals("0000ABCD".ok(), authenticate(authenticationKeyId))
        assertEquals(List(2) { PinPurpose.AUTHENTICATE }, pins.requests.map { it.purpose })
        pins.assertZeroed()
    }

    @Test
    fun `DECRYPT does not match the authentication key`() = runBlocking {
        val result = session(RecordingPinProvider("123456")).run(accept = setOf(authenticationKeyId))

        assertIs<NoMatchingKey>(assertIs<Outcome.Err<*>>(result).error)
        assertEquals(0, verifyCommands())
    }

    @Test
    fun `the PIN unlocks the authentication key`() = runBlocking {
        val signature = session(RecordingPinProvider("123456"))
            .withUnlockedCard(setOf(authenticationKeyId), PinPurpose.AUTHENTICATE) { openPgpCard, _ ->
                openPgpCard.internalAuthenticate(ByteArray(51) { 1 })
            }.throwIfError().throwIfError()

        assertEquals(TEST_KEY_BITS / 8, signature.size)
    }

    @Test
    fun `a wrong PIN while authenticating drops the cached PIN`() = runBlocking {
        val cache = CachingPinProvider(RecordingPinProvider("123456"), PinCachePolicy.UntilCleared)
        val session = session(cache)
        assertEquals("0000ABCD".ok(), session.run())
        assertTrue(cache.isCached)
        connector.card = SoftwareOpenPgpCard(testKey, pin = "654321")

        val result = session.withUnlockedCard(setOf(authenticationKeyId), PinPurpose.AUTHENTICATE) { _, _ ->
            fail("The block must not run")
        }

        assertEquals(WrongPin(2).err(), result)
        assertFalse(cache.isCached)
    }

    @Test
    fun `withCard asks for no PIN and closes the card`() = runBlocking {
        val key = session(RecordingPinProvider("123456")).withCard { openPgpCard, info ->
            events += "block"
            assertEquals("0000ABCD", info.serial)
            openPgpCard.readAuthenticationKey()
        }.throwIfError().throwIfError()

        assertEquals(TEST_KEY_BITS, key.modulus.bitLength())
        assertEquals(listOf("open", "block", "close"), events)
        assertEquals(0, verifyCommands())
    }

    @Test
    fun `withCard reports a missing card, and closes the card when the block throws`(): Unit = runBlocking {
        val session = session(RecordingPinProvider("123456"))

        assertFailsWith<CancellationException> { session.withCard<Unit> { _, _ -> throw CancellationException() } }
        assertTrue(card.closed)

        connector.card = null
        assertEquals(CardUnavailable(CardUnavailableReason.NO_CARD).err(), session.withCard { _, info -> info.serial })
    }

    @Test
    fun `withCard waits for a session that is using the card`() = runBlocking {
        val session = session(RecordingPinProvider("123456"))

        val unlocked = async(Dispatchers.Default) { session.run() }
        while ("pin" !in events) delay(1)
        session.withCard { _, _ -> events += "read" }.throwIfError()

        assertEquals("0000ABCD".ok(), unlocked.await())
        assertEquals(listOf("pin", "open", "block", "close", "open", "read", "close"), events)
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

    /** Both ways a card can answer a wrong PIN: `6982` (YubiKey) and `63Cx`. */
    private fun cardsWithPin(pin: String) = listOf(false, true).map { reportsRetries ->
        SoftwareOpenPgpCard(testKey, pin = pin, wrongPinReportsRetries = reportsRetries)
    }

    @Test
    fun `a stale cached PIN is sent once, then the user is asked again`() = runBlocking {
        for (changed in cardsWithPin("654321")) {
            connector.card = card
            var pin = "123456"
            val requests = mutableListOf<PinRequest>()
            val user = object : PinProvider {
                override suspend fun requestPin(request: PinRequest): Pin {
                    requests += request
                    return Pin(pin.toCharArray())
                }
            }
            val cache = CachingPinProvider(user, PinCachePolicy.UntilCleared)
            val session = session(cache)
            assertEquals("0000ABCD".ok(), session.run())
            connector.card = changed
            pin = "654321"

            assertEquals(WrongPin(2).err(), session.run())
            assertFalse(cache.isCached)
            assertEquals(1, requests.size, "the first rejection must come from the cached PIN")

            assertEquals("0000ABCD".ok(), session.run())
            assertEquals(listOf(null, 2), requests.map { it.lastKnownRetriesLeft })
            assertEquals(3, changed.userPinRetriesLeft)
        }
    }

    @Test
    fun `wrong PINs count down to blocked in both status forms`() = runBlocking {
        for (sim in cardsWithPin("123456")) {
            connector.card = sim
            val pins = RecordingPinProvider("000000")
            val session = session(pins)

            val results = List(4) { session.run() }

            assertEquals(listOf(WrongPin(2).err(), WrongPin(1).err(), WrongPin(0).err(), PinBlocked.err()), results)
            assertEquals(listOf(null, 2, 1, 0), pins.requests.map { it.lastKnownRetriesLeft })
            assertEquals(4, pins.rejections)
        }
    }

    /** Opens the simulator, but answers VERIFY with [sw]. */
    private fun connectorAnsweringVerify(sw: Int) = CardConnector {
        connector.open().map { opened ->
            object : CardTransport by opened {
                override fun transmit(apdu: ByteArray) =
                    if (apdu[1] == 0x20.toByte()) ResponseApdu(ByteArray(0), sw).ok() else opened.transmit(apdu)
            }
        }
    }

    @Test
    fun `any status error from VERIFY drops the cached PIN`() = runBlocking {
        val expected = mapOf(
            0x6983 to PinBlocked,
            0x6A80 to CardStatusError(0x6A80),
            0x6F00 to CardStatusError(0x6F00),
        )
        for ([sw, error] in expected) {
            val cache = CachingPinProvider(RecordingPinProvider("123456"), PinCachePolicy.UntilCleared)
            assertEquals("0000ABCD".ok(), session(cache).run())
            assertTrue(cache.isCached)

            assertEquals(error.err(), CardSession(connectorAnsweringVerify(sw), cache).run())

            assertFalse(cache.isCached, sw.toHexString())
        }
    }

    @Test
    fun `losing the card during VERIFY keeps the cached PIN`() = runBlocking {
        val cache = CachingPinProvider(RecordingPinProvider("123456"), PinCachePolicy.UntilCleared)
        assertEquals("0000ABCD".ok(), session(cache).run())
        val removed = CardUnavailable(CardUnavailableReason.REMOVED).err()
        val losesCard = CardConnector {
            connector.open().map { opened ->
                object : CardTransport by opened {
                    override fun transmit(apdu: ByteArray) =
                        if (apdu[1] == 0x20.toByte()) removed else opened.transmit(apdu)
                }
            }
        }

        assertEquals(removed, CardSession(losesCard, cache).run())

        assertTrue(cache.isCached)
    }

    @Test
    fun `a card that is already blocked drops the cached PIN without sending it`() = runBlocking {
        val cache = CachingPinProvider(RecordingPinProvider("123456"), PinCachePolicy.UntilCleared)
        val session = session(cache)
        assertEquals("0000ABCD".ok(), session.run())
        val sent = verifyCommands()
        card.userPinRetriesLeft = 0

        assertEquals(PinBlocked.err(), session.run())

        assertFalse(cache.isCached)
        assertEquals(sent, verifyCommands())
    }

    @Test
    fun `a PIN over 255 UTF-8 bytes is PinTooLong without opening the card`() = runBlocking {
        for (pin in listOf("1".repeat(256), "æ".repeat(128))) {
            events.clear()
            val pins = RecordingPinProvider(pin)

            assertEquals(PinTooLong.err(), session(pins).run())

            assertEquals(listOf("pin"), events)
            pins.assertZeroed()
        }
    }

    @Test
    fun `a PIN of exactly 255 UTF-8 bytes is sent`() = runBlocking {
        val pin = "æ".repeat(127) + "1"
        connector.card = SoftwareOpenPgpCard(testKey, pin = pin)

        assertEquals("0000ABCD".ok(), session(RecordingPinProvider(pin)).run())
    }

    @Test
    fun `a card with KDF-hashed PINs is refused before any PIN is sent`() = runBlocking {
        val sim = SoftwareOpenPgpCard(testKey, kdfDo = "8101038201088304001000008408".hexToByteArray() + ByteArray(8))
        connector.card = sim
        val pins = RecordingPinProvider("123456")

        assertEquals(PinKdfUnsupported.err(), session(pins).run())

        assertEquals(0, sim.transmitted.count { it[1] == 0x20.toByte() })
        assertEquals(3, sim.userPinRetriesLeft)
        assertTrue(sim.closed)
        pins.assertZeroed()
    }

    @Test
    fun `a card that doesn't support reading the KDF still gets the PIN`() = runBlocking {
        for (sw in listOf(0x6D00, 0x6B00)) {
            val sent = verifyCommands()
            val rejectsKdfRead = CardConnector {
                connector.open().map { opened ->
                    object : CardTransport by opened {
                        override fun transmit(apdu: ByteArray): Outcome<ResponseApdu, CardUnavailable> {
                            val readsKdf = apdu[1] == 0xCA.toByte() && apdu[3] == 0xF9.toByte()
                            return if (readsKdf) ResponseApdu(ByteArray(0), sw).ok() else opened.transmit(apdu)
                        }
                    }
                }
            }

            assertEquals("0000ABCD".ok(), CardSession(rejectsKdfRead, RecordingPinProvider("123456")).run())

            assertEquals(sent + 1, verifyCommands())
        }
    }

    @Test
    fun `a card whose KDF is off or absent is used as before`() = runBlocking {
        for (kdfDo in listOf(null, byteArrayOf(0x81.toByte(), 0x01, 0x00))) {
            connector.card = SoftwareOpenPgpCard(testKey, kdfDo = kdfDo)

            assertEquals("0000ABCD".ok(), session(RecordingPinProvider("123456")).run())
        }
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
    fun `cachedOnly uses a cached PIN, and is cancelled without one`() = runBlocking {
        val pins = RecordingPinProvider("123456")
        val cache = CachingPinProvider(pins, PinCachePolicy.UntilCleared)
        val session = session(cache)
        suspend fun runCachedOnly() =
            session.withUnlockedCard(accepted, PinPurpose.DECRYPT, cachedOnly = true) { _, info -> info.serial }

        assertEquals(PinEntryCancelled.err(), runCachedOnly())
        assertTrue(events.isEmpty())

        assertEquals("0000ABCD".ok(), session.run())
        assertEquals("0000ABCD".ok(), runCachedOnly())

        cache.clear()
        assertEquals(PinEntryCancelled.err(), runCachedOnly())
        assertEquals(1, pins.requests.size)
    }

    private val otherCard = SoftwareOpenPgpCard(testKey, pin = "654321", serial = "0000BEEF")

    private fun SoftwareOpenPgpCard.gotPin() = transmitted.any { it[1] == 0x20.toByte() }

    @Test
    fun `a remembered PIN isn't sent to another card`() = runBlocking {
        val pins = RecordingPinProvider("123456")
        val session = session(CachingPinProvider(pins, PinCachePolicy.UntilCleared))
        assertEquals("0000ABCD".ok(), session.run())
        events.clear()
        connector.card = otherCard
        // The user won't give another one.
        pins.pin = null

        assertEquals(PinEntryCancelled.err(), session.run())

        assertFalse(otherCard.gotPin())
        assertEquals(3, otherCard.userPinRetriesLeft)
        assertEquals(listOf("open", "close", "pin"), events, "the prompt must not hold the card")
        assertEquals(2, pins.requests.size)
        assertEquals(3, pins.requests.last().lastKnownRetriesLeft, "the retries are those of the new card")
        assertEquals(0, pins.rejections)
    }

    @Test
    fun `a remembered PIN isn't sent to another card, and in the background it ends without asking`() = runBlocking {
        val pins = RecordingPinProvider("123456")
        val cache = CachingPinProvider(pins, PinCachePolicy.UntilCleared)
        val session = session(cache)
        assertEquals("0000ABCD".ok(), session.run())
        connector.card = otherCard

        val result = session.withUnlockedCard(accepted, PinPurpose.DECRYPT, cachedOnly = true) { _, _ ->
            fail("The block must not run")
        }

        assertEquals(PinEntryCancelled.err(), result)
        assertFalse(otherCard.gotPin())
        assertTrue(otherCard.closed)
        assertFalse(cache.isCached)
        assertEquals(1, pins.requests.size)
    }

    @Test
    fun `the PIN that the user then gives is remembered for the new card`() = runBlocking {
        val pins = RecordingPinProvider("123456")
        val session = session(CachingPinProvider(pins, PinCachePolicy.UntilCleared))
        assertEquals("0000ABCD".ok(), session.run())
        events.clear()
        connector.card = otherCard
        pins.pin = "654321"

        assertEquals("0000BEEF".ok(), session.run())
        assertEquals(listOf("open", "close", "pin", "open", "block", "close"), events)
        assertEquals("0000BEEF".ok(), session.run())

        assertEquals(2, pins.requests.size)
        assertEquals(3, otherCard.userPinRetriesLeft)
        pins.assertZeroed()
    }

    @Test
    fun `back at the first card, it is asked for again`() = runBlocking {
        val pins = RecordingPinProvider("123456")
        val session = session(CachingPinProvider(pins, PinCachePolicy.UntilCleared))
        assertEquals("0000ABCD".ok(), session.run())
        connector.card = otherCard
        pins.pin = "654321"
        assertEquals("0000BEEF".ok(), session.run())
        val sent = verifyCommands()
        connector.card = card
        pins.pin = "123456"

        assertEquals("0000ABCD".ok(), session.run())

        assertEquals(3, pins.requests.size)
        assertEquals(sent + 1, verifyCommands())
        assertEquals(3, card.userPinRetriesLeft)
    }

    @Test
    fun `a PIN that was just typed goes to the card that is there`() = runBlocking {
        val pins = RecordingPinProvider("123456")
        val cache = CachingPinProvider(pins, PinCachePolicy.UntilCleared)
        val session = session(cache)
        assertEquals("0000ABCD".ok(), session.run())
        cache.clear()
        connector.card = otherCard
        pins.pin = "654321"

        assertEquals("0000BEEF".ok(), session.run())

        assertEquals(2, pins.requests.size, "asked once for each card")
    }

    @Test
    fun `a card that has none of the keys leaves the remembered PIN alone`() = runBlocking {
        val cache = CachingPinProvider(RecordingPinProvider("123456"), PinCachePolicy.UntilCleared)
        val session = session(cache)
        assertEquals("0000ABCD".ok(), session.run())
        connector.card = otherCard

        assertIs<NoMatchingKey>(assertIs<Outcome.Err<*>>(session.run(accept = setOf(0xABL))).error)

        assertFalse(otherCard.gotPin())
        assertTrue(cache.isCached)
    }

    @Test
    fun `the PIN is asked for at most once more`() = runBlocking {
        val asked = RecordingPinProvider("123456")
        val refusing = object : PinProvider by asked {
            override fun mayUseFor(serial: String) = false
        }

        assertEquals(PinEntryCancelled.err(), session(refusing).run())

        assertEquals(listOf("pin", "open", "close", "pin", "open", "close"), events)
        assertFalse(card.gotPin())
        asked.assertZeroed()
    }

    @Test
    fun `removing the card inside the block is REMOVED, and the transport is closed`() = runBlocking {
        val pins = RecordingPinProvider("123456")

        val result = session(pins).withUnlockedCard(accepted, PinPurpose.DECRYPT) { openPgpCard, _ ->
            card.removed = true
            openPgpCard.decipher(ByteArray(129))
        }

        // The block's own outcome is its result, not the session's.
        assertEquals(CardUnavailable(CardUnavailableReason.REMOVED).err().ok(), result)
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

        /** The ring holds the primary key, the encryption subkey and the authentication subkey, in that order. */
        val authenticationKeyId: Long = testKey.publicRing.publicKeys.asSequence().last().keyID
    }
}
