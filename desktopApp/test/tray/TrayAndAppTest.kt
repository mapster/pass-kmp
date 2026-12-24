package no.rosbach.pass.tray

import no.rosbach.pass.AwtClipboard
import no.rosbach.pass.DesktopApp
import no.rosbach.pass.DesktopFixture
import no.rosbach.pass.DesktopFixture.Companion.until
import no.rosbach.pass.FakeAwtClipboard
import no.rosbach.pass.app.AppState
import no.rosbach.pass.app.copy.EntryField
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.ipc.Command
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.awt.EventQueue
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the app does with its tray, with a test in the place of that. No display or bus is needed. */
@Timeout(30)
class TrayAndAppTest {
    @TempDir
    lateinit var directory: Path

    private class FakeTray(val choose: (TrayAction) -> Unit) : AppTray {
        @Volatile
        var status: TrayStatus? = null
        val notices = CopyOnWriteArrayList<Notice>()

        @Volatile
        var isClosed = false
        override fun show(status: TrayStatus) {
            this.status = status
        }

        override fun notify(notice: Notice) {
            notices += notice
        }

        override fun close() {
            isClosed = true
        }
    }

    private val system = FakeAwtClipboard()
    private val app by lazy { DesktopFixture(directory) { AwtClipboard(system) } }
    private lateinit var tray: FakeTray
    private val desktop get() = app.desktop
    private val copies get() = tray.notices.filter { it.kind == NoticeKind.COPIED }
    private val syncs get() = tray.notices.filter { it.kind == NoticeKind.SYNC }
    private val copied =
        Notice(NoticeKind.COPIED, "Copied personal/example.com", "Clears in 45 seconds", isBrief = true)

    @AfterEach
    fun close() = app.close()

    private fun startReady(copiesNeedFocus: Boolean = false, setUp: () -> Unit = { app.setUp(listOf(ENTRY)) }) {
        setUp()
        val _: DesktopApp = app.start(copiesNeedFocus, createTray = { choose -> FakeTray(choose).also { tray = it } })
        until("the app is ready") { desktop.state is AppState.Ready }
    }

    private fun onUi(block: () -> Unit) = EventQueue.invokeAndWait(block)

    private fun enterPin() {
        until("the PIN is asked for") { desktop.app.card.prompt.value != null || app.phase is QuickPhase.Pin }
        val prompt = desktop.app.card.prompt.value ?: (app.phase as QuickPhase.Pin).prompt
        prompt.submit(Pin("123456".toCharArray()))
    }

    private fun openPopup() {
        desktop.handle(Command.QUICK)
        until("the popup is open") { app.popup.isVisible }
        until("the entry is found") { app.popup.search.state.value.hits.isNotEmpty() }
    }

    private fun selectInMain() = checkNotNull(desktop.main).run {
        browser.select(listing.value.names.single())
        browser
    }

    // Copies.

    @Test
    fun `a copy from the popup is told about, of a login too`() {
        startReady()
        openPopup()
        app.popup.search.choose(EntryField.LOGIN)
        enterPin()
        until("it is told about") { copies == listOf(copied) }
    }

    @Test
    fun `a copy that waits for the focus is told about when it has been handed over`() {
        startReady(copiesNeedFocus = true)
        openPopup()
        onUi { app.popup.onScreen(true); app.popup.onKeys(true); app.popup.onFocusGained() }
        until("it has the focus for good") { !app.popup.isPresenting }
        app.popup.search.choose(EntryField.PASSWORD)
        onUi { app.popup.onFocusLost() }
        enterPin()
        until("it waits for the focus") { app.popup.waiting != null }
        Thread.sleep(200)
        assertEquals(emptyList(), copies)

        onUi { app.popup.onFocusGained() }

        until("it is told about") { copies.singleOrNull()?.title == copied.title }
    }

    @Test
    fun `a copy in the main window is told about, with the entry unlocked or not`() {
        startReady()
        val browser = selectInMain()
        browser.copy(EntryField.PASSWORD)
        enterPin()
        until("it is told about") { copies == listOf(copied) }

        browser.unlock()
        until("it is unlocked") { browser.state.value.entry != null }
        browser.copy(EntryField.LOGIN)
        until("that too") { copies == listOf(copied, copied) }
    }

    @Test
    fun `a copy in a main window without the focus isn't told about when others may not get it`() {
        startReady(copiesNeedFocus = true)
        selectInMain().copy(EntryField.PASSWORD)
        enterPin()
        until("it was copied") { desktop.secrets?.clearsAt?.value != null }
        Thread.sleep(300)
        assertEquals(emptyList(), copies)
    }

    // The menu.

