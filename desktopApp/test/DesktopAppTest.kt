package no.rosbach.pass

import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import no.rosbach.pass.DesktopFixture.Companion.until
import no.rosbach.pass.app.AppState
import no.rosbach.pass.app.copy.EntryField
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.AppFileUnusable
import no.rosbach.pass.core.errors.ClipboardBusy
import no.rosbach.pass.core.ok
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.ipc.Command
import no.rosbach.pass.tray.TrayAction
import no.rosbach.pass.ui.StartAtLogin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** Without windows: what the app decides to show, and how it ends. No display is needed. */
@Timeout(30)
class DesktopAppTest {
    @TempDir
    lateinit var directory: Path

    private class FakeClipboard : DesktopClipboard {
        @Volatile
        var text: String? = null
        override fun put(text: CharArray, secret: Boolean): Outcome<Unit, ClipboardBusy> =
            Unit.ok().also { this.text = text.concatToString() }

        override fun clearOwn(): Outcome<Unit, ClipboardBusy> = Unit.ok().also { text = null }
        override val hasText get() = text != null
        override fun hold() = Unit
        override fun release() = Unit
        override fun offerAgain() = text != null
    }

    private val clipboard = FakeClipboard()
    private val app by lazy { DesktopFixture(directory, ::clipboard) }

    @AfterEach
    fun close() = app.close()

    private fun startReady(copiesNeedFocus: Boolean = false): DesktopApp {
        app.setUp(listOf("personal/example.com"))
        return app.start(copiesNeedFocus).also { until("the app is ready") { it.state is AppState.Ready } }
    }

    /** Waits until it is open, as that stops a copy. */
    private fun openPopup() {
        app.desktop.handle(Command.QUICK)
        until("the popup is open") { app.popup.isVisible }
    }

    /** Starts to copy, and gives the PIN. */
    private fun choose() {
        val search = app.popup.search
        until("the entry is found") { search.state.value.hits.isNotEmpty() }
        search.choose(EntryField.PASSWORD)
        until("the PIN is asked for") { app.phase is QuickPhase.Pin }
        (app.phase as QuickPhase.Pin).prompt.submit(Pin("123456".toCharArray()))
    }

    @Test
    fun `quick opens the popup, and open the main window`() {
        val desktop = startReady()
        assertFalse(app.popup.isVisible || desktop.isMainOpen)

        app.send(Command.QUICK)
        until("the popup is open") { app.popup.isVisible }
        assertFalse(desktop.isMainOpen)
        app.send(Command.OPEN)
        until("the main window is open") { desktop.isMainOpen }
    }

    @Test
    fun `start at login is handled off the caller's thread, one at a time, and finished without the caller`() {
        val threads = CopyOnWriteArrayList<Thread>()
        val [begun, goOn] = CountDownLatch(1) to CountDownLatch(1)
        val autostart = object : Autostart {
            @Volatile
            var isSet = false

            override fun isOn(): Boolean {
                threads += Thread.currentThread()
                return isSet
            }

            override fun set(on: Boolean): Outcome<Unit, AppFileUnusable> {
                threads += Thread.currentThread()
                begun.countDown()
                goOn.await()
                isSet = on
                return Unit.ok()
            }
        }
        val switch = assertIs<StartAtLogin.Switch>(app.start(autostart = autostart).startAtLogin)
        runBlocking {
            val setting = launch { val _ = switch.set(true) }
            yield()
            assertTrue(begun.await(5, TimeUnit.SECONDS))
            setting.cancelAndJoin()
            val reading = async { switch.isOn() }
            yield()
            assertFalse(reading.isCompleted)
            goOn.countDown()
            assertEquals(true, reading.await())
        }
        assertEquals(2, threads.size)
        assertFalse(Thread.currentThread() in threads)
    }

    @Test
    fun `start at login is a line for the config under Sway`() {
        assertEquals(StartAtLogin.InSwayConfig, app.start(isSway = true).startAtLogin)
    }

    @Test
    fun `without a way to start at login, the settings get none`() = assertNull(app.start().startAtLogin)

    @Test
    fun `quick while the app starts opens the popup once it is ready`() {
        app.setUp(listOf("personal/example.com"))
        val desktop = app.start()
        desktop.handle(Command.QUICK)

        until("the popup is open") { desktop.popup?.isVisible == true }

        assertFalse(desktop.isMainOpen)
    }

