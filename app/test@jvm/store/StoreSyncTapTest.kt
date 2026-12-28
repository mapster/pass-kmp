package no.rosbach.pass.app.store

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.app.UsageFile
import no.rosbach.pass.app.browse.Browser
import no.rosbach.pass.app.browse.MainModel
import no.rosbach.pass.app.copy.EntryCopier
import no.rosbach.pass.app.copy.EntryField
import no.rosbach.pass.app.copy.FakeClipboard
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.health.RepairPhase
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.store.ClonedStore.Companion.testKey
import no.rosbach.pass.cardsim.ManualTap
import no.rosbach.pass.cardsim.encryptUnprotected
import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason.REMOVED
import no.rosbach.pass.core.errors.CopyError
import no.rosbach.pass.core.errors.PinBlocked
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.ConflictSide
import no.rosbach.pass.core.sync.SyncResult.Synced
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.pin.Pin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Syncs on a phone, against a real SSH server. The key is held to the phone when a test starts. */
@Timeout(30)
class StoreSyncTapTest {
    @TempDir
    lateinit var directory: Path

    private val phone = ManualTap()
    private val clone by lazy { ClonedStore(directory, phone) }
    private val simulator get() = checkNotNull(clone.reader.card)
    private val lastError get() = clone.store.sync?.state?.value?.lastError

    @AfterEach
    fun close() = clone.close()

    private suspend fun start() {
        clone.start(OLD to "secret\n")
        clone.commit(NEW to "other\n")
    }

    private suspend fun <T> Deferred<T>.result(): T = withTimeout(5.seconds) { await() }

    private suspend fun until(condition: () -> Boolean) = withTimeout(5.seconds) { while (!condition()) delay(1) }

    /** Takes the key away when it is to sign the next time. */
    private fun removeAtSignature() {
        phone.beforeCommand = {
            if (it[1] == AUTHENTICATE) {
                phone.beforeCommand = {}
                phone.remove()
            }
        }
    }

    @Test
    fun `a sync in the background never waits for a tap, and leaves no error when the key is gone`() = runBlocking {
        start()
        val awaits = phone.awaits
        phone.remove()
        withTimeout(5.seconds) { clone.sync.inBackground() }
        assertNull(lastError)

        // It is still there when the sync begins.
        phone.hold(simulator)
        removeAtSignature()
        withTimeout(5.seconds) { clone.sync.inBackground() }
        assertNull(lastError)
        assertEquals(listOf(OLD), clone.listed)
        assertEquals(awaits, phone.awaits)
        assertEquals(0, clone.prompts.get())

        // That didn't count, so the next one doesn't wait for ten minutes.
        phone.hold(simulator)
        withTimeout(10.seconds) { clone.sync.inBackground() }
        assertEquals(listOf(OLD, NEW), clone.listed)
        assertEquals(awaits, phone.awaits)
    }

    @Test
    fun `a sync that the user wants waits for the key again when it is gone too soon`() = runBlocking {
        start()
        removeAtSignature()
        val sync = clone.scope.async { clone.sync.now() }
        until { clone.card.wanted.value?.lastProblem == CardUnavailable(REMOVED) }
        phone.hold(simulator)
        assertEquals(Synced(pulled = 1, pushed = 0).ok(), sync.result())
        assertEquals(0, clone.prompts.get())
    }

    /** How often a PIN was sent to the card. */
    private fun attempts() = simulator.transmitted.count { it[1] == VERIFY && it.size > 5 }

    private suspend fun answer(pin: String, error: CopyError?) {
        until { clone.card.prompt.value?.error == error && clone.card.prompt.value != null }
        checkNotNull(clone.card.prompt.value).submit(Pin(pin.toCharArray()))
    }

    @Test
    fun `after a wrong PIN, a sync that the user wants asks for another and goes on`() = runBlocking {
        start()
        clone.answersPrompts = false
        clone.forgetPin()
        val before = attempts()
        val sync = clone.scope.async { clone.sync.now() }
        answer("000000", error = null)
        until { clone.card.prompt.value?.error == WrongPin(2) }
        assertEquals(1, attempts() - before, "nothing is sent until the user has typed another")

        answer("111111", error = WrongPin(2))
        answer("123456", error = WrongPin(1))

        assertEquals(Synced(pulled = 1, pushed = 0).ok(), sync.result())
        assertEquals(3, attempts() - before)
    }

