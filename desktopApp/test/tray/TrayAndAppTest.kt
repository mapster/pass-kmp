package no.rosbach.pass.tray

import no.rosbach.pass.AwtClipboard
import no.rosbach.pass.DesktopApp
import no.rosbach.pass.DesktopFixture
import no.rosbach.pass.DesktopFixture.Companion.until
import no.rosbach.pass.FakeAwtClipboard
import no.rosbach.pass.MainCopies
import no.rosbach.pass.app.AppState
import no.rosbach.pass.app.copy.EntryField
import no.rosbach.pass.app.notices.Notice
import no.rosbach.pass.app.notices.NoticeKind
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.core.errors.ClipboardBusy
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.ipc.Command
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.awt.EventQueue
import java.awt.datatransfer.StringSelection
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText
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

    /** The popup can't always show it, as when it is opened again before the copy is handed over. */
    @Test
    fun `a copy that may be old is told about as such, wherever the user is by then`() {
        for (copiesNeedFocus in listOf(false, true)) {
            DesktopFixture(directory.resolve("$copiesNeedFocus")) { AwtClipboard(FakeAwtClipboard()) }.use { app ->
                app.setUpClone(isHostKnown = true, entry = "password\n")
                lateinit var tray: FakeTray
                val desktop = app.start(copiesNeedFocus, createTray = { choose -> FakeTray(choose).also { tray = it } })
                until("the app is ready") { desktop.state is AppState.Ready }
                // So that the rename is recorded, but isn't in the files yet.
                app.paths.store.resolve(".git/index.lock").writeText("")
                val main = checkNotNull(desktop.main)
                main.browser.select(main.listing.value.names.single())
                main.browser.askRename()
                main.browser.confirmRename("personal/new")
                until("it is recorded") { main.changeNote.value != null }
                desktop.handle(Command.QUICK)
                until("the popup is open") { app.popup.isVisible }
                until("the entry is found") { app.popup.search.state.value.hits.isNotEmpty() }
                onUi { app.popup.onScreen(true); app.popup.onKeys(true); app.popup.onFocusGained() }
                until("it has the focus for good") { !app.popup.isPresenting }

                app.popup.search.choose(EntryField.PASSWORD)
                until("the PIN is asked for") { app.phase is QuickPhase.Pin }
                onUi { app.popup.onFocusLost() }
                (app.phase as QuickPhase.Pin).prompt.submit(Pin("123456".toCharArray()))
                if (copiesNeedFocus) {
                    until("it waits for the focus") { app.popup.waiting != null }
                    onUi { app.popup.show() }
                    onUi { app.popup.onScreen(false) }
                    until("it is visible again") { app.popup.isVisible }
                    onUi { app.popup.onScreen(true); app.popup.onKeys(true); app.popup.onFocusGained() }
                }

                until("it is told about") { tray.notices.any { it.kind == NoticeKind.COPIED } }
                val notice = tray.notices.first { it.kind == NoticeKind.COPIED }
                assertTrue("The copy from personal/new may be an old one." in notice.body, notice.body)
            }
        }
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
        until("it is unlocked") { browser.state.value.run { entry != null && phase == QuickPhase.Searching } }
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

    /** Copies the password in a main window that is open, but without the focus. The PIN is remembered after this. */
    private fun copyInMainWithoutFocus(): MainCopies {
        startReady(copiesNeedFocus = true)
        val main = checkNotNull(desktop.mainCopies)
        onUi { main.onOpened(hasFocus = false) }
        selectInMain().copy(EntryField.PASSWORD)
        enterPin()
        until("it waits for the focus") { main.waiting?.entry?.path == ENTRY }
        return main
    }

    @Test
    fun `a copy in the main window that waits for the focus is told about when it has been handed over`() {
        val main = copyInMainWithoutFocus()
        val other = StringSelection("other")
        system.setContents(other, other)
        Thread.sleep(200)
        assertEquals("other", system.text())
        assertFalse(checkNotNull(desktop.secrets).isHandedOver.value)
        assertEquals(emptyList(), copies)

        onUi { main.onFocusGained() }

        until("it is told about") { copies.singleOrNull()?.title == copied.title }
        assertEquals("password", system.text())
        assertTrue(checkNotNull(desktop.secrets).isHandedOver.value)
        assertNull(main.waiting)
    }

    @Test
    fun `when the main window loses the focus too soon, the copy still waits`() {
        val main = copyInMainWithoutFocus()
        onUi { main.onFocusGained(); main.onFocusLost() }
        Thread.sleep(300)

        assertEquals(emptyList(), copies)
        assertEquals(ENTRY, main.waiting?.entry?.path)
        onUi { main.onFocusGained() }
        until("it is told about") { copies.size == 1 }
    }

    @Test
    fun `when the clipboard is taken back every time, the main window says that the copy failed`() {
        val main = copyInMainWithoutFocus()
        val other = StringSelection("other")
        onUi { main.onFocusGained() }
        until("it has failed") {
            if (system.text() == "password") system.setContents(other, other)
            checkNotNull(desktop.main).browser.state.value.phase == QuickPhase.Failed(ClipboardBusy)
        }

        assertEquals("other", system.text())
        assertNull(desktop.secrets?.clearsAt?.value)
        assertNull(main.waiting)
        assertEquals(emptyList(), copies)
    }

    @Test
    fun `a newer copy in the popup ends one that waits in the main window`() {
        val main = copyInMainWithoutFocus()
        openPopup()
        onUi { app.popup.onScreen(true); app.popup.onKeys(true); app.popup.onFocusGained() }
        until("it has the focus for good") { !app.popup.isPresenting }
        app.popup.search.choose(EntryField.LOGIN)

        until("it is told about") { copies.size == 1 }
        assertNull(main.waiting)
        onUi { main.onFocusGained() }
        Thread.sleep(300)
        assertEquals("me", system.text())
        assertEquals(1, copies.size)
    }

    /** Copies the password in the popup, which then waits for the focus. The PIN is remembered after this. */
    private fun waitWithCopy() {
        startReady(copiesNeedFocus = true)
        openPopup()
        onUi { app.popup.onScreen(true); app.popup.onKeys(true); app.popup.onFocusGained() }
        until("it has the focus for good") { !app.popup.isPresenting }
        app.popup.search.choose(EntryField.PASSWORD)
        onUi { app.popup.onFocusLost() }
        enterPin()
        until("it waits for the focus") { app.popup.waiting != null }
    }

    @Test
    fun `a newer copy in the main window ends one that waits, which is never told about`() {
        waitWithCopy()

        selectInMain().copy(EntryField.LOGIN)
        until("the login is copied") { system.text() == "me" }

        until("the popup is closed") { !app.popup.isVisible }
        assertNull(app.popup.waiting)
        Thread.sleep(300)
        assertEquals("me", system.text())
        assertEquals(emptyList(), copies)
    }

    @Test
    fun `a click on the popup just after a newer copy doesn't say that the older one was copied`() {
        waitWithCopy()
        val browser = selectInMain()

        onUi {
            // The popup hears about that on this thread, so not before the end of this block.
            browser.copy(EntryField.LOGIN)
            until("the login is copied") { system.text() == "me" }
            app.popup.onFocusGained()
        }

        until("the popup is closed") { !app.popup.isVisible }
        Thread.sleep(300)
        assertEquals("me", system.text())
        assertEquals(emptyList(), copies)
    }

    @Test
    fun `a newer copy doesn't close a popup that was asked for again`() {
        waitWithCopy()
        onUi { app.popup.show() }

        selectInMain().copy(EntryField.LOGIN)
        until("the login is copied") { system.text() == "me" }
        onUi { app.popup.onScreen(false) }
        until("the popup is back") { app.popup.isVisible }
        onUi { app.popup.onScreen(true); app.popup.onKeys(true); app.popup.onFocusGained() }

        Thread.sleep(600)
        assertTrue(app.popup.isVisible)
        assertEquals("me", system.text())
        assertEquals(emptyList(), copies)
    }

    // PIN prompts.

    @Test
    fun `the popup says which entry a PIN is for that the main window asks for`() {
        startReady()
        openPopup()
        selectInMain().copy(EntryField.PASSWORD)
        until("the popup asks for the PIN") { app.phase is QuickPhase.Pin }

        assertEquals(ENTRY, (app.phase as QuickPhase.Pin).entry?.path)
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
        // Only then is it over. Until that, another one would just join it.
        until("it is told about") { syncs.size == 1 }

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
    fun `a sync from the tray is answered also when something unexpected goes wrong`() {
        startReady { app.setUpClone(isHostKnown = true) }
        app.cardFailure = IllegalStateException("test")
        tray.choose(TrayAction.SYNC)
        enterPin()
        until("it is told about") { syncs.singleOrNull()?.title == "Not synced" }

        // And it works again after that.
        app.cardFailure = null
        tray.choose(TrayAction.SYNC)
        enterPin()
        until("it is told about") { syncs.lastOrNull()?.title == "Synced" }
    }

    @Test
    fun `a sync that finds files changed outside the app is told about, and gets attention`() {
        startReady { app.setUpClone(isHostKnown = true) }
        app.paths.store.resolve("$ENTRY.gpg").deleteExisting()

        tray.choose(TrayAction.SYNC)

        until("it needs attention") { tray.status?.attention == true }
        until("it is told about") { syncs.isNotEmpty() }
        assertEquals("Sync needs you", syncs.first().title)
        assertContains(syncs.first().body, "changed outside the app")
        assertContains(syncs.first().body, "$ENTRY.gpg")
        assertContains(syncs.first().body, "${app.paths.store}")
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

    private companion object {
        const val ENTRY = "personal/example.com"
    }
}