    @Test
    fun `quick opens the main window when there is no store yet`() {
        val desktop = app.start()
        desktop.handle(Command.QUICK)

        until("the main window is open") { desktop.isMainOpen }

        assertIs<AppState.SettingUp>(desktop.state)
        assertTrue(desktop.secrets != null)
        assertNull(desktop.popup)
    }

    @Test
    fun `quick opens the main window when the app can't start`() {
        app.paths.root.createDirectories()
        app.paths.settings.writeText("not settings")
        val desktop = app.start()
        desktop.handle(Command.QUICK)

        until("the main window is open") { desktop.isMainOpen }

        assertIs<AppState.Broken>(desktop.state)
    }

    @Test
    fun `the popup closes after a copy, which closing the app clears`() {
        val desktop = startReady()
        openPopup()
        choose()
        until("the popup is closed") { app.popup.showings == 1 && !app.popup.isVisible }
        assertEquals("password", clipboard.text)
        assertTrue(desktop.app.card.pinCached.value)

        assertTrue(desktop.close())

        assertNull(clipboard.text)
        assertFalse(desktop.app.card.pinCached.value)
        assertFalse(app.socket.exists())
    }

    @Test
    fun `closing in a hurry clears the clipboard and the PIN too`() {
        val desktop = startReady()
        openPopup()
        choose()
        until("it was copied") { clipboard.text != null }

        assertTrue(desktop.closeInHurry())

        assertNull(clipboard.text)
        assertFalse(desktop.app.card.pinCached.value)
    }

    /** With what the tray calls. */
    private fun startWithTray(): Pair<DesktopApp, (TrayAction) -> Unit> {
        lateinit var choose: (TrayAction) -> Unit
        app.setUp(listOf("personal/example.com"))
        val desktop = app.start(createTray = { onAction -> null.also { choose = onAction } })
        until("the app is ready") { desktop.state is AppState.Ready }
        return desktop to choose
    }

    /** Waits for what was sent to the UI thread before this. */
    private fun awaitUi() = java.awt.EventQueue.invokeAndWait {}

    @Test
    fun `quitting from the tray opens the main window when there is a draft, and else just quits`() {
        val [desktop, choose] = startWithTray()
        val editor = checkNotNull(desktop.main).editor
        assertTrue(editor.create("personal"))
        editor.change { it.copy(login = "me") }

        choose(TrayAction.QUIT)

        until("the main window is open") { desktop.isMainOpen }
        assertTrue(desktop.isQuitWanted)
        assertFalse(desktop.isQuitting)
        java.awt.EventQueue.invokeAndWait { desktop.closeMain() }
        assertFalse(desktop.isQuitWanted, "that is no yes")
        editor.discard()
        choose(TrayAction.QUIT)
        until("it quits") { desktop.isQuitting }
    }

    @Test
    fun `while the main window is open, it decides about any draft, as its fields may be ahead of that`() {
        val [desktop, choose] = startWithTray()
        assertTrue(checkNotNull(desktop.main).editor.create("personal"))
        desktop.handle(Command.OPEN)
        until("the main window is open") { desktop.isMainOpen }

        choose(TrayAction.QUIT)

        until("it is asked, or it quits") { desktop.isQuitWanted || desktop.isQuitting }
        assertFalse(desktop.isQuitting)
    }

    @Test
    fun `a second Quit only quits when the main window failed to ask`() {
        val [desktop, choose] = startWithTray()
        val editor = checkNotNull(desktop.main).editor
        assertTrue(editor.create("personal"))
        editor.change { it.copy(login = "me") }
        fun assertAsks() {
            choose(TrayAction.QUIT)
            until("the main window asks") { desktop.isQuitWanted && desktop.isMainOpen }
            assertFalse(desktop.isQuitting)
        }

        fun fail() {
            desktop.onMainFailed(IllegalStateException())
            until("the main window is gone") { !desktop.isMainOpen }
            // One failure can be told about more than once.
            desktop.onMainFailed(IllegalStateException())
            awaitUi()
        }

        assertAsks()
        assertAsks()
        awaitUi()
        assertFalse(desktop.isQuitting)
        fail()
        // It works again.
        desktop.handle(Command.OPEN)
        until("the main window is open") { desktop.isMainOpen }
        java.awt.EventQueue.invokeAndWait { desktop.closeMain() }
        assertAsks()
        fail()
        assertFalse(desktop.isQuitting)

        choose(TrayAction.QUIT)

        until("it quits") { desktop.isQuitting || desktop.isQuitWanted }
        assertTrue(desktop.isQuitting)
        assertTrue(desktop.close())
        assertNull(editor.state.value)
    }

