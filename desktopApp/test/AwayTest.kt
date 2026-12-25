package no.rosbach.pass

import kotlinx.coroutines.ExperimentalCoroutinesApi
import no.rosbach.pass.DesktopFixture.Companion.testKey
import no.rosbach.pass.DesktopFixture.Companion.until
import no.rosbach.pass.app.AppState
import no.rosbach.pass.app.copy.EntryField
import no.rosbach.pass.app.health.RepairPhase
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.cardsim.encryptUnprotected
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.generator.GeneratorOptions
import no.rosbach.pass.core.sync.ConflictSide
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.gitsim.RemoteFile
import no.rosbach.pass.ipc.Command
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.awt.EventQueue
import java.awt.datatransfer.StringSelection
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What is left when the computer sleeps or the session is locked: nothing. No display is needed. */
@OptIn(ExperimentalCoroutinesApi::class)
@Timeout(30)
class AwayTest {
    @TempDir
    lateinit var directory: Path

    private val system = FakeAwtClipboard()
    private val app by lazy { DesktopFixture(directory) { AwtClipboard(system) } }
    private val desktop get() = app.desktop
    private val browser get() = checkNotNull(desktop.main).browser
    private val card get() = desktop.app.card

    @AfterEach
    fun close() = app.close()

    private fun onUi(block: () -> Unit) = EventQueue.invokeAndWait(block)

    private fun start(copiesNeedFocus: Boolean = false, setUp: () -> Unit = { app.setUp(listOf(ENTRY)) }) {
        setUp()
        val _: DesktopApp = app.start(copiesNeedFocus)
        until("the app is ready") { desktop.state is AppState.Ready }
        browser.select(checkNotNull(desktop.main).listing.value.names.single())
    }

    private fun openPopup() {
        desktop.handle(Command.QUICK)
        until("the popup is open") { app.popup.isVisible }
        until("the entry is found") { app.popup.search.state.value.hits.isNotEmpty() }
    }

    private fun enterPin(phase: () -> QuickPhase) {
        until("the PIN is asked for") { phase() is QuickPhase.Pin }
        (phase() as QuickPhase.Pin).prompt.submit(Pin("123456".toCharArray()))
    }

    private fun rememberPin() {
        browser.unlock()
        enterPin { browser.state.value.phase }
        until("it is unlocked") { browser.state.value.run { entry != null && phase == QuickPhase.Searching } }
        assertTrue(card.pinCached.value)
    }

    /** What is there once everything that went on has had the time to end. */
    private fun assertNothingLeft() {
        Thread.sleep(300)
        onUi {}
        // What clears the clipboard puts an empty text there.
        assertTrue(system.native == null || system.text() == "", "The clipboard has ${system.text()}")
        assertNull(desktop.secrets?.clearsAt?.value)
        assertFalse(card.pinCached.value)
        assertNull(card.prompt.value)
        assertNull(browser.state.value.entry)
        assertFalse(app.popup.isVisible)
        assertEquals(QuickPhase.Searching, app.phase)
        assertEquals(QuickPhase.Searching, browser.state.value.phase)
    }

    @Test
    fun `an unlocked entry is hidden, the PIN forgotten and the clipboard emptied`() {
        start()
        rememberPin()
        browser.copy(EntryField.PASSWORD)
        assertEquals("password", system.text())

        desktop.onAway()

        assertEquals("", system.text())
        assertNull(browser.state.value.entry)
        assertFalse(card.pinCached.value)
        assertNothingLeft()
    }

    @Test
    fun `a draft stays, with its password and other lines hidden`() {
        start()
        val editor = checkNotNull(desktop.main).editor
        assertTrue(editor.create(null))
        editor.generate(GeneratorOptions())
        val password = editor.password().concatToString()
        checkNotNull(desktop.main).copyDraftPassword()
        assertEquals(password, system.text())
        assertTrue(checkNotNull(editor.state.value).isPasswordShown)

        desktop.onAway()

        assertFalse(checkNotNull(editor.state.value).isPasswordShown)
        assertFalse(checkNotNull(editor.state.value).areOtherLinesShown)
        assertEquals(password, editor.password().concatToString())
        assertNothingLeft()
    }

