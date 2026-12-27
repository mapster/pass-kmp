package no.rosbach.pass.app.copy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.app.SettingsFile
import no.rosbach.pass.app.UsageFile
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.store.StoreSession
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.core.errors.CardUnavailableReason.NO_CARD
import no.rosbach.pass.core.errors.CardUnavailableReason.NO_SERVICE
import no.rosbach.pass.core.errors.CardUnavailableReason.SHORT_COMMANDS_ONLY
import no.rosbach.pass.core.errors.ClipboardBusy
import no.rosbach.pass.core.errors.CopyError
import no.rosbach.pass.core.errors.EntryNotFound
import no.rosbach.pass.core.errors.FieldMissing
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.map
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.PassCrypto
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.crypto.card.CardTransport
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.git.ssh.KnownHosts
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** The copier runs in virtual time, and the card on `Dispatchers.IO`, as in `CardAccessTest`. */
@OptIn(ExperimentalCoroutinesApi::class)
@Timeout(30)
class EntryCopierTest {
    @TempDir
    lateinit var directory: Path

    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(StandardTestDispatcher(scheduler))
    private var clockOffset = 0.minutes
    private val clock = object : Clock {
        override fun now(): Instant =
            Instant.fromEpochSeconds(1_800_000_000) + scheduler.currentTime.milliseconds + clockOffset
    }
    private val simulator = SoftwareOpenPgpCard(testKey)
    private val sim = SimCardConnector(simulator)

    /** Why the card can't be opened, or null when it can. */
    @Volatile
    private var missing: CardUnavailableReason? = null

    @Volatile
    private var opened = 0

    /** Called before the card gets a command. */
    @Volatile
    private var onCommand: (ByteArray) -> Unit = {}
    private val system = FakeClipboard()

    private lateinit var card: CardAccess
    private lateinit var usage: UsageFile
    private lateinit var copier: EntryCopier

    @BeforeTest
    fun start() = runBlocking {
        val paths = AppPaths(directory)
        val settings = SettingsFile.open(paths).throwIfError()
        val connector = CardConnector {
            opened++
            missing?.let { return@CardConnector CardUnavailable(it).err() }
            sim.open().map { transport ->
                object : CardTransport by transport {
                    override fun transmit(apdu: ByteArray) = run {
                        onCommand(apdu)
                        transport.transmit(apdu)
                    }
                }
            }
        }
        card = CardAccess(connector, settings.current, scope, clock)
        val crypto = PassCrypto(PublicKeyring.of(testKey.publicRing), setOf(testKey.primaryFingerprint), card.session)
        paths.store.resolve("personal").createDirectories()
        paths.store.resolve(".gpg-id").writeText(testKey.recipient + "\n")
        for ([name, text] in listOf(FULL to "secret\nlogin: me\nurl: example.com\n", BARE to "secret\nlogin:\n")) {
            val ciphertext = Plaintext(text.encodeToByteArray())
                .use { crypto.encrypt(it, listOf(testKey.recipient)) }.throwIfError()
            paths.store.resolve("$name.gpg").writeBytes(ciphertext.bytes)
        }
        val store = StoreSession.open(paths, settings, card, KnownHosts(paths.knownHosts), clock).throwIfError()
        usage = UsageFile(paths, clock)
        val clipboard = SecretClipboard(system, settings.current, scope, clock)
        copier = EntryCopier(store, card, clipboard, usage, scope)
    }

    /** Waits for what goes on, which may still write a file, before the directory is deleted. */
    @AfterTest
    fun stop() = runBlocking {
        scope.cancel()
        waitUntil { scope.coroutineContext.job.isCompleted }
    }

    private fun copy(name: String = FULL, field: EntryField = EntryField.PASSWORD): Deferred<Outcome<Unit, CopyError>> =
        scope.async { copier.copy(EntryName.parse(name).throwIfError(), field).map { } }

    /** Runs what is due, without moving the time, until [condition] holds. */
    private suspend fun waitUntil(condition: () -> Boolean) = withTimeout(10.seconds) {
        scheduler.runCurrent()
        while (!condition()) {
            delay(1)
            scheduler.runCurrent()
        }
    }

    private suspend fun <T> Deferred<T>.result(): T {
        waitUntil { isCompleted }
        return await()
    }

    private suspend fun enterPin(pin: String = "123456") {
        waitUntil { card.prompt.value != null }
        assertNotNull(card.prompt.value).submit(Pin(pin.toCharArray()))
    }