    @Test
    fun `closing wipes the draft`() {
        val desktop = startReady()
        val editor = checkNotNull(desktop.main).editor
        assertTrue(editor.create("personal"))

        assertTrue(desktop.close())

        assertNull(editor.state.value)
        assertFalse(editor.create(null))
    }

    @Test
    fun `closing in a hurry leaves a card alone that got no PIN`() {
        val desktop = startReady()

        assertTrue(desktop.closeInHurry())

        assertEquals(0, app.cardUses)
    }

    @Test
    fun `closing doesn't wait for a card that never answers`() {
        val desktop = startReady()
        val card = app.slowCard()
        choose()
        Thread.sleep(100)

        val time = measureTime { assertTrue(desktop.close()) }

        assertTrue(time < DesktopApp.CLOSING_TIME, "It took $time")
        assertTrue(time > 1.seconds, "It took only $time, so nothing was going on")
        card.countDown()
    }

    @Test
    fun `hiding the popup stops the copy`() {
        startReady()
        openPopup()
        val card = app.slowCard()
        choose()

        java.awt.EventQueue.invokeAndWait { app.popup.hide() }
        card.countDown()

        assertEquals(QuickPhase.Searching, app.phase)
        Thread.sleep(200)
        assertNull(clipboard.text)
    }

    @Test
    fun `it runs without the socket when that can't be made`() {
        app.socket.resolve("in the way").createDirectories()

        startReady()

        openPopup()
    }

    /** Has the app rename its entry while that has to wait, and quit. The latch lets the rename go on. */
    private fun quitDuringRename(): Triple<DesktopApp, CountDownLatch, () -> Unit> {
        lateinit var choose: (TrayAction) -> Unit
        app.setUpClone(isHostKnown = true)
        val desktop = app.start(createTray = { onAction -> null.also { choose = onAction } })
        until("the app is ready") { desktop.state is AppState.Ready }
        val main = checkNotNull(desktop.main)
        val held = app.holdChanges()
        main.browser.select(main.listing.value.names.single())
        main.browser.askRename()
        main.browser.confirmRename("work/new")
        val quit = { choose(TrayAction.QUIT) }
        repeat(2) { quit() }
        awaitUi()
        Thread.sleep(200)
        assertFalse(desktop.isQuitting, "the change isn't made yet")
        return Triple(desktop, held, quit)
    }

    @Test
    fun `quitting waits for a rename that the user has said yes to`() {
        val [desktop, held] = quitDuringRename()

        held.countDown()

        until("it quits") { desktop.isQuitting }
        assertEquals(listOf("work/new"), checkNotNull(desktop.main).listing.value.names.map { it.path })
        assertFalse(desktop.isMainOpen)
    }

    @Test
    fun `when that fails, the app goes on and the main window says so`() {
        val [desktop, held, quit] = quitDuringRename()
        app.paths.store.resolve("personal/example.com.gpg").writeText("changed")

        held.countDown()

        until("the main window is open") { desktop.isMainOpen }
        assertFalse(desktop.isQuitting)
        val browser = checkNotNull(desktop.main).browser
        assertTrue(browser.changing.value != null || browser.failedChange.value != null)
        quit()
        until("it quits") { desktop.isQuitting }
    }

    @Test
    fun `quitting that waits asks about a draft that was begun meanwhile`() {
        val [desktop, held] = quitDuringRename()
        val editor = checkNotNull(desktop.main).editor
        assertTrue(editor.create("personal"))
        editor.change { it.copy(login = "me") }

        held.countDown()

        until("it asks") { desktop.isQuitWanted }
        assertFalse(desktop.isQuitting)
    }
}