    @Test
    fun `a version of an entry in conflict is hidden, and one that is being opened isn't shown`() {
        start { app.setUpClone(isHostKnown = true) }
        val main = checkNotNull(desktop.main)
        val conflicts = main.conflicts
        browser.askDelete()
        until("it asks") { browser.changing.value?.isBusy == false }
        browser.confirmDelete()
        until("it is deleted") { main.listing.value.names.isEmpty() }
        val _ = app.push(mapOf(ENTRY to "theirs\n"))
        main.syncNow()
        until("the PIN is asked for") { card.prompt.value != null }
        checkNotNull(card.prompt.value).submit(Pin("123456".toCharArray()))
        until("the conflict is found") { conflicts.state.value.conflicts.isNotEmpty() && !main.isSyncing.value }
        conflicts.show(conflicts.state.value.conflicts.single(), ConflictSide.REMOTE)
        until("it is shown") { conflicts.state.value.shown != null }
        val entry = checkNotNull(conflicts.state.value.shown).opened.single().entry
        assertEquals("theirs", entry.password.concatToString())

        desktop.onAway()

        assertNull(conflicts.state.value.shown)
        assertTrue(entry.password.all { it == '\u0000' })
        assertNothingLeft()

        val slow = app.slowCard()
        conflicts.show(conflicts.state.value.conflicts.single(), ConflictSide.REMOTE)
        enterPin { conflicts.state.value.phase }

        desktop.onAway()
        slow.countDown()

        assertNothingLeft()
        assertNull(conflicts.state.value.shown)
        assertEquals(QuickPhase.Searching, conflicts.state.value.phase)
    }

    @Test
    fun `an entry that is being repaired is hidden, and the repair ends`() {
        start { app.setUpClone(isHostKnown = true) }
        val main = checkNotNull(desktop.main)
        val old = listOf(testKey).encryptUnprotected("old\n".encodeToByteArray())
        val _ = app.push(emptyMap(), RemoteFile("old.gpg", old))
        main.syncNow()
        until("the PIN is asked for") { card.prompt.value != null }
        checkNotNull(card.prompt.value).submit(Pin("123456".toCharArray()))
        until("it is synced") { main.listing.value.names.any { it.path == "old" } && !main.isSyncing.value }
        main.health.scan()
        until("it is scanned") { !main.health.state.value.isScanning }
        main.health.repair(checkNotNull(main.health.state.value.scan).unprotected)
        until("it is shown") { main.health.state.value.repair?.phase is RepairPhase.Shown }
        val entry = (main.health.state.value.repair?.phase as RepairPhase.Shown).entry

        desktop.onAway()

        assertNull(main.health.state.value.repair)
        assertTrue(entry.password.all { it == '\u0000' })
        assertNothingLeft()
    }

    @Test
    fun `what another program has copied since stays`() {
        start()
        rememberPin()
        browser.copy(EntryField.PASSWORD)
        val other = StringSelection("other")
        system.setContents(other, other)

        desktop.onAway()

        assertEquals("other", system.text())
    }

    @Test
    fun `a copy in the popup that waits for the card with a remembered PIN copies nothing`() {
        start()
        rememberPin()
        openPopup()
        val slow = app.slowCard()
        app.popup.search.choose(EntryField.PASSWORD)
        until("the card is in use") { app.phase is QuickPhase.Working }

        desktop.onAway()
        slow.countDown()

        assertNothingLeft()
    }

    @Test
    fun `a PIN that was entered but not used yet is neither used nor remembered`() {
        start()
        openPopup()
        // It looks for a card before it uses the PIN.
        val slow = app.slowCard()
        app.popup.search.choose(EntryField.PASSWORD)
        enterPin { app.phase }

        desktop.onAway()
        slow.countDown()

        assertNothingLeft()
    }

