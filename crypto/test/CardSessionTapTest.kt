package no.rosbach.pass.crypto

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.cardsim.ManualTap
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardFailure
import no.rosbach.pass.core.errors.CardIoError
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.core.errors.CardUnavailableReason.HELD_BY_OTHER_PROCESS
import no.rosbach.pass.core.errors.CardUnavailableReason.NOT_ANSWERING
import no.rosbach.pass.core.errors.CardUnavailableReason.NOT_OPENPGP
import no.rosbach.pass.core.errors.CardUnavailableReason.NO_CARD
import no.rosbach.pass.core.errors.CardUnavailableReason.NO_READER
import no.rosbach.pass.core.errors.CardUnavailableReason.NO_SERVICE
import no.rosbach.pass.core.errors.CardUnavailableReason.REMOVED
import no.rosbach.pass.core.errors.CardUnavailableReason.SHORT_COMMANDS_ONLY
import no.rosbach.pass.core.errors.CardUnavailableReason.TRYING_AGAIN
import no.rosbach.pass.core.errors.IntegrityCheckFailed
import no.rosbach.pass.core.errors.PinBlocked
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.map
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.crypto.card.CardTap
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.crypto.keys.TEST_KEY_BITS
import no.rosbach.pass.crypto.pin.CachingPinProvider
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinCachePolicy
import no.rosbach.pass.crypto.pin.PinProvider
import no.rosbach.pass.crypto.pin.PinPurpose
import no.rosbach.pass.crypto.pin.PinRequest
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** A session whose card is held to a phone, and taken away again. */
@Timeout(30)
class CardSessionTapTest {
    private val phone = ManualTap()
    private val card = SoftwareOpenPgpCard(testKey)
    private val events = CopyOnWriteArrayList<String>()

    /** What the user gives when asked for the PIN: each once, and the last for ever. */
    private val answers = ArrayDeque(listOf("123456"))
    private val requests = CopyOnWriteArrayList<PinRequest>()
    private val given = CopyOnWriteArrayList<Pin>()
    private val user = object : PinProvider {
        override suspend fun requestPin(request: PinRequest): Pin? {
            if (request.cachedOnly) return null
            events += "pin"
            requests += request
            val pin = if (answers.size > 1) answers.removeFirst() else answers.first()
            return Pin(pin.toCharArray()).also { given += it }
        }
    }
    private val cache = CachingPinProvider(user, PinCachePolicy.UntilCleared)

    private val trouble = MutableStateFlow<CardUnavailable?>(null)
    private val connector = object : CardConnector {
        override val tap = object : CardTap {
            override suspend fun await() {
                events += "await"
                phone.await()
            }

            override val trouble get() = this@CardSessionTapTest.trouble
        }

        override fun open() = run {
            events += "open"
            phone.open()
        }
    }
    private val session = CardSession(connector, cache)

    init {
        phone.beforeCommand = { if (it.isVerify()) events += "verify" }
    }

    private fun CoroutineScope.use(
        cachedOnly: Boolean = false,
        session: CardSession = this@CardSessionTapTest.session,
    ): Deferred<Outcome<Outcome<String, CardIoError>, CardFailure>> = async(start = CoroutineStart.UNDISPATCHED) {
        session.withUnlockedCard(setOf(testKey.encryptionKeyId), PinPurpose.DECRYPT, cachedOnly) { card, info ->
            events += "block"
            card.info().map { info.serial }
        }
    }

    private suspend fun until(condition: () -> Boolean) = withTimeout(10.seconds) { while (!condition()) delay(1) }

    private suspend fun untilWanted(reason: CardUnavailableReason? = null) =
        until { session.wanted.value == CardWanted(reason?.let(::CardUnavailable)) }

    /** Takes the card away the first time that a command [fits], before the card gets it or before its answer comes. */
    private fun removeAt(answered: Boolean = false, fits: (ByteArray) -> Boolean) {
        var isDone = false
        val remove = { apdu: ByteArray ->
            if (!isDone && fits(apdu)) {
                isDone = true
                phone.remove()
            }
        }
        val before = phone.beforeCommand
        if (answered) phone.afterCommand = remove else phone.beforeCommand = { before(it); remove(it) }
    }

