package no.rosbach.pass.app.browse

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.app.SettingsFile
import no.rosbach.pass.app.UsageFile
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.card.PinPrompts
import no.rosbach.pass.app.copy.EntryCopier
import no.rosbach.pass.app.copy.EntryField
import no.rosbach.pass.app.copy.FakeClipboard
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.fill.Associations
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.store.StoreSession
import no.rosbach.pass.app.store.StoreSync
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardFailure
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.core.errors.CardUnavailableReason.NO_CARD
import no.rosbach.pass.core.errors.ClipboardBusy
import no.rosbach.pass.core.errors.EntryNotFound
import no.rosbach.pass.core.errors.FieldMissing
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.map
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.CardSession
import no.rosbach.pass.crypto.PassCrypto
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.crypto.card.CardTransport
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinPurpose
import no.rosbach.pass.git.ssh.KnownHosts
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeBytes
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** In virtual time, with the card, the disk and the searching on real threads, as in `QuickSearchTest`. */
@OptIn(ExperimentalCoroutinesApi::class)
@Timeout(30)
class BrowserTest {
    @TempDir
    lateinit var directory: Path

    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(StandardTestDispatcher(scheduler))

    /** How long the computer has slept. */
    private var slept = Duration.ZERO
    private val clock = object : Clock {
        override fun now(): Instant =
            Instant.fromEpochSeconds(1_800_000_000) + scheduler.currentTime.milliseconds + slept
    }
    private val sim = SimCardConnector(SoftwareOpenPgpCard(testKey))

    @Volatile
    private var missing: CardUnavailableReason? = null

    @Volatile
    private var opened = 0

    /** Called before the card gets a command. */
    @Volatile
    private var onCommand: (ByteArray) -> Unit = {}
    private val system = FakeClipboard()
    private val paths by lazy { AppPaths(directory) }

    private lateinit var card: CardAccess
    private lateinit var store: StoreSession
    private lateinit var browser: Browser

    @BeforeTest
    fun start() = runBlocking {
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
        for (name in listOf(MAIL, SHOP, WORK)) write(name)
        val knownHosts = KnownHosts(paths.knownHosts)
        store = StoreSession.open(paths, settings, card, knownHosts, clock).throwIfError()
        val clipboard = SecretClipboard(system, settings.current, scope, clock)
        val copier = EntryCopier(store, card, clipboard, UsageFile(paths, clock), scope)
        val sync = StoreSync(store, card, settings, knownHosts, Associations(paths))
        browser = Browser(store, sync, copier, card, scope, clock)
        settle { state.hits.size == 3 }
    }

    /** Waits for what goes on, which may still write a file, before the directory is deleted. */
    @AfterTest
    fun stop() = runBlocking {
        scope.cancel()
        settle { scope.coroutineContext.job.isCompleted }
    }

    private fun write(name: String) {
        val file = paths.store.resolve("$name.gpg")
        file.parent.createDirectories()
        file.writeBytes(ciphertext.bytes)
    }

    /** Runs what is due, without moving the time, until [condition] holds. */
    private suspend fun settle(condition: () -> Boolean) = withTimeout(10.seconds) {
        scheduler.runCurrent()
        while (!condition()) {
            delay(1)
            scheduler.runCurrent()
        }
    }

    /** Time enough for something that shouldn't happen. */
    private suspend fun giveItAChance() {
        repeat(20) {
            delay(5)
            scheduler.runCurrent()
        }
    }

    private fun pass(time: Duration) {
        scheduler.advanceTimeBy(time)
        scheduler.runCurrent()
    }

    private val state get() = browser.state.value
    private val names get() = state.hits.map { it.name.path }
    private val pinPhase get() = assertIs<QuickPhase.Pin>(state.phase)

    private fun name(path: String) = EntryName.parse(path).throwIfError()

    private fun enterPin(pin: String = "123456") = pinPhase.prompt.submit(Pin(pin.toCharArray()))

    /** Selects and unlocks an entry, with the PIN if that isn't cached. */
    private suspend fun unlock(path: String = MAIL): Entry {
        browser.select(name(path))
        browser.unlock()
        if (state.phase is QuickPhase.Pin) enterPin()
        settle { state.entry != null && state.phase == QuickPhase.Searching }
        return assertNotNull(state.entry)
    }

    private fun assertCleared(entry: Entry) {
        assertNull(state.entry)
        assertTrue(entry.password.isNotEmpty() && entry.password.all { it == '\u0000' }, "the password must be wiped")
    }