    /** Copies once, so that the PIN is cached, and forgets about it. */
    private suspend fun unlock() {
        val first = copy()
        enterPin()
        assertEquals(Unit.ok(), first.result())
        // That is recorded in the background.
        waitUntil { score() > 0 }
        assertTrue(card.pinCached.value)
        system.clearOwn().throwIfError()
        system.given.clear()
        opened = 0
    }

    private fun score(name: String = FULL) = usage.score(EntryName.parse(name).throwIfError())

    @Test
    fun `without a card it says so before asking for the PIN, and goes on when the card is connected`() = runBlocking {
        missing = NO_CARD
        val copy = copy()
        waitUntil { copier.waitingFor.value != null }
        assertEquals(CardUnavailable(NO_CARD), copier.waitingFor.value)
        assertEquals(1, opened)
        assertNull(card.prompt.value)

        scheduler.advanceTimeBy(699.milliseconds)
        scheduler.runCurrent()
        assertEquals(1, opened)
        scheduler.advanceTimeBy(1.milliseconds)
        waitUntil { opened == 2 }
        assertNull(card.prompt.value)

        // It is looking, or waits to look again.
        missing = null
        waitUntil {
            scheduler.advanceTimeBy(1.milliseconds)
            card.prompt.value != null
        }
        assertNull(copier.waitingFor.value)
        enterPin()

        assertEquals(Unit.ok(), copy.result())
        assertEquals("secret", system.text)
        assertEquals(true, system.secret)
    }

    @Test
    fun `a copy that has begun copies nothing after they are stopped, and a new one does`() = runBlocking {
        unlock()
        val [reached, goOn] = CountDownLatch(1) to CountDownLatch(1)
        onCommand = {
            reached.countDown()
            goOn.await()
        }
        val copy = copy()
        waitUntil { reached.count == 0L }

        copier.stopCopies()
        goOn.countDown()

        assertEquals(PinEntryCancelled.err(), copy.result())
        assertNull(system.text)
        assertEquals(Unit.ok(), copy().result())
        assertEquals("secret", system.text)
    }

    @Test
    fun `with a cached PIN it doesn't look for the card first`() = runBlocking {
        unlock()

        assertEquals(Unit.ok(), copy().result())

        assertEquals(1, opened)
        assertEquals("secret", system.text)
    }

    @Test
    fun `with a cached PIN and no card it waits, and doesn't ask for the PIN`() = runBlocking {
        unlock()
        missing = NO_CARD
        val copy = copy()
        waitUntil { copier.waitingFor.value != null }
        assertNull(system.text)

        missing = null
        scheduler.advanceTimeBy(700.milliseconds)

        assertEquals(Unit.ok(), copy.result())
        assertNull(card.prompt.value)
        assertEquals("secret", system.text)
    }

    @Test
    fun `after changing cards, a copy asks for the PIN and goes on`() = runBlocking {
        unlock()
        val other = SoftwareOpenPgpCard(testKey, pin = "654321", serial = "0000BEEF")
        sim.card = other

        val copy = copy()
        waitUntil { card.prompt.value != null || copy.isCompleted }
        assertNotNull(card.prompt.value, "it must ask")
        assertFalse(card.pinCached.value)
        assertNull(card.busySince.value)
        assertTrue(other.transmitted.none { it[1] == VERIFY })
        enterPin("654321")

        assertEquals(Unit.ok(), copy.result())
        assertEquals("secret", system.text)
        assertTrue(card.pinCached.value)
        assertEquals(3, other.userPinRetriesLeft)
    }

    @Test
    fun `a PIN that has just expired doesn't count as cached`() = runBlocking {
        unlock()
        missing = NO_CARD
        clockOffset = 20.minutes
        assertTrue(card.pinCached.value, "nobody has noticed yet")

        val copy = copy()
        waitUntil { copier.waitingFor.value != null }

        assertNull(card.prompt.value)
        copy.cancelAndJoinNow()
    }

    private suspend fun Deferred<*>.cancelAndJoinNow() {
        cancel()
        waitUntil { isCompleted }
        assertTrue(isCancelled)
        assertNull(copier.waitingFor.value)
    }

    @Test
    fun `cancelling while waiting copies nothing`() = runBlocking {
        missing = NO_CARD
        val copy = copy()
        waitUntil { copier.waitingFor.value != null }
        copy.cancelAndJoinNow()

        missing = null
        scheduler.advanceTimeBy(5.seconds)
        scheduler.runCurrent()

        assertNull(card.prompt.value)
        assertEquals(emptyList(), system.given)
    }

    @Test
    fun `cancelling during the PIN prompt copies nothing, and the next copy works`() = runBlocking {
        val copy = copy()
        waitUntil { card.prompt.value != null }
        copy.cancelAndJoinNow()
        assertNull(card.prompt.value)
        assertEquals(emptyList(), system.given)

        unlock()
    }