    /** Taking it away in the block, which asks for the card's data once more. */
    private fun removeInBlock() = removeAt { "block" in events }

    private fun verifies(card: SoftwareOpenPgpCard = this.card) = card.transmitted.count { it.isVerify() }

    private fun assertPinsWiped() {
        assertTrue(given.isNotEmpty())
        assertTrue(given.all { pin -> pin.chars.all { it == '\u0000' } }, "the PIN must be zeroed")
    }

    @Test
    fun `the tap is asked for after the PIN and once`() = runBlocking {
        val use = use()
        untilWanted()
        assertEquals(listOf("pin", "await"), events)

        phone.hold(card)

        assertEquals("0000ABCD".ok().ok(), use.await())
        assertEquals(listOf("pin", "await", "open", "verify", "block"), events)
        assertNull(session.wanted.value)
        assertPinsWiped()
    }

    @Test
    fun `a card that is there already isn't asked for`() = runBlocking {
        phone.hold(card)
        val seen = CopyOnWriteArrayList<CardWanted?>()
        phone.beforeCommand = { seen += session.wanted.value }
        assertEquals("0000ABCD".ok().ok(), use().await())
        assertTrue(seen.all { it == null })
        assertEquals(1, phone.opens)
    }

    @Test
    fun `a card that is removed while it decrypts is waited for again, with the same PIN`() = runBlocking {
        val crypto = PassCrypto(PublicKeyring.of(testKey.publicRing), setOf(testKey.primaryFingerprint), session)
        val message = Plaintext("secret".encodeToByteArray())
            .use { crypto.encrypt(it, listOf(testKey.recipient)) }.throwIfError()
        for (answered in listOf(false, true)) {
            requests.clear()
            cache.clear()
            removeAt(answered) { it[1] == DECIPHER }
            phone.hold(card)
            val decrypted = async { PassDecryptor(session).decrypt(message) }
            untilWanted(REMOVED)

            phone.hold(card)

            decrypted.await().throwIfError().use { assertContentEquals("secret".encodeToByteArray(), it.bytes) }
            assertEquals(1, requests.size)
            assertPinsWiped()
        }
    }

    @Test
    fun `a card that is removed before the PIN was checked is waited for again, with the same PIN`() = runBlocking {
        removeAt { it.isVerify() }
        phone.hold(card)
        val use = use()
        untilWanted(REMOVED)
        assertEquals(0, verifies())

        phone.hold(card)

        assertEquals("0000ABCD".ok().ok(), use.await())
        assertEquals(1, requests.size)
        assertEquals(1, verifies())
    }

    @Test
    fun `a loss counts also when the block made something else of it`() = runBlocking {
        phone.hold(card)
        removeInBlock()
        val use = async {
            session.withUnlockedCard(emptySet(), PinPurpose.DECRYPT) { card, _ ->
                events += "block"
                card.info().map { "read" }.let { if (it is Outcome.Err) IntegrityCheckFailed.err() else it }
            }
        }
        untilWanted(REMOVED)
        phone.hold(card)
        assertEquals("read".ok().ok(), use.await())
        assertEquals(1, requests.size)
    }

    @Test
    fun `what the block got before a loss isn't thrown away`() = runBlocking {
        phone.hold(card)
        removeInBlock()
        val outcome = session.withUnlockedCard(emptySet(), PinPurpose.DECRYPT) { card, _ ->
            events += "block"
            val _ = card.info()
            "done".ok()
        }
        assertEquals("done".ok().ok(), outcome)
        assertEquals(1, events.count { it == "block" })
    }

    @Test
    fun `something that is no OpenPGP card is waited past`() = runBlocking {
        phone.holdSomethingElse()
        val use = use()
        untilWanted(NOT_OPENPGP)
        phone.hold(card)
        assertEquals("0000ABCD".ok().ok(), use.await())
        assertEquals(1, requests.size)
    }