    /** Keeps the card from decrypting until the second latch is let go. The first tells that it is about to. */
    private fun holdCard(): Pair<CountDownLatch, CountDownLatch> {
        val reached = CountDownLatch(1)
        val goOn = CountDownLatch(1)
        onCommand = { if (it[1] == DECIPHER) { reached.countDown(); goOn.await() } }
        return reached to goOn
    }

    // The list.

    @Test
    fun `entries are sorted by name, also when they are used`() = runBlocking {
        assertEquals(listOf(MAIL, SHOP, WORK), names)
        browser.select(name(WORK))
        browser.copy(EntryField.PASSWORD)
        enterPin()
        settle { system.text != null && state.phase == QuickPhase.Searching }
        browser.search("e")
        browser.search("")
        settle { names == listOf(MAIL, SHOP, WORK) }
    }

    @Test
    fun `searching keeps the selected entry, and so does another profile`() = runBlocking {
        browser.select(name(MAIL))

        browser.search("shop")
        settle { names == listOf(SHOP) }
        assertEquals(MAIL, state.selected?.path)

        browser.search("")
        browser.showProfile("work")
        settle { names == listOf(WORK) }
        assertEquals("work", state.profile)
        assertEquals(MAIL, state.selected?.path)

        browser.showProfile(null)
        settle { names.size == 3 && state.profile == null }
    }

    @Test
    fun `the newest search counts`() = runBlocking {
        for (query in listOf("s", "sh", "shop", "work")) browser.search(query)
        settle { names == listOf(WORK) }
        giveItAChance()
        assertEquals(listOf(WORK), names)
    }

    // Unlocking.

    @Test
    fun `selecting decrypts nothing`() = runBlocking {
        browser.select(name(MAIL))
        giveItAChance()

        assertEquals(MAIL, state.selected?.path)
        assertNull(state.entry)
        assertEquals(QuickPhase.Searching, state.phase)
        assertEquals(0, opened)
    }

    @Test
    fun `unlocking asks for the PIN at once and shows the entry`() = runBlocking {
        browser.select(name(MAIL))
        browser.unlock()
        assertEquals(MAIL, pinPhase.entry?.path)
        enterPin()

        settle { state.entry != null }
        assertEquals("secret", state.entry?.password?.concatToString())
        assertNull(system.text)
        settle { state.phase == QuickPhase.Searching }
    }

    @Test
    fun `with nothing selected there is nothing to unlock or copy`() {
        browser.unlock()
        browser.copy(EntryField.PASSWORD)
        assertEquals(QuickPhase.Searching, state.phase)
    }

    @Test
    fun `without a card it waits for one, and then asks for the PIN`() = runBlocking {
        missing = NO_CARD
        browser.select(name(MAIL))
        browser.unlock()
        settle { state.phase == QuickPhase.WaitingForCard(CardUnavailable(NO_CARD)) }

        missing = null
        scheduler.advanceTimeBy(700.milliseconds)
        settle { state.phase is QuickPhase.Pin }
        enterPin()
        settle { state.entry != null }
    }

    @Test
    fun `after a wrong PIN another one unlocks it`() = runBlocking {
        browser.select(name(MAIL))
        browser.unlock()
        enterPin("654321")
        settle { (state.phase as? QuickPhase.Pin)?.error == WrongPin(2) }
        enterPin()
        settle { state.entry != null }
    }

    @Test
    fun `back stops asking for the PIN`() = runBlocking {
        browser.select(name(MAIL))
        browser.unlock()
        assertTrue(browser.back())
        assertEquals(QuickPhase.Searching, state.phase)
        assertFalse(browser.back())
        giveItAChance()
        assertNull(card.prompt.value)
    }

    @Test
    fun `an entry that is gone is an error`() = runBlocking {
        val _ = unlock(SHOP)
        paths.store.resolve("$MAIL.gpg").deleteExisting()
        browser.select(name(MAIL))
        browser.unlock()
        settle { state.phase == QuickPhase.Failed(EntryNotFound(MAIL)) }
        assertNull(state.entry)

        browser.select(name(SHOP))
        assertEquals(QuickPhase.Searching, state.phase)
    }

    // Clearing.

    @Test
    fun `the entry is cleared when another is selected`() = runBlocking {
        val entry = unlock()
        browser.select(name(SHOP))
        assertCleared(entry)
        assertEquals(SHOP, state.selected?.path)
    }

    @Test
    fun `selecting the same entry again keeps it unlocked`() = runBlocking {
        val entry = unlock()
        browser.select(name(MAIL))
        assertSame(entry, state.entry)
    }

    @Test
    fun `the entry is cleared when hidden`() = runBlocking {
        val entry = unlock()
        browser.hide()
        assertCleared(entry)
        assertEquals(MAIL, state.selected?.path)
    }