    @Test
    fun `a blocked PIN ends the sync, and so does Cancel after a wrong one`() = runBlocking {
        start()
        clone.answersPrompts = false
        clone.forgetPin()
        val before = attempts()
        val cancelled = clone.scope.async { clone.sync.now() }
        answer("000000", error = null)
        until { clone.card.prompt.value?.error == WrongPin(2) }
        checkNotNull(clone.card.prompt.value).cancel()
        assertEquals(PinEntryCancelled.err(), cancelled.result())
        assertEquals(1, attempts() - before)

        val sync = clone.scope.async { clone.sync.now() }
        answer("111111", error = null)
        answer("222222", error = WrongPin(1))
        val error = assertIs<Outcome.Err<*>>(sync.result()).error
        assertTrue(error == WrongPin(0) || error == PinBlocked, "$error")
        assertNull(clone.card.prompt.value)
        assertEquals(3, attempts() - before)
    }

    private fun model(): MainModel {
        val clipboard = SecretClipboard(FakeClipboard(), clone.settings.current, clone.scope)
        val copier = EntryCopier(clone.store, clone.card, clipboard, UsageFile(clone.paths), clone.scope)
        val browser = Browser(clone.store, clone.sync, copier, clone.card, clone.scope)
        return MainModel(
            clone.store, clone.sync, browser, copier, clone.settings, clone.card, clipboard, clone.scope,
        )
    }

    @Test
    fun `after a copy, a sync in the background uses the key while it is still there`() = runBlocking {
        start()
        phone.remove()
        val browser = model().browser
        browser.select(clone.name(OLD))
        browser.copy(EntryField.PASSWORD)
        until { browser.state.value.phase == QuickPhase.Tap(clone.name(OLD), null) }
        val awaits = phone.awaits

        phone.hold(simulator)

        until { clone.listed == listOf(OLD, NEW) }
        assertEquals(awaits, phone.awaits)
        assertNull(lastError)
    }

    @Test
    fun `the sync after an entry was unlocked leaves no trace when the key goes in the middle of it`() = runBlocking {
        start()
        val model = model()
        val syncing = CompletableDeferred<Unit>()
        phone.beforeCommand = {
            if (it[1] == AUTHENTICATE) {
                phone.beforeCommand = {}
                phone.remove()
                syncing.complete(Unit)
            }
        }
        val awaits = phone.awaits
        model.browser.select(clone.name(OLD))
        model.browser.unlock()
        until { model.browser.state.value.entry != null }

        // It has begun when it wants the signature, and is running until it has ended.
        withTimeout(5.seconds) { syncing.await() }
        until { checkNotNull(model.syncState).value.running.not() }

        assertEquals(listOf(OLD), clone.listed)
        assertNull(checkNotNull(model.syncState).value.lastSynced)
        assertNull(lastError)
        assertNull(clone.card.wanted.value)
        assertEquals(awaits + 1, phone.awaits, "only for the entry")
    }

    @Test
    fun `cancelling the tap for another key is no error, also after a loss`() = runBlocking {
        start()
        val model = model()
        val cancels = mapOf(
            "back" to { assertTrue(model.browser.back()) },
            "Forget PIN" to { model.forgetPin() },
        )
        for ([name, cancel] in cancels) for (isLost in listOf(false, true)) {
            phone.remove()
            val result = model.useConnectedCard()
            until { clone.card.wanted.value != null }
            if (isLost) {
                phone.beforeCommand = {
                    phone.beforeCommand = {}
                    phone.remove()
                }
                phone.hold(simulator)
                val again = QuickPhase.Tap(null, CardUnavailable(REMOVED), isElsewhere = true)
                until { model.browser.state.value.phase == again }
            }
            until { model.browser.state.value.phase is QuickPhase.Tap }
            cancel()

            assertEquals(PinEntryCancelled.err(), result.result(), "$name, lost: $isLost")
            assertNull(model.syncError.value)
            assertNull(lastError)
            until { model.browser.state.value.phase == QuickPhase.Searching }
        }
    }

    @Test
    fun `forgetting the PIN also stops a copy that has one and waits for its turn`() = runBlocking {
        start()
        val browser = model().browser
        browser.select(clone.name(OLD))
        clone.answersPrompts = false
        clone.forgetPin()
        val [reached, release] = CountDownLatch(1) to CountDownLatch(1)
        val other = clone.scope.launch {
            val _ = clone.card.session.withCard { _, _ ->
                reached.countDown()
                release.await()
            }
        }
        until { reached.count == 0L }
        browser.copy(EntryField.PASSWORD)
        until { browser.state.value.phase is QuickPhase.Pin }
        val pin = Pin("123456".toCharArray())
        assertIs<QuickPhase.Pin>(browser.state.value.phase).prompt.submit(pin)
        until { browser.state.value.phase is QuickPhase.Working }

        val locking = clone.card.clearPin()
        assertTrue(pin.chars.all { it == '\u0000' })
        val awaits = phone.awaits
        release.countDown()

        until { browser.state.value.phase == QuickPhase.Searching }
        withTimeout(5.seconds) { locking.join(); other.join() }
        assertEquals(awaits, phone.awaits)
        assertNull(clone.card.prompt.value)
    }