    @Test
    fun `the last problem stays until a card was found, so that nothing flickers`() = runBlocking {
        val atOpen = CopyOnWriteArrayList<CardWanted?>()
        lateinit var current: CardSession
        val phoneConnector = connector
        val connector = object : CardConnector by phoneConnector {
            override fun open() = phoneConnector.open().also { atOpen += current.wanted.value }
        }
        val session = CardSession(connector, cache).also { current = it }
        phone.holdSomethingElse()
        val use = use(session = session)
        until { phone.opens == 3 }
        assertEquals(List(3) { CardWanted(CardUnavailable(NOT_OPENPGP)) }.drop(1), atOpen.take(3).drop(1))

        val atCommand = CopyOnWriteArrayList<CardWanted?>()
        phone.beforeCommand = { atCommand += session.wanted.value }
        phone.hold(card)
        assertEquals("0000ABCD".ok().ok(), use.await())
        assertEquals(CardWanted(CardUnavailable(NOT_OPENPGP)), atCommand.first(), "while it is selected")
        assertTrue(atCommand.drop(1).all { it == null }, "it works then")
        assertNull(session.wanted.value)
    }

    @Test
    fun `while the wrong thing stays there, it isn't tried without a pause`() = runBlocking {
        phone.holdSomethingElse()
        val use = use()
        untilWanted(NOT_OPENPGP)
        delay(500)
        assertTrue(phone.opens <= 5, "${phone.opens} times")
        use.cancelAndJoin()
    }

    @Test
    fun `every reason either waits for another tap or ends it`() = runBlocking {
        for (reason in CardUnavailableReason.entries) {
            var isFirst = true
            val connector = object : CardConnector {
                override val tap = phone
                override fun open() =
                    if (isFirst) CardUnavailable(reason).err().also { isFirst = false } else phone.open()
            }
            phone.hold(card)
            cache.clear()
            val outcome = use(session = CardSession(connector, cache)).await()
            val expected = when (reason) {
                REMOVED, NO_CARD, NOT_OPENPGP, NOT_ANSWERING, TRYING_AGAIN -> "0000ABCD".ok().ok()
                NO_SERVICE, NO_READER, HELD_BY_OTHER_PROCESS, SHORT_COMMANDS_ONLY -> CardUnavailable(reason).err()
            }
            assertEquals(expected, outcome, reason.name)
        }
    }

    @Test
    fun `what is wrong with a card that is there is told while it lasts, also when nothing was tried`() = runBlocking {
        trouble.value = CardUnavailable(NOT_ANSWERING)
        removeInBlock()
        val use = use()
        untilWanted(NOT_ANSWERING)
        trouble.value = null
        untilWanted()

        phone.hold(card)
        untilWanted(REMOVED)
        trouble.value = CardUnavailable(NOT_ANSWERING)
        untilWanted(NOT_ANSWERING)
        trouble.value = null
        untilWanted()
        phone.hold(card)
        val _ = use.await().throwIfError()
        assertNull(session.wanted.value)
        trouble.value = CardUnavailable(NOT_ANSWERING)
        delay(50)
        assertNull(session.wanted.value)
    }

    @Test
    fun `a card that was gone too soon is told about, also while another one is plugged in that doesn't answer`() =
        runBlocking {
            trouble.value = CardUnavailable(NOT_ANSWERING)
            val use = use()
            untilWanted(NOT_ANSWERING)
            removeInBlock()
            phone.hold(card)
            untilWanted(REMOVED)
            // It says so until something happens to the other one.
            delay(50)
            assertEquals(REMOVED, (session.wanted.value?.lastProblem as? CardUnavailable)?.reason)
            trouble.value = CardUnavailable(TRYING_AGAIN)
            untilWanted(TRYING_AGAIN)

            phone.hold(card)
            val _ = use.await().throwIfError()
        }

    // A wrong PIN.

    @Test
    fun `a wrong PIN is told at once`() = runBlocking {
        answers[0] = "654321"
        phone.hold(card)
        assertEquals(WrongPin(2).err(), use().await())
        assertEquals(1, phone.awaits)
        assertEquals(1, verifies())
        assertPinsWiped()
    }

