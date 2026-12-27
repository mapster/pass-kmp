package no.rosbach.pass.app.quick

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.app.SettingsFile
import no.rosbach.pass.app.UsageFile
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.card.PinPrompt
import no.rosbach.pass.app.card.PinPrompts
import no.rosbach.pass.app.copy.EntryCopier
import no.rosbach.pass.app.copy.EntryField
import no.rosbach.pass.app.copy.FakeClipboard
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.fill.Associations
import no.rosbach.pass.app.store.StoreSession
import no.rosbach.pass.app.store.StoreSync
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKeys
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
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** In virtual time, with the card, the disk and the searching on real threads, as in `EntryCopierTest`. */
@OptIn(ExperimentalCoroutinesApi::class)
@Timeout(30)
class QuickSearchTest {
    @TempDir
    lateinit var directory: Path

    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(StandardTestDispatcher(scheduler))
    private val clock = object : Clock {
        override fun now(): Instant = Instant.fromEpochSeconds(1_800_000_000) + scheduler.currentTime.milliseconds
    }

    /** What a search waits for when it wants the score of an entry, so that a test can keep it from ending. */
    @Volatile
    private var searching = CountDownLatch(0)
    private val scoreClock = object : Clock {
        override fun now(): Instant {
            searching.await()
            return clock.now()
        }
    }
    private val sim = SimCardConnector(SoftwareOpenPgpCard(testKey))

    @Volatile
    private var missing: CardUnavailableReason? = null

    /** What opening the card waits for, and how often that was done. */
    @Volatile
    private var opening = CountDownLatch(0)

    @Volatile
    private var opened = 0

    /** Called before the card gets a command. */
    @Volatile
    private var onCommand: (ByteArray) -> Unit = {}
    private val system = FakeClipboard()
    private val paths by lazy { AppPaths(directory) }
    private val copied = mutableListOf<String>()
    private val events = mutableListOf<QuickCopy>()

    private lateinit var settings: SettingsFile
    private lateinit var card: CardAccess
    private lateinit var usage: UsageFile
    private lateinit var store: StoreSession
    private lateinit var model: QuickSearch