    @Test
    fun `the entry is cleared after 60 seconds`() = runBlocking {
        val entry = unlock()
        pass(59.seconds)
        assertSame(entry, state.entry)
        pass(1.seconds)
        assertCleared(entry)
        assertEquals(MAIL, state.selected?.path)
    }

    @Test
    fun `taking an entry for editing locks it here`() = runBlocking {
        assertNull(browser.takeForEditing())
        browser.select(name(MAIL))
        assertNull(browser.takeForEditing(), "it isn't unlocked")
        val entry = unlock()

        val [taken, opened] = assertNotNull(browser.takeForEditing())

        assertEquals(MAIL, taken.path)
        assertSame(entry, opened.entry)
        assertNull(state.entry)
        assertEquals(MAIL, state.selected?.path)
        assertNull(browser.takeForEditing())
        // It belongs to someone else now.
        pass(61.seconds)
        browser.hide()
        assertEquals("secret", entry.password.concatToString())
    }

    @Test
    fun `the time for one entry doesn't clear the next`() = runBlocking {
        val _ = unlock()
        pass(40.seconds)
        val next = unlock(SHOP)
        pass(59.seconds)
        assertSame(next, state.entry)
        pass(1.seconds)
        assertCleared(next)
    }

    @Test
    fun `time that the computer slept counts`() = runBlocking {
        val entry = unlock()
        pass(10.seconds)
        slept = 5.minutes
        pass(1.seconds)
        assertCleared(entry)
    }

    @Test
    fun `the entry is cleared when the app stops`() = runBlocking {
        val entry = unlock()
        scope.cancel()
        scheduler.runCurrent()
        assertCleared(entry)
    }

    /** Another encryption of the same, as when it was changed elsewhere. */
    private fun rewrite(name: String) = paths.store.resolve("$name.gpg").writeBytes(otherCiphertext.bytes)

    @Test
    fun `the entry is hidden when a sync has changed its file, and stays when that was another`() = runBlocking {
        val entry = unlock()
        rewrite(SHOP)
        store.refresh().throwIfError()
        giveItAChance()
        assertSame(entry, state.entry)

        rewrite(MAIL)
        store.refresh().throwIfError()
        settle { state.entry == null }
        assertCleared(entry)
        assertEquals(MAIL, state.selected?.path)
        assertEquals(QuickPhase.Searching, state.phase)
    }

    @Test
    fun `an entry that a sync changes while it is being decrypted isn't shown for long`() = runBlocking {
        val [reached, goOn] = holdCard()
        browser.select(name(MAIL))
        browser.unlock()
        enterPin()
        settle { reached.count == 0L }
        rewrite(MAIL)
        store.refresh().throwIfError()
        giveItAChance()
        goOn.countDown()

        settle { state.phase == QuickPhase.Searching }
        settle { state.entry == null }
        giveItAChance()
        assertNull(state.entry)
    }

    @Test
    fun `an entry that a sync deleted is no longer selected`() = runBlocking {
        val entry = unlock()
        paths.store.resolve("$MAIL.gpg").deleteExisting()
        store.refresh().throwIfError()

        settle { state.selected == null && names == listOf(SHOP, WORK) }
        assertCleared(entry)
    }

    @Test
    fun `an entry stays selected and unlocked when a sync changes others`() = runBlocking {
        val entry = unlock()
        write("personal/new")
        paths.store.resolve("$SHOP.gpg").deleteExisting()
        store.refresh().throwIfError()

        settle { names == listOf(MAIL, "personal/new", WORK) }
        assertSame(entry, state.entry)
    }

    @Test
    fun `a decrypt that is stopped shows nothing afterwards`() = runBlocking {
        val _ = unlock(SHOP)
        val stops = listOf<Pair<String?, () -> Unit>>(
            MAIL to browser::hide,
            WORK to { browser.select(name(WORK)) },
            null to { browser.select(null) },
        )
        for ([selected, stop] in stops) {
            browser.select(name(MAIL))
            val [reached, goOn] = holdCard()
            browser.unlock()
            settle { reached.count == 0L }

            stop()
            assertEquals(QuickPhase.Searching, state.phase)
            goOn.countDown()
            giveItAChance()

            assertNull(state.entry)
            assertEquals(selected, state.selected?.path)
        }
    }

    @Test
    fun `hiding stops a copy, and what asks for its PIN`() = runBlocking {
        browser.select(name(MAIL))
        browser.copy(EntryField.PASSWORD)
        val prompt = pinPhase.prompt
        browser.hide()
        assertEquals(QuickPhase.Searching, state.phase)

        val pin = Pin("123456".toCharArray()).also(prompt::submit)
        assertTrue(pin.chars.all { it == '\u0000' })
        giveItAChance()
        assertNull(system.text)
    }