    @Test
    fun `a wrong PIN is told also when the card goes before it says how many attempts are left`() = runBlocking {
        phone.hold(card)
        use().await().throwIfError()
        // Someone has changed the PIN since.
        val changed = SoftwareOpenPgpCard(testKey, pin = "999999")
        // The card has answered 6982, and is asked for its data next.
        var isVerified = false
        phone.afterCommand = { if (it.isVerify()) isVerified = true }
        removeAt { isVerified }
        phone.hold(changed)

        assertEquals(WrongPin(2).err(), use().await())

        assertEquals(2, phone.awaits)
        assertEquals(1, verifies(changed))
        assertEquals(2, session.lastKnownRetriesLeft)
        assertFalse(cache.isCached)
    }

    @Test
    fun `a wrong PIN whose answer was lost isn't sent again`() = runBlocking {
        answers[0] = "654321"
        removeAt(answered = true) { it.isVerify() }
        phone.hold(card)
        val use = use()
        untilWanted(REMOVED)
        assertEquals(2, card.userPinRetriesLeft)

        phone.hold(card)

        assertEquals(WrongPin(2).err(), use.await())
        assertEquals(1, verifies())
        assertEquals(2, session.lastKnownRetriesLeft)
    }

    @Test
    fun `a wrong PIN whose answer was lost, and that was the last attempt, has blocked it`() = runBlocking {
        answers[0] = "654321"
        card.userPinRetriesLeft = 1
        removeAt(answered = true) { it.isVerify() }
        phone.hold(card)
        val use = use()
        untilWanted(REMOVED)
        phone.hold(card)
        assertEquals(PinBlocked.err(), use.await())
        assertEquals(1, verifies())
    }

    @Test
    fun `a right PIN whose answer was lost is sent again`() = runBlocking {
        card.userPinRetriesLeft = 2
        removeAt(answered = true) { it.isVerify() }
        phone.hold(card)
        val use = use()
        untilWanted(REMOVED)
        phone.hold(card)
        assertEquals("0000ABCD".ok().ok(), use.await())
        assertEquals(1, requests.size)
    }

    @Test
    fun `a remembered PIN whose answer was lost isn't sent again by the next request either`() = runBlocking {
        phone.hold(card)
        use().await().throwIfError()
        // Someone has changed the PIN since.
        val changed = SoftwareOpenPgpCard(testKey, pin = "999999")
        answers[0] = "999999"
        phone.hold(changed)
        removeAt(answered = true) { it.isVerify() }
        assertEquals(PinEntryCancelled.err(), use(cachedOnly = true).await())
        assertEquals(2, changed.userPinRetriesLeft)
        assertNull(session.lastKnownRetriesLeft)

        phone.hold(changed)
        assertEquals(WrongPin(2).err(), use().await())
        assertEquals(1, verifies(changed))
        assertFalse(cache.isCached)

        // One that the user gives now is another matter.
        assertEquals("0000ABCD".ok().ok(), use().await())
    }

    @Test
    fun `another PIN is sent although the answer to the one before it was lost`() = runBlocking {
        answers.addFirst("654321")
        removeAt(answered = true) { it.isVerify() }
        phone.hold(card)
        val first = use()
        untilWanted(REMOVED)
        first.cancelAndJoin()

        phone.hold(card)
        assertEquals("0000ABCD".ok().ok(), use().await())
        assertEquals(listOf(null, null), requests.map { it.lastKnownRetriesLeft })
    }

    // Another card.

    @Test
    fun `a PIN that one card has got isn't sent to another one that comes after a loss`() = runBlocking {
        for (removeAtVerify in listOf(false, true)) {
            events.clear()
            requests.clear()
            cache.clear()
            answers.clear()
            answers += listOf("123456", "999999")
            val other = SoftwareOpenPgpCard(testKey, pin = "999999", serial = "0000BEEF")
            phone.afterCommand = {}
            if (removeAtVerify) removeAt(answered = true) { it.isVerify() } else removeInBlock()
            phone.hold(card)
            val use = use()
            untilWanted(REMOVED)

            phone.hold(other)

            assertEquals("0000BEEF".ok().ok(), use.await())
            assertEquals(2, requests.size, "it must ask again")
            assertEquals(1, verifies(other))
            assertEquals(3, other.userPinRetriesLeft)
        }
    }