    @Test
    fun `cancelling while the card decrypts copies nothing`() = runBlocking {
        unlock()
        val reached = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        onCommand = { if (it[1] == DECIPHER) { reached.countDown(); goOn.await() } }
        val copy = copy()
        waitUntil { reached.count == 0L }

        copy.cancel()
        scheduler.runCurrent()
        goOn.countDown()
        copy.cancelAndJoinNow()

        assertEquals(emptyList(), system.given)
        assertEquals(1.0, score(), 0.01)
    }

    @Test
    fun `a second copy waits for the first`() = runBlocking {
        missing = NO_CARD
        val first = copy()
        waitUntil { copier.waitingFor.value != null }
        val second = copy(field = EntryField.LOGIN)
        scheduler.runCurrent()
        first.cancel()
        waitUntil { first.isCompleted && opened == 2 && copier.waitingFor.value != null }

        missing = null
        scheduler.advanceTimeBy(700.milliseconds)
        enterPin()

        assertEquals(Unit.ok(), second.result())
        assertEquals("me", system.text)
        assertNull(copier.waitingFor.value)
    }

    @Test
    fun `a service that isn't running is an error at once`() = runBlocking {
        missing = NO_SERVICE
        assertEquals(CardUnavailable(NO_SERVICE).err(), copy().result())
        assertNull(copier.waitingFor.value)
    }

    @Test
    fun `a phone whose NFC can't do it is an error at once`() = runBlocking {
        missing = SHORT_COMMANDS_ONLY
        assertEquals(CardUnavailable(SHORT_COMMANDS_ONLY).err(), copy().result())
        assertNull(copier.waitingFor.value)
    }

    @Test
    fun `a card that goes missing after the PIN was asked for is an error`() = runBlocking {
        val copy = copy()
        waitUntil { card.prompt.value != null }
        missing = NO_CARD
        enterPin()

        assertEquals(CardUnavailable(NO_CARD).err(), copy.result())
        assertNull(copier.waitingFor.value)
    }

    @Test
    fun `no PIN and a wrong PIN are errors`() = runBlocking {
        val refused = copy()
        waitUntil { card.prompt.value != null }
        card.prompt.value?.cancel()
        assertEquals(PinEntryCancelled.err(), refused.result())

        val wrong = copy()
        enterPin("654321")
        assertEquals(WrongPin(2).err(), wrong.result())
        assertNull(system.text)
    }

    @Test
    fun `a login and a URL are copied, and not as secrets`() = runBlocking {
        unlock()
        for ([field, text] in listOf(EntryField.LOGIN to "me", EntryField.URL to "example.com")) {
            assertEquals(Unit.ok(), copy(field = field).result())
            assertEquals(text, system.text)
            assertEquals(false, system.secret)
        }
    }

    @Test
    fun `a missing login is FieldMissing and leaves the clipboard alone`() = runBlocking {
        unlock()

        assertEquals(FieldMissing("login").err(), copy(BARE, EntryField.LOGIN).result())
        assertEquals(FieldMissing("url").err(), copy(BARE, EntryField.URL).result())

        assertEquals(emptyList(), system.given)
    }

    @Test
    fun `a copied password counts as a use, a failed one doesn't`() = runBlocking {
        unlock()
        waitUntil { score() > 0.99 }

        assertEquals(EntryNotFound("personal/none").err(), copy("personal/none").result())
        assertEquals(FieldMissing("url").err(), copy(BARE, EntryField.URL).result())
        system.busy = true
        assertEquals(ClipboardBusy.err(), copy(BARE).result())
        scheduler.runCurrent()
        delay(50)

        assertEquals(0.0, score("personal/none"))
        assertEquals(0.0, score(BARE))
    }

    @Test
    fun `the entry is cleared afterwards, also after an error`() = runBlocking {
        unlock()

        assertEquals(Unit.ok(), copy().result())
        assertEquals(Unit.ok(), copy(field = EntryField.LOGIN).result())
        system.busy = true
        assertEquals(ClipboardBusy.err(), copy().result())

        assertEquals(listOf(6, 2, 6), system.given.map { it.size })
        assertFalse(system.given.any { text -> text.any { it != '\u0000' } })
    }

    private companion object {
        const val FULL = "personal/example.com"
        const val BARE = "personal/example.org"
        const val DECIPHER: Byte = 0x2A
        const val VERIFY: Byte = 0x20
        val testKey = TestKeys.rsa(bits = 1024)
    }
}