    @Test
    fun `a version in conflict is shown after a tap, but not while something else waits for one`() = runBlocking {
        start()
        val opened = clone.open(OLD)
        clone.sync.change {
            it.edit(clone.name(OLD), Entry.parse(Plaintext("mine\n".encodeToByteArray())), opened.version)
        }.throwIfError()
        clone.commit(OLD to "theirs\n")
        clone.syncNow()
        val model = model()
        val conflicts = model.conflicts
        until { conflicts.state.value.conflicts.size == 1 }
        val conflict = conflicts.state.value.conflicts.single()
        phone.remove()

        whileAnotherWaits({ conflicts.state.value.phase }, conflicts::back) {
            conflicts.show(conflict, ConflictSide.REMOTE)
            assertNull(conflicts.state.value.working)
        }

        conflicts.show(conflict, ConflictSide.REMOTE)
        until { conflicts.state.value.phase == QuickPhase.Tap(clone.name(OLD), null) }
        phone.hold(simulator)
        until { conflicts.state.value.shown != null }
        val shown = checkNotNull(conflicts.state.value.shown).opened.single().entry
        assertEquals("theirs", shown.password.concatToString())
    }

    @Test
    fun `an entry to repair is opened after a tap, but not while something else waits for one`() = runBlocking {
        start()
        clone.commitFile("$NEW.gpg", listOf(testKey).encryptUnprotected("old\n".encodeToByteArray()))
        clone.syncNow()
        val health = model().health
        health.scan()
        until { health.state.value.scan != null }
        phone.remove()

        whileAnotherWaits({ health.state.value.phase }, health::back) {
            health.repair(listOf(clone.name(NEW)))
            assertNull(health.state.value.repair)
        }

        health.repair(listOf(clone.name(NEW)))
        until { health.state.value.phase == QuickPhase.Tap(clone.name(NEW), null) }
        phone.hold(simulator)
        until { health.state.value.repair?.phase is RepairPhase.Shown }
    }

    /** Runs [block] while a sync waits for the tap, which [phase] has to say, and ends that with [back]. */
    private suspend fun whileAnotherWaits(phase: () -> QuickPhase, back: () -> Boolean, block: () -> Unit) {
        val sync = clone.scope.async { clone.sync.now() }
        until { phase() == QuickPhase.Tap(entry = null, lastProblem = null, isElsewhere = true) }
        block()
        assertTrue(back())
        assertEquals(PinEntryCancelled.err(), sync.result())
        until { phase() == QuickPhase.Searching }
    }

    @Test
    fun `a window shows that a sync waits for the tap, starts nothing then, and back ends the sync`() = runBlocking {
        start()
        phone.remove()
        val browser = model().browser
        browser.select(clone.name(OLD))
        val sync = clone.scope.async { clone.sync.now() }
        until { browser.state.value.phase == QuickPhase.Tap(entry = null, lastProblem = null, isElsewhere = true) }

        browser.copy(EntryField.PASSWORD)
        assertEquals(QuickPhase.Tap(entry = null, lastProblem = null, isElsewhere = true), browser.state.value.phase)
        assertTrue(browser.back())

        assertEquals(PinEntryCancelled.err(), sync.result())
        until { browser.state.value.phase == QuickPhase.Searching }
        assertFalse(browser.back())
    }

    @Test
    fun `while a copy waits for the tap, what else wants the card ends with it`() = runBlocking {
        start()
        phone.remove()
        val browser = model().browser
        browser.select(clone.name(OLD))
        browser.copy(EntryField.PASSWORD)
        until { browser.state.value.phase is QuickPhase.Tap }
        val awaits = phone.awaits
        val background = clone.scope.launch { clone.sync.inBackground() }

        withTimeout(5.seconds) { clone.card.clearPin().join() }

        withTimeout(5.seconds) { background.join() }
        until { browser.state.value.phase == QuickPhase.Searching }
        assertNull(lastError)
        assertEquals(awaits, phone.awaits)
    }

    @Test
    fun `after stopAsking, what had begun doesn't wait for a tap either`() = runBlocking {
        start()
        phone.remove()
        val sync = clone.scope.async { clone.sync.now() }
        until { clone.card.wanted.value != null }
        clone.card.stopAsking()
        assertEquals(PinEntryCancelled.err(), sync.result())
    }

    @Test
    fun `using another key waits for it, and then syncs`() = runBlocking {
        start()
        phone.remove()
        clone.clock.time += 1.minutes
        val change = clone.scope.async { clone.sync.useConnectedCard() }
        until { clone.card.wanted.value != null }
        phone.hold(simulator)
        assertEquals(Synced(pulled = 1, pushed = 0).ok(), change.result())
    }

    private companion object {
        const val OLD = "personal/example.com"
        const val NEW = "personal/example.org"
        const val AUTHENTICATE: Byte = 0x88.toByte()
        const val VERIFY: Byte = 0x20
    }
}