    @Test
    fun `a remembered PIN isn't sent to another card that comes after a loss`() = runBlocking {
        phone.hold(card)
        use().await().throwIfError()
        answers[0] = "999999"
        removeAt { true }
        val other = SoftwareOpenPgpCard(testKey, pin = "999999", serial = "0000BEEF")
        val use = use()
        untilWanted(REMOVED)
        phone.hold(other)
        assertEquals("0000BEEF".ok().ok(), use.await())
        assertEquals(1, verifies(other))
    }

    // Giving up.

    @Test
    fun `cancelling while it waits for the tap wipes the PIN`() = runBlocking {
        val use = use()
        untilWanted()
        assertEquals("123456", given.single().chars.concatToString())
        use.cancelAndJoin()
        assertPinsWiped()
        assertNull(session.wanted.value)
        assertEquals(0, phone.opens)
    }

    @Test
    fun `stopping ends what waits now, and not what comes later`() = runBlocking {
        val use = use()
        untilWanted()
        session.stopWaiting()
        assertEquals(PinEntryCancelled.err(), use.await())
        assertPinsWiped()

        val next = use()
        untilWanted()
        phone.hold(card)
        assertEquals("0000ABCD".ok().ok(), next.await())
    }

    @Test
    fun `after stopping, a card that is lost isn't waited for again`() = runBlocking {
        phone.hold(card)
        removeAt { apdu -> ("block" in events).also { if (it) session.stopWaiting() } }
        assertEquals(PinEntryCancelled.err(), use().await())
        assertEquals(1, phone.awaits)
    }

    // Without the user.

    @Test
    fun `a request that is cachedOnly never waits for a tap, and ends as without a PIN`() = runBlocking {
        phone.hold(card)
        use().await().throwIfError()
        phone.remove()
        assertEquals(PinEntryCancelled.err(), use(cachedOnly = true).await())

        events.clear()
        phone.hold(card)
        removeInBlock()
        assertEquals(PinEntryCancelled.err(), use(cachedOnly = true).await())
        assertEquals(1, phone.awaits)
        assertTrue(cache.isCached)
    }

    @Test
    fun `withCard only waits for a tap when it is told to`() = runBlocking {
        assertEquals(CardUnavailable(NO_CARD).err(), session.withCard { _, info -> info.serial })
        assertEquals(0, phone.awaits)

        val read = async { session.withCard(awaitTap = true) { card, info -> card.info().map { info.serial } } }
        untilWanted()
        var commands = 0
        removeAt { ++commands == 3 }
        phone.hold(card)
        untilWanted(REMOVED)
        phone.hold(card)
        assertEquals("0000ABCD".ok().ok(), read.await())
        assertEquals(0, requests.size)

        phone.remove()
        val stopped = async { session.withCard(awaitTap = true) { _, info -> info.serial } }
        untilWanted()
        session.stopWaiting()
        assertEquals(PinEntryCancelled.err(), stopped.await())

        phone.hold(card)
        removeAt { true }
        val lost = async { session.withCard(awaitTap = true) { _, info -> info.serial } }
        untilWanted(REMOVED)
        session.stopWaiting()
        assertEquals(PinEntryCancelled.err(), lost.await())
        assertNull(session.wanted.value)
    }

    @Test
    fun `what comes after one that waits for a tap goes on when that is stopped`() = runBlocking {
        val use = use()
        untilWanted()
        val next = async(start = CoroutineStart.UNDISPATCHED) { session.withCard { _, _ -> } }
        assertFalse(next.isCompleted)
        session.stopWaiting()
        assertEquals(CardUnavailable(NO_CARD).err(), withTimeout(5.seconds) { next.await() })
        assertEquals(PinEntryCancelled.err(), use.await())
    }

    private companion object {
        const val DECIPHER: Byte = 0x2A
        val testKey = TestKeys.rsa(bits = TEST_KEY_BITS)

        /** Not one without a PIN, which only asks. */
        fun ByteArray.isVerify() = this[1] == 0x20.toByte() && size > 5
    }
}