    @Test
    fun `a PIN that is being asked for isn't any more`() {
        start()
        openPopup()
        app.popup.search.choose(EntryField.PASSWORD)
        until("the card waits for the PIN") { card.prompt.value != null }
        val prompt = assertNotNull(card.prompt.value)

        desktop.onAway()
        // As when the user was just about to.
        val late = Pin("123456".toCharArray())
        prompt.submit(late)

        assertTrue(late.chars.all { it == '\u0000' })
        assertNothingLeft()
    }

    @Test
    fun `an unlock in the main window shows nothing, and a copy there copies nothing`() {
        start()
        for (begin in listOf(browser::unlock, { browser.copy(EntryField.PASSWORD) })) {
            val slow = app.slowCard()
            begin()
            enterPin { browser.state.value.phase }

            desktop.onAway()
            slow.countDown()

            assertNothingLeft()
        }
    }

    @Test
    fun `a card that is using the PIN gives nothing, and its PIN isn't remembered`() {
        start()
        openPopup()
        browser.unlock()
        val touch = app.waitForTouch()
        enterPin { browser.state.value.phase }
        until("the card is in use") { card.busySince.value != null }

        desktop.onAway()
        touch.countDown()

        assertNothingLeft()
    }

    @Test
    fun `a copy that waits for the focus is gone`() {
        start(copiesNeedFocus = true)
        openPopup()
        onUi { app.popup.onScreen(true); app.popup.onKeys(true); app.popup.onFocusGained() }
        until("it has the focus for good") { !app.popup.isPresenting }
        app.popup.search.choose(EntryField.PASSWORD)
        onUi { app.popup.onFocusLost() }
        enterPin { app.phase }
        until("it waits for the focus") { app.popup.waiting != null }
        val own = checkNotNull(system.native)
        val other = StringSelection("other")
        system.setContents(other, other)

        desktop.onAway()

        assertTrue(runCatching { own.getTransferData(java.awt.datatransfer.DataFlavor.stringFlavor) }.isFailure)
        onUi { app.popup.onFocusGained() }
        Thread.sleep(300)
        assertEquals("other", system.text())
        assertFalse(app.popup.isVisible)
    }

    @Test
    fun `it doesn't wait for the UI thread`() {
        start()
        rememberPin()
        browser.copy(EntryField.PASSWORD)
        val [blocked, goOn] = CountDownLatch(1) to CountDownLatch(1)
        EventQueue.invokeLater { blocked.countDown(); goOn.await() }
        blocked.await()
        try {
            val away = thread(isDaemon = true) { desktop.onAway() }
            away.join(5_000)

            assertFalse(away.isAlive)
            assertEquals("", system.text())
            assertNull(browser.state.value.entry)
            assertFalse(card.pinCached.value)
        } finally {
            goOn.countDown()
        }
        assertNothingLeft()
    }

    @Test
    fun `the prompt of a sync goes, and the sync ends`() {
        start { app.setUpClone(isHostKnown = true) }
        val sync = checkNotNull(desktop.main).syncNow()
        until("the PIN is asked for") { card.prompt.value != null }

        desktop.onAway()

        until("the sync has ended") { sync.isCompleted }
        assertEquals(PinEntryCancelled.err(), sync.getCompleted())
        assertNothingLeft()
    }

    @Test
    fun `a sync from before that asks for the PIN afterwards doesn't get to, but a new one does`() {
        start { app.setUpClone(isHostKnown = true) }
        val [reached, goOn] = app.holdLogin()
        val main = checkNotNull(desktop.main)
        val sync = main.syncNow()
        reached.await()

        desktop.onAway()
        goOn.countDown()

        until("the sync has ended") { sync.isCompleted }
        assertEquals(PinEntryCancelled.err(), sync.getCompleted())
        assertNothingLeft()
        val _ = main.syncNow()
        until("the PIN is asked for") { card.prompt.value != null }
    }

    private companion object {
        const val ENTRY = "personal/example.com"
    }
}