    @BeforeTest
    fun start() = runBlocking {
        settings = SettingsFile.open(paths).throwIfError()
        val connector = CardConnector {
            opened++
            opening.await()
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
        for (name in listOf(MAIL, OTHER_MAIL, WORK, TOP)) write(name)
        store = StoreSession.open(paths, settings, card, KnownHosts(paths.knownHosts), clock).throwIfError()
        usage = UsageFile(paths, scoreClock)
        model = newModel()
        settle { model.state.value.hits.size == 4 }
    }

    /** Waits for what goes on, which may still write a file, before the directory is deleted. */
    @AfterTest
    fun stop() = runBlocking {
        searching.countDown()
        opening.countDown()
        scope.cancel()
        settle { scope.coroutineContext.job.isCompleted }
    }

    private fun newModel(): QuickSearch {
        val clipboard = SecretClipboard(system, settings.current, scope, clock)
        val copier = EntryCopier(store, card, clipboard, usage, scope)
        val sync = StoreSync(store, card, settings, KnownHosts(paths.knownHosts), Associations(paths))
        return QuickSearch(store, sync, copier, card, usage, settings, scope).also { model ->
            scope.launch {
                model.copied.collect {
                    events += it
                    copied += it.entry.path
                }
            }
        }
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

    private val state get() = model.state.value
    private val names get() = state.hits.map { it.name.path }
    private val selected get() = state.hits.getOrNull(state.selected)?.name?.path

    private suspend fun search(query: String, vararg expected: String) {
        model.search(query)
        settle { names == expected.toList() }
    }

    private suspend fun awaitPrompt() = settle { state.phase is QuickPhase.Pin }

    private suspend fun prompt(): PinPrompt {
        awaitPrompt()
        return assertIs<QuickPhase.Pin>(state.phase).prompt
    }

    private suspend fun enterPin(pin: String = "123456") = prompt().submit(Pin(pin.toCharArray()))

    private suspend fun awaitCopied(vararg expected: String) = settle { copied == expected.toList() }

    private suspend fun awaitSearching() = settle { state.phase == QuickPhase.Searching }

    /** Copies once, so that the PIN is cached, and forgets about it. */
    private suspend fun unlock() {
        model.choose(EntryField.PASSWORD)
        enterPin()
        settle { copied.size == 1 && usage.score(EntryName.parse(copied[0]).throwIfError()) > 0 }
        copied.clear()
        system.clearOwn().throwIfError()
        awaitSearching()
    }

    /** Time enough for something that shouldn't happen. */
    private suspend fun giveItAChance() {
        repeat(20) {
            delay(5)
            scheduler.runCurrent()
        }
    }

    // Searching.

    @Test
    fun `opening it forgets the last search`() = runBlocking {
        search("mail", OTHER_MAIL, MAIL)
        model.move(1)
        val openings = model.openings.value

        model.opened()

        assertEquals(openings + 1, model.openings.value)
        assertFalse(names == listOf(OTHER_MAIL, MAIL), "never an old search, not even at first")
        settle { names.size == 4 && state.selected == 0 }
    }

    @Test
    fun `opening it lists the store again, and what is known shows until then`() = runBlocking {
        write("personal/new")
        model.opened()
        settle { names.size == 5 }

        paths.store.resolve("personal/new.gpg").deleteExisting()
        model.opened()
        settle { names.size == 4 }
    }

    @Test
    fun `opening it puts what was just used first`() = runBlocking {
        search("example.net", WORK)
        unlock()

        model.opened()

        settle { names.size == 4 && selected == WORK }
    }

    @Test
    fun `the selection starts at the best hit and stops at the ends`() = runBlocking {
        search("mail", OTHER_MAIL, MAIL)
        assertEquals(OTHER_MAIL, selected)

        model.move(-1)
        scheduler.runCurrent()
        assertEquals(0, state.selected)
        model.move(1)
        scheduler.runCurrent()
        assertEquals(MAIL, selected)
        model.move(5)
        model.move(1)
        scheduler.runCurrent()
        assertEquals(1, state.selected)
        model.move(-1)
        scheduler.runCurrent()
        assertEquals(0, state.selected)
    }

    @Test
    fun `a new search selects the first hit again`() = runBlocking {
        model.move(2)
        settle { state.selected == 2 }

        search("mail", OTHER_MAIL, MAIL)

        assertEquals(0, state.selected)
    }

    @Test
    fun `the selection stays on its entry when the listing changes`() = runBlocking {
        search("mail", OTHER_MAIL, MAIL)
        model.move(1)
        write("a/mail")

        store.refresh().throwIfError()

        settle { names.size == 3 }
        assertEquals(listOf("a/mail", OTHER_MAIL, MAIL), names)
        assertEquals(MAIL, selected)
    }

    // The profile.

    @Test
    fun `the profile filter goes around and is kept`() = runBlocking {
        for (expected in listOf("personal", "work", null, "personal")) {
            model.nextProfile()
            settle { state.profile == expected && settings.current.value.activeProfile == expected }
        }
        assertEquals(listOf(OTHER_MAIL, MAIL), names)
        model.opened()
        settle { names == listOf(OTHER_MAIL, MAIL) }

        model = newModel()
        settle { names.isNotEmpty() }

        assertEquals("personal", state.profile)
        assertEquals(listOf(OTHER_MAIL, MAIL), names)
    }

    @Test
    fun `changing the profile twice at once goes two on`() = runBlocking {
        model.nextProfile()
        model.nextProfile()
        settle { state.profile == "work" && settings.current.value.activeProfile == "work" }
        assertEquals(listOf(WORK), names)
    }

    @Test
    fun `a profile that is gone shows all`() = runBlocking {
        settings.update { it.copy(activeProfile = "gone") }.throwIfError()
        model = newModel()
        settle { names.size == 4 }
        assertNull(state.profile)

        model.nextProfile()
        settle { state.profile == "personal" }
    }

    // Copying.

    @Test
    fun `choosing copies the selected entry and says so`() = runBlocking {
        search("mail", OTHER_MAIL, MAIL)
        model.move(1)
        model.choose(EntryField.LOGIN)
        enterPin()

        awaitCopied(MAIL)
        assertEquals("me", system.text)
        awaitSearching()
    }

    @Test
    fun `choosing with nothing found does nothing`() = runBlocking {
        search("zzz")

        model.choose(EntryField.PASSWORD)
        scheduler.runCurrent()

        assertEquals(QuickPhase.Searching, state.phase)
        assertFalse(model.back())
        assertNull(card.prompt.value)
    }

    @Test
    fun `choosing at once gets the entry that was typed for`() = runBlocking {
        unlock()
        search("mail", OTHER_MAIL, MAIL)
        searching = CountDownLatch(1)

        // The first of these is being searched for when the others come.
        model.search("e")
        scheduler.runCurrent()
        model.search("exam")
        model.search("example.net")
        model.choose(EntryField.PASSWORD)
        giveItAChance()
        assertEquals(emptyList(), copied)
        assertNull(system.text)

        searching.countDown()
        awaitCopied(WORK)
        assertEquals("secret", system.text)
    }

    @Test
    fun `moving at once moves among what was typed for`() = runBlocking {
        unlock()
        searching = CountDownLatch(1)
        model.search("mail")
        model.move(1)
        model.choose(EntryField.PASSWORD)
        searching.countDown()

        awaitCopied(MAIL)
    }

    @Test
    fun `choosing at once does nothing when what was typed isn't found`() = runBlocking {
        unlock()
        searching = CountDownLatch(1)
        model.search("work")
        scheduler.runCurrent()
        model.search("workzzz")
        model.choose(EntryField.PASSWORD)
        searching.countDown()

        settle { state.hits.isEmpty() && state.phase == QuickPhase.Searching }
        assertNull(system.text)
        assertEquals(emptyList(), copied)
    }

    @Test
    fun `choosing twice copies once`() = runBlocking {
        unlock()
        model.choose(EntryField.PASSWORD)
        model.choose(EntryField.LOGIN)
        settle { copied.isNotEmpty() }
        giveItAChance()

        assertEquals(1, copied.size)
        assertEquals("secret", system.text)
    }

    @Test
    fun `a copy that others didn't get can be tried again`() = runBlocking {
        unlock()
        model.choose(EntryField.LOGIN)
        settle { copied.size == 1 && state.phase == QuickPhase.Searching }
        val login = system.text
        system.clearOwn().throwIfError()

        model.notDelivered(events.last())

        assertEquals(QuickPhase.Failed(ClipboardBusy), state.phase)
        // The same field as before.
        model.choose(EntryField.PASSWORD)
        settle { copied.size == 2 }
        assertEquals(login, system.text)
        awaitSearching()
    }

    @Test
    fun `a copy that others didn't get says nothing during the next one`() = runBlocking {
        unlock()
        model.choose(EntryField.PASSWORD)
        settle { copied.size == 1 && state.phase == QuickPhase.Searching }
        val first = events.last()
        model.choose(EntryField.LOGIN)

        model.notDelivered(first)

        settle { copied.size == 2 }
        assertEquals(QuickPhase.Searching, state.phase)
    }

    @Test
    fun `without a card it says what it waits for`() = runBlocking {
        missing = NO_CARD
        model.choose(EntryField.PASSWORD)
        settle { state.phase == QuickPhase.WaitingForCard(CardUnavailable(NO_CARD)) }

        assertTrue(model.back())
        awaitSearching()
        assertFalse(model.back())
        missing = null
        scheduler.advanceTimeBy(5.seconds)
        giveItAChance()
        assertNull(card.prompt.value)
    }

    @Test
    fun `it says since when the card has been working, and back stops it`() = runBlocking {
        unlock()
        val reached = CountDownLatch(1)
        val touched = CountDownLatch(1)
        onCommand = { if (it[1] == DECIPHER) { reached.countDown(); touched.await() } }
        model.choose(EntryField.PASSWORD)
        settle { reached.count == 0L && state.phase == QuickPhase.Working(clock.now()) }

        assertTrue(model.back())
        awaitSearching()
        touched.countDown()
        giveItAChance()

        assertNull(system.text)
        assertEquals(emptyList(), copied)
    }

    @Test
    fun `after a wrong PIN it says how many attempts are left and Enter tries again`() = runBlocking {
        search("mail", OTHER_MAIL, MAIL)
        model.move(1)
        model.choose(EntryField.LOGIN)
        enterPin("654321")
        settle { (state.phase as? QuickPhase.Pin)?.error == WrongPin(2) }
        assertEquals(MAIL, (state.phase as QuickPhase.Pin).entry?.path)
        assertEquals(2, prompt().request.lastKnownRetriesLeft)

        // Nothing is asked of the card until there is another PIN.
        val before = opened
        giveItAChance()
        model.choose(EntryField.PASSWORD)
        model.move(1)
        model.search("work")
        giveItAChance()
        assertEquals(before, opened)
        assertNull(card.prompt.value)

        enterPin()
        awaitCopied(MAIL)
        assertEquals("me", system.text)
    }

    @Test
    fun `back after a wrong PIN returns to the same search`() = runBlocking {
        search("mail", OTHER_MAIL, MAIL)
        model.choose(EntryField.PASSWORD)
        enterPin("654321")
        settle { (state.phase as? QuickPhase.Pin)?.error != null }
        val prompt = prompt()

        assertTrue(model.back())

        assertEquals(QuickPhase.Searching, state.phase)
        assertEquals(listOf(OTHER_MAIL, MAIL), names)
        assertFalse(model.back())
        assertWiped(submitTo(prompt))
    }

    @Test
    fun `once the PIN is blocked there is only the message`() = runBlocking {
        model.choose(EntryField.PASSWORD)
        for (left in 2 downTo 1) {
            enterPin("654321")
            settle { (state.phase as? QuickPhase.Pin)?.error == WrongPin(left) }
        }
        enterPin("654321")
        settle { state.phase is QuickPhase.Failed }

        model.choose(EntryField.PASSWORD)

        assertIs<QuickPhase.Failed>(state.phase)
        assertTrue(model.back())
        assertEquals(QuickPhase.Searching, state.phase)
    }

    @Test
    fun `Enter after a missing field copies the password instead`() = runBlocking {
        unlock()
        model.choose(EntryField.URL)
        settle { state.phase == QuickPhase.Failed(FieldMissing("url")) }

        model.choose(EntryField.PASSWORD)

        settle { copied.size == 1 }
        assertEquals("secret", system.text)
    }

    @Test
    fun `typing after an error isn't searched for, and back returns to the same search`() = runBlocking {
        unlock()
        search("mail", OTHER_MAIL, MAIL)
        model.move(1)
        model.choose(EntryField.URL)
        settle { state.phase is QuickPhase.Failed }

        model.search("mail1")
        giveItAChance()

        assertEquals(QuickPhase.Failed(FieldMissing("url")), state.phase)
        assertTrue(model.back())
        assertEquals(QuickPhase.Searching, state.phase)
        giveItAChance()
        assertEquals(listOf(OTHER_MAIL, MAIL), names)
        assertEquals(MAIL, selected)
    }

    @Test
    fun `typing doesn't stop a copy, and isn't searched for`() = runBlocking {
        missing = NO_CARD
        search("mail", OTHER_MAIL, MAIL)
        model.choose(EntryField.PASSWORD)
        settle { state.phase is QuickPhase.WaitingForCard }

        model.search("mail1")
        giveItAChance()

        assertIs<QuickPhase.WaitingForCard>(state.phase)
        assertEquals(listOf(OTHER_MAIL, MAIL), names)
    }

    @Test
    fun `an entry can be chosen by its name, and is selected then`() = runBlocking {
        unlock()
        model.choose(EntryName.parse(WORK).throwIfError())
        assertEquals(WORK, selected)
        awaitCopied(WORK)
        assertEquals("secret", system.text)
    }

    // When a sync deletes the selected entry.

    private suspend fun delete(name: String) {
        paths.store.resolve("$name.gpg").deleteExisting()
        store.refresh().throwIfError()
        // Until the model has it. The new search may be kept from ending.
        giveItAChance()
    }

    @Test
    fun `the entry is the one that was selected when it was chosen`() = runBlocking {
        search("mail", OTHER_MAIL, MAIL)
        model.move(1)
        model.choose(EntryField.PASSWORD)
        assertEquals(MAIL, assertIs<QuickPhase.Pin>(state.phase).entry?.path)

        delete(MAIL)

        settle { state.phase == QuickPhase.Failed(EntryNotFound(MAIL)) }
        assertEquals(emptyList(), copied)
    }

    @Test
    fun `choosing a deleted entry before the list has followed copies no other one`() = runBlocking {
        unlock()
        search("mail", OTHER_MAIL, MAIL)
        model.move(1)
        searching = CountDownLatch(1)
        delete(MAIL)
        assertEquals(MAIL, selected)

        model.choose(EntryField.PASSWORD)
        searching.countDown()

        settle { state.phase == QuickPhase.Failed(EntryNotFound(MAIL)) }
        assertEquals(emptyList(), copied)
    }

    @Test
    fun `when the selected entry is deleted, the one that takes its place is selected`() = runBlocking {
        val before = names
        model.move(2)
        delete(before[2])
        settle { names == before - before[2] }
        assertEquals(before[3], selected)

        delete(before[3])
        settle { names == before.take(2) }
        assertEquals(before[1], selected)
    }

    @Test
    fun `moving on from a deleted entry before the list has followed goes to the next one`() = runBlocking {
        val before = names
        model.move(1)
        searching = CountDownLatch(1)
        delete(before[1])

        model.move(1)
        assertEquals(before[2], selected)
        searching.countDown()

        settle { names == before - before[1] }
        assertEquals(before[2], selected)
    }

    // The PIN prompt.

    @Test
    fun `back during the PIN prompt returns to the same search`() = runBlocking {
        search("mail", OTHER_MAIL, MAIL)
        model.move(1)
        model.choose(EntryField.PASSWORD)
        awaitPrompt()

        assertTrue(model.back())

        awaitSearching()
        assertEquals(listOf(OTHER_MAIL, MAIL), names)
        assertEquals(MAIL, selected)
        assertNull(card.prompt.value)
        assertFalse(model.back())
    }

    @Test
    fun `a prompt that is cancelled is no error`() = runBlocking {
        model.choose(EntryField.PASSWORD)
        prompt().cancel()
        awaitSearching()
    }

    /** As a sync does that was started in the main window. */
    private fun useCardElsewhere(): Deferred<Outcome<Unit, CardFailure>> =
        scope.async(Dispatchers.Default) {
            card.session.withUnlockedCard(emptySet(), PinPurpose.AUTHENTICATE) { _, _ -> }
        }

    @Test
    fun `a prompt from elsewhere shows too, and back cancels it`() = runBlocking {
        val elsewhere = useCardElsewhere()
        awaitPrompt()

        assertTrue(model.back())

        awaitSearching()
        assertEquals(PinEntryCancelled.err(), elsewhere.await())
    }

    @Test
    fun `during a prompt from elsewhere nothing is chosen or moved`() = runBlocking {
        val elsewhere = useCardElsewhere()
        awaitPrompt()

        model.move(1)
        model.nextProfile()
        model.choose(EntryField.PASSWORD)
        enterPin()

        settle { elsewhere.isCompleted }
        awaitSearching()
        giveItAChance()
        assertEquals(0, state.selected)
        assertNull(state.profile)
        assertEquals(emptyList(), copied)
    }

    // The PIN before the card is ready.

    private fun submitTo(prompt: PinPrompt, digits: String = "123456") =
        Pin(digits.toCharArray()).also(prompt::submit)

    private fun assertWiped(pin: Pin) = assertTrue(pin.chars.all { it == '\u0000' }, "the PIN must be wiped")

    /** Keeps the card from being opened until the latch is let go. */
    private fun slowCard() = CountDownLatch(1).also { opening = it }

    @Test
    fun `the PIN is asked for at once and kept until the card is ready`() = runBlocking {
        val ready = slowCard()
        model.choose(EntryField.PASSWORD)
        val phase = assertIs<QuickPhase.Pin>(state.phase)
        val pin = submitTo(phase.prompt)
        assertIs<QuickPhase.Working>(state.phase)
        giveItAChance()
        assertNull(card.prompt.value)
        assertContentEquals("123456".toCharArray(), pin.chars)

        ready.countDown()

        awaitCopied(OTHER_MAIL)
        assertWiped(pin)
    }

    @Test
    fun `a PIN that was typed before it turns out that there is no card is wiped`() = runBlocking {
        missing = NO_CARD
        val ready = slowCard()
        model.choose(EntryField.PASSWORD)
        val first = prompt()
        val pin = submitTo(first)
        ready.countDown()
        settle { state.phase is QuickPhase.WaitingForCard }
        assertWiped(pin)

        missing = null
        scheduler.advanceTimeBy(700.milliseconds)
        val second = prompt()
        assertNotSame(first, second)
        assertWiped(submitTo(first))
        assertEquals(emptyList(), copied)

        val _ = submitTo(second)
        awaitCopied(OTHER_MAIL)
    }

    @Test
    fun `a remembered PIN that is gone when the card comes is asked for`() = runBlocking {
        unlock()
        missing = NO_CARD
        model.choose(EntryField.PASSWORD)
        settle { state.phase is QuickPhase.WaitingForCard }
        model.forgetPin()

        missing = null
        scheduler.advanceTimeBy(700.milliseconds)

        enterPin()
        settle { copied.size == 1 }
    }

    @Test
    fun `a PIN for a copy that was cancelled answers no other prompt`() = runBlocking {
        val ready = slowCard()
        model.choose(EntryField.PASSWORD)
        val old = prompt()
        val pin = submitTo(old)
        // It queues for the card behind the copy.
        val elsewhere = useCardElsewhere()

        assertTrue(model.back())
        assertWiped(pin)
        ready.countDown()

        settle { state.phase is QuickPhase.Pin }
        assertNotSame(old, prompt())
        assertNull((state.phase as QuickPhase.Pin).entry)
        assertWiped(submitTo(old))
        giveItAChance()
        assertFalse(elsewhere.isCompleted)
        assertSame(card.prompt.value, prompt())
        enterPin()
        settle { elsewhere.isCompleted }
        assertEquals(emptyList(), copied)
    }

    @Test
    fun `a PIN for a copy doesn't answer a sync that asks first`() = runBlocking {
        val ready = slowCard()
        // Something has the card, and the sync is next.
        val before = scope.async(Dispatchers.Default) { card.isPresent() }
        settle { opened > 0 }
        val elsewhere = useCardElsewhere()
        giveItAChance()
        assertNull(card.prompt.value)
        model.choose(EntryField.PASSWORD)
        val own = prompt()
        ready.countDown()
        settle { card.prompt.value != null }
        assertSame(own, prompt(), "the field isn't replaced while the user types")

        val _ = submitTo(own)

        settle { state.phase is QuickPhase.Pin }
        assertNotSame(own, prompt())
        assertFalse(elsewhere.isCompleted)
        // Cancelling the other one lets the copy go on, with its own PIN.
        prompt().cancel()
        awaitCopied(OTHER_MAIL)
        assertTrue(before.isCompleted)
        assertEquals(PinEntryCancelled.err(), elsewhere.await())
    }

    @Test
    fun `a PIN that is kept is wiped when the app stops`() = runBlocking {
        val ready = slowCard()
        model.choose(EntryField.PASSWORD)
        val pin = submitTo(prompt())
        scope.cancel()
        ready.countDown()
        settle { pin.chars.all { it == '\u0000' } }
    }

    @Test
    fun `a PIN isn't asked for when nothing is found after all`() = runBlocking {
        searching = CountDownLatch(1)
        model.search("work")
        scheduler.runCurrent()
        model.search("workzzz")
        model.choose(EntryField.PASSWORD)
        val pin = submitTo(prompt())
        searching.countDown()
        awaitSearching()
        assertWiped(pin)
    }

    @Test
    fun `when the PIN is accepted elsewhere, a copy that asks for it goes on without`() = runBlocking {
        val ready = slowCard()
        val before = scope.async(Dispatchers.Default) { card.isPresent() }
        settle { opened > 0 }
        val elsewhere = useCardElsewhere()
        giveItAChance()
        model.choose(EntryField.PASSWORD)
        val own = prompt()
        val touched = CountDownLatch(1)
        onCommand = { if (it[1] == DECIPHER) touched.await() }
        ready.countDown()
        settle { card.prompt.value != null }

        val _ = submitTo(assertNotNull(card.prompt.value))

        settle { (state.phase as? QuickPhase.Working)?.since != null && elsewhere.isCompleted }
        assertWiped(submitTo(own))
        assertEquals(emptyList(), copied)
        touched.countDown()
        awaitCopied(OTHER_MAIL)
        awaitSearching()
        assertTrue(before.isCompleted)
    }

    @Test
    fun `when the PIN is accepted elsewhere after a wrong one, Enter tries again with it, and nothing else does`() =
        runBlocking {
            model.choose(EntryField.PASSWORD)
            enterPin("654321")
            settle { (state.phase as? QuickPhase.Pin)?.error != null }
            val own = prompt()
            val elsewhere = useCardElsewhere()
            settle { card.prompt.value != null }
            assertSame(own, prompt())

            val _ = submitTo(assertNotNull(card.prompt.value))

            settle { state.phase == QuickPhase.Failed(WrongPin(2)) }
            assertWiped(submitTo(own))
            giveItAChance()
            assertEquals(QuickPhase.Failed(WrongPin(2)), state.phase)
            assertEquals(emptyList(), copied)
            assertTrue(elsewhere.isCompleted)

            model.choose(EntryField.PASSWORD)
            assertIs<QuickPhase.Working>(state.phase)
            awaitCopied(OTHER_MAIL)
        }

    @Test
    fun `a copy that failed on a wrong PIN doesn't replace what is copied later`() = runBlocking {
        model.choose(EntryField.PASSWORD)
        enterPin("654321")
        settle { (state.phase as? QuickPhase.Pin)?.error != null }

        // As the main window does.
        val clipboard = SecretClipboard(system, settings.current, scope, clock)
        val copier = EntryCopier(store, card, clipboard, usage, scope)
        val later = scope.async { copier.copy(EntryName.parse(WORK).throwIfError(), EntryField.LOGIN) }
        settle { card.prompt.value != null }
        val _ = submitTo(assertNotNull(card.prompt.value))
        settle { later.isCompleted }
        val _ = later.await().throwIfError()

        giveItAChance()
        assertEquals("me", system.text)
        assertEquals(emptyList(), copied)
    }

    // Opening it again while something goes on.

    @Test
    fun `opening it before the entry to copy is known stops the copy`() = runBlocking {
        searching = CountDownLatch(1)
        model.search("work")
        scheduler.runCurrent()
        model.choose(EntryField.PASSWORD)
        val prompt = prompt()

        model.opened()

        assertEquals(QuickPhase.Searching, state.phase)
        assertWiped(submitTo(prompt))
        searching.countDown()
        settle { names.size == 4 }
        giveItAChance()
        assertEquals(emptyList(), copied)
        assertNull(card.prompt.value)
    }

    @Test
    fun `opening it during the PIN prompt keeps the prompt, over a new search`() = runBlocking {
        search("mail", OTHER_MAIL, MAIL)
        model.choose(EntryField.PASSWORD)
        val prompt = prompt()

        model.opened()
        settle { names.size == 4 }
        assertSame(prompt, prompt())

        enterPin()
        awaitCopied(OTHER_MAIL)
    }

    @Test
    fun `opening it while it waits for a card stops that`() = runBlocking {
        missing = NO_CARD
        model.choose(EntryField.PASSWORD)
        settle { state.phase is QuickPhase.WaitingForCard }

        model.opened()

        awaitSearching()
        missing = null
        scheduler.advanceTimeBy(5.seconds)
        giveItAChance()
        assertNull(card.prompt.value)
        assertFalse(model.back())
    }

    @Test
    fun `opening it while the card works stops that, and nothing is copied`() = runBlocking {
        unlock()
        val reached = CountDownLatch(1)
        val touched = CountDownLatch(1)
        onCommand = { if (it[1] == DECIPHER) { reached.countDown(); touched.await() } }
        model.choose(EntryField.PASSWORD)
        settle { reached.count == 0L }

        model.opened()
        awaitSearching()
        touched.countDown()
        giveItAChance()

        assertNull(system.text)
        assertEquals(emptyList(), copied)
    }

    @Test
    fun `opening it after an error forgets the error`() = runBlocking {
        unlock()
        model.choose(EntryField.URL)
        settle { state.phase is QuickPhase.Failed }

        model.opened()

        awaitSearching()
        assertFalse(model.back())
    }

    // Telling that something was copied.

    @Test
    fun `a slow collector misses nothing, and a new one gets nothing old`() = runBlocking {
        val goOn = CountDownLatch(1)
        val slow = mutableListOf<String>()
        val collecting = scope.launch(Dispatchers.IO, CoroutineStart.UNDISPATCHED) {
            model.copied.collect {
                goOn.await()
                slow += it.entry.path
            }
        }
        unlock()
        repeat(3) {
            model.choose(EntryField.PASSWORD)
            settle { copied.size == it + 1 }
            awaitSearching()
        }

        val late = scope.async(start = CoroutineStart.UNDISPATCHED) { model.copied.first() }
        scheduler.runCurrent()
        assertFalse(late.isCompleted)
        late.cancel()
        goOn.countDown()
        settle { slow.size == 4 }
        collecting.cancel()
    }

    // What the footer shows.

    @Test
    fun `the PIN can be forgotten`() = runBlocking<Unit> {
        unlock()
        assertTrue(model.pinCached.value)

        model.forgetPin()

        assertFalse(model.pinCached.value)
        assertNull(model.syncState)
        assertNotNull(model.syncProblem)
    }

    private companion object {
        const val MAIL = "personal/mail.example"
        const val OTHER_MAIL = "personal/mail.exam"
        const val WORK = "work/example.net"
        const val TOP = "top"
        const val DECIPHER: Byte = 0x2A
        val testKey = TestKeys.rsa(bits = 1024)

        /** What every entry holds. */
        val ciphertext: Ciphertext by lazy {
            val card = CardConnector { CardUnavailable(NO_CARD).err() }
            val session = CardSession(card, PinPrompts())
            val crypto = PassCrypto(PublicKeyring.of(testKey.publicRing), setOf(testKey.primaryFingerprint), session)
            Plaintext("secret\nlogin: me\n".encodeToByteArray())
                .use { crypto.encrypt(it, listOf(testKey.recipient)) }.throwIfError()
        }
    }
}
