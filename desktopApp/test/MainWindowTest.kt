package no.rosbach.pass

import no.rosbach.pass.DesktopFixture.Companion.hasFocus
import no.rosbach.pass.DesktopFixture.Companion.key
import no.rosbach.pass.DesktopFixture.Companion.run
import no.rosbach.pass.DesktopFixture.Companion.type
import no.rosbach.pass.DesktopFixture.Companion.until
import no.rosbach.pass.app.copy.EntryField
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.ipc.Command
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.awt.EventQueue
import java.awt.Frame
import java.awt.event.WindowEvent
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The whole app in a private session, with keys from `xdotool`. */
@Tag("sway")
@Timeout(50)
class MainWindowTest {
    @TempDir
    lateinit var directory: Path

    private val app by lazy { DesktopFixture(directory, ::AwtClipboard) }
    private val browser get() = checkNotNull(app.desktop.main).browser
    private val window get() = Frame.getFrames().single { it.title == "pass" && it.isDisplayable }

    @BeforeEach
    fun start() {
        assumeTrue(System.getenv("PASSKMP_UI_SESSION") == "1")
        app.setUp(listOf("personal/example.com"))
        app.startWithWindows()
    }

    @AfterEach
    fun stop() {
        if (System.getenv("PASSKMP_UI_SESSION") == "1") app.close()
    }

    private fun open() {
        app.send(Command.OPEN)
        until("the main window has the focus") { hasFocus("pass") }
    }

    private fun send(event: Int) = EventQueue.invokeAndWait { window.dispatchEvent(WindowEvent(window, event)) }

    private fun unlock() {
        browser.select(app.desktop.main!!.listing.value.names.single())
        browser.unlock()
        until("the PIN is asked for") { browser.state.value.phase is QuickPhase.Pin }
        (browser.state.value.phase as QuickPhase.Pin).prompt.submit(Pin("123456".toCharArray()))
        until("it is unlocked") { browser.state.value.entry != null }
    }

    @Test
    fun `closing it clears the entry, and the app goes on`() {
        open()
        unlock()

        send(WindowEvent.WINDOW_CLOSING)

        assertNull(browser.state.value.entry)
        until("it is closed") { Frame.getFrames().none { it.title == "pass" && it.isDisplayable } }
        app.quick()
        key("Escape")
        until("the popup is closed") { !app.popup.isVisible }
        open()
        assertNull(browser.state.value.entry)
    }

    /** Sway can't minimise a window, so this is only the event. */
    @Test
    fun `minimising it clears the entry`() {
        open()
        unlock()

        send(WindowEvent.WINDOW_ICONIFIED)

        assertNull(browser.state.value.entry)
        assertNotNull(browser.state.value.selected)
    }

    private fun paste() = run("wl-paste", "--no-newline")

    /** Copies the password, and has another window take the focus before that is on the clipboard. */
    private fun copyWhileAway(block: () -> Unit) {
        val older = ProcessBuilder("wl-copy", "other").redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        assertTrue(older.waitFor(3, TimeUnit.SECONDS))
        open()
        browser.select(app.desktop.main!!.listing.value.names.single())
        val card = app.slowCard()
        browser.copy(EntryField.PASSWORD)
        until("the PIN is asked for") { browser.state.value.phase is QuickPhase.Pin }
        (browser.state.value.phase as QuickPhase.Pin).prompt.submit(Pin("123456".toCharArray()))
        val other = ProcessBuilder("foot", "--app-id=other", "sleep", "60")
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            until("the other window has the focus") { !hasFocus("pass") }
            Thread.sleep(300)
            card.countDown()
            until("it is copied") { app.desktop.secrets?.clearsAt?.value != null }
            Thread.sleep(500)
            block()
        } finally {
            other.destroyForcibly().waitFor()
        }
    }

    @Test
    fun `what is copied while the focus is elsewhere is handed over when it comes back`() = copyWhileAway {
        assertEquals("other", paste())
        assertNotNull(app.desktop.mainCopies?.waiting)
        assertEquals(false, app.desktop.secrets?.isHandedOver?.value)

        val _ = run("swaymsg", "[title=\"^pass$\"] focus")
        until("the main window has the focus") { hasFocus("pass") }

        until("it can be pasted") { paste() == "password" }
        until("the window says so") { app.desktop.secrets?.isHandedOver?.value == true }
        assertNull(app.desktop.mainCopies?.waiting)
        Thread.sleep(500)
        assertEquals("password", paste())
    }

    @Test
    fun `it takes typing, also when it was asked for again`() {
        open()
        app.send(Command.OPEN)
        Thread.sleep(300)

        type("xyz")

        until("nothing is found") { browser.state.value.hits.isEmpty() }
    }

    @Test
    fun `it fills the room that it gets`() {
        open()
        until("it fills the screen") { window.width == 1280 && window.height == 800 }
        val other = ProcessBuilder("foot", "sleep", "60")
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            until("it has half the screen") { window.width == 640 }
        } finally {
            other.destroyForcibly().waitFor()
        }
    }

    @Test
    fun `the app goes on without any window`() {
        open()
        EventQueue.invokeAndWait { app.desktop.onPopupFailed(IllegalStateException("test")) }
        send(WindowEvent.WINDOW_CLOSING)
        until("no window is left") { Frame.getFrames().none { it.isDisplayable } }
        Thread.sleep(300)

        assertEquals(false, app.isWindowsGone)
        // It is made anew.
        app.quick()
    }

    @Test
    fun `Ctrl+Q ends the app`() {
        open()

        key("ctrl+q")

        until("the windows are gone") { app.isWindowsGone }
        assertEquals(true, app.desktop.isQuitting)
    }
}