    // Copying.

    @Test
    fun `copying doesn't unlock`() = runBlocking {
        browser.select(name(MAIL))
        browser.copy(EntryField.LOGIN)
        enterPin()
        settle { system.text == "me" && state.phase == QuickPhase.Searching }
        assertNull(state.entry)
    }

    @Test
    fun `copying from an unlocked entry doesn't need the card`() = runBlocking {
        val entry = unlock()
        missing = NO_CARD
        val before = opened
        browser.copy(EntryField.PASSWORD)
        assertEquals("secret", system.text)
        assertEquals(true, system.secret)
        assertEquals(before, opened)
        assertSame(entry, state.entry)
        assertEquals("secret", entry.password.concatToString())
    }

    @Test
    fun `the entry is cleared when something fails`() = runBlocking {
        val entry = unlock()
        system.busy = true
        browser.copy(EntryField.PASSWORD)
        assertEquals(QuickPhase.Failed(ClipboardBusy), state.phase)
        assertCleared(entry)

        val another = unlock()
        browser.copy(EntryField.URL)
        assertEquals(QuickPhase.Failed(FieldMissing("url")), state.phase)
        assertCleared(another)
    }

    @Test
    fun `it tells about each copy, whether or not the entry is unlocked`() = runBlocking {
        val copied = mutableListOf<String>()
        scope.launch { browser.copied.collect { copied += checkNotNull(it.entry).path } }
        scheduler.runCurrent()
        browser.select(name(MAIL))
        browser.copy(EntryField.LOGIN)
        enterPin()
        settle { copied == listOf(MAIL) }

        val _ = unlock()
        browser.copy(EntryField.PASSWORD)
        settle { copied == listOf(MAIL, MAIL) }

        system.busy = true
        browser.copy(EntryField.PASSWORD)
        giveItAChance()
        assertEquals(2, copied.size)
    }

    // The PIN for something else.

    private fun useCardElsewhere(): Deferred<Outcome<Unit, CardFailure>> = scope.async(Dispatchers.Default) {
        card.session.withUnlockedCard(emptySet(), PinPurpose.AUTHENTICATE) { _, _ -> }
    }

    @Test
    fun `a prompt from elsewhere shows, stays when hidden, and back cancels it`() = runBlocking {
        browser.select(name(MAIL))
        val elsewhere = useCardElsewhere()
        settle { state.phase is QuickPhase.Pin }
        assertNull(pinPhase.entry)
        browser.unlock()
        browser.copy(EntryField.PASSWORD)
        browser.hide()
        assertSame(card.prompt.value, pinPhase.prompt)

        assertTrue(browser.back())
        settle { elsewhere.isCompleted && state.phase == QuickPhase.Searching }
        assertEquals(PinEntryCancelled.err(), elsewhere.await())
    }

    @Test
    fun `after a wrong PIN, a PIN for something else unlocks nothing until the user tries again`() = runBlocking {
        browser.select(name(MAIL))
        browser.unlock()
        enterPin("654321")
        settle { (state.phase as? QuickPhase.Pin)?.error == WrongPin(2) }
        val _ = useCardElsewhere()
        settle { card.prompt.value != null }

        card.prompt.value?.submit(Pin("123456".toCharArray()))

        settle { state.phase == QuickPhase.Failed(WrongPin(2)) }
        giveItAChance()
        assertNull(state.entry)
        assertEquals(QuickPhase.Failed(WrongPin(2)), state.phase)

        browser.unlock()
        assertIs<QuickPhase.Working>(state.phase)
        settle { state.entry != null }
    }

    private companion object {
        const val MAIL = "personal/mail.example"
        const val SHOP = "personal/shop.example"
        const val WORK = "work/example.net"
        const val DECIPHER: Byte = 0x2A
        val testKey = TestKeys.rsa(bits = 1024)

        /** What every entry holds. */
        val ciphertext: Ciphertext by lazy(::encrypt)
        val otherCiphertext: Ciphertext by lazy(::encrypt)

        private fun encrypt(): Ciphertext {
            val card = CardConnector { CardUnavailable(NO_CARD).err() }
            val session = CardSession(card, PinPrompts())
            val crypto = PassCrypto(PublicKeyring.of(testKey.publicRing), setOf(testKey.primaryFingerprint), session)
            return Plaintext("secret\nlogin: me\n".encodeToByteArray())
                .use { crypto.encrypt(it, listOf(testKey.recipient)) }.throwIfError()
        }
    }
}