    @Test
    fun `each action does what it says`() {
        startReady()
        tray.choose(TrayAction.QUICK)
        until("the popup is open") { app.popup.isVisible }
        assertFalse(desktop.isMainOpen)
        tray.choose(TrayAction.OPEN)
        until("the main window is open") { desktop.isMainOpen }

        app.popup.search.choose(EntryField.PASSWORD)
        enterPin()
        until("the tray knows of the PIN") { tray.status?.pinCached == true }
        tray.choose(TrayAction.FORGET_PIN)
        until("the PIN is forgotten") { tray.status?.pinCached == false }
        assertFalse(desktop.app.card.pinCached.value)

        tray.choose(TrayAction.QUIT)
        until("it is quitting") { desktop.isQuitting }
        assertTrue(desktop.close())
        assertTrue(tray.isClosed)
    }

    @Test
    fun `a sync from the tray opens the main window only when it asks for the PIN`() {
        startReady { app.setUpClone(isHostKnown = true) }
        tray.choose(TrayAction.SYNC)
        until("the main window is open") { desktop.isMainOpen }
        assertNotNull(desktop.app.card.prompt.value)
        enterPin()
        until("it is synced") { desktop.main?.syncState?.value?.lastSynced != null }

        onUi { desktop.closeMain() }
        val before = desktop.main?.syncState?.value?.lastSynced
        tray.choose(TrayAction.SYNC)
        until("it is synced again") { desktop.main?.syncState?.value?.lastSynced != before }
        until("it is told about") { syncs.size == 2 }
        assertFalse(desktop.isMainOpen)
        val [title, body] = syncs.first().let { it.title to it.body }
        assertEquals("Synced", title)
        assertEquals("Nothing had changed", body)
    }

    @Test
    fun `a sync from the tray tells about any error`() {
        startReady { app.setUpClone(isHostKnown = true) }
        tray.choose(TrayAction.SYNC)
        until("the PIN is asked for") { desktop.app.card.prompt.value != null }
        desktop.app.card.prompt.value?.cancel()
        until("it is told about") { syncs.map { it.title to it.body } == listOf("Not synced" to "No PIN was entered.") }

        app.removeCard()
        tray.choose(TrayAction.SYNC)
        enterPin()
        until("it is told about") { syncs.size == 2 }
        assertContains(syncs.last().body, "YubiKey")

        app.stopServer()
        tray.choose(TrayAction.SYNC)
        until("it is told about") { syncs.size == 3 }
        assertContains(syncs.last().body, "Can't reach")
    }

    @Test
    fun `a sync that nobody asked for says nothing about a missing network`() {
        startReady { app.setUpClone(isHostKnown = true) }
        app.stopServer()
        checkNotNull(desktop.main).syncNow()
        until("it has failed") { desktop.main?.syncState?.value?.lastError != null }
        Thread.sleep(200)
        assertEquals(emptyList(), syncs)
    }

    @Test
    fun `a sync from the tray opens the main window when the card waits for a touch`() {
        startReady { app.setUpClone(isHostKnown = true) }
        tray.choose(TrayAction.SYNC)
        until("the main window is open") { desktop.isMainOpen }
        onUi { desktop.closeMain() }
        val touch = app.waitForTouch()
        enterPin()

        until("the main window is open again") { desktop.isMainOpen }
        assertEquals(emptyList(), syncs)
        touch.countDown()
        until("it is told about") { syncs.singleOrNull()?.title == "Synced" }
    }

    @Test
    fun `a sync from the tray that isn't possible opens the main window`() {
        startReady()
        tray.choose(TrayAction.SYNC)
        until("the main window is open") { desktop.isMainOpen }
        until("it is told about") { syncs.singleOrNull()?.body?.contains("can't be synced") == true }
    }

    @Test
    fun `a sync that needs the user is told about, and gets attention`() {
        startReady { app.setUpClone(isHostKnown = false) }
        until("the status is there") { tray.status?.tooltip?.contains("PIN") == true }
        assertEquals(false, tray.status?.attention)

        tray.choose(TrayAction.SYNC)

        until("it needs attention") { tray.status?.attention == true }
        until("it is told about") { syncs.isNotEmpty() }
        Thread.sleep(200)
        // Those from the tray and from the state are the same, and the second takes the place of the first.
        val notice = syncs.distinct().single()
        assertEquals("Sync needs you", notice.title)
        assertContains(notice.body, "isn't known yet")
    }

    // Leaving the computer.

    @Test
    fun `when the user is away, the PIN is forgotten and nothing is shown decrypted`() {
        startReady()
        val browser = selectInMain()
        browser.unlock()
        enterPin()
        until("it is unlocked") { browser.state.value.entry != null }

        desktop.onAway()

        assertFalse(desktop.app.card.pinCached.value)
        assertNull(browser.state.value.entry)
    }

    private companion object {
        const val ENTRY = "personal/example.com"
    }
}
