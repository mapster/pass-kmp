package no.rosbach.pass

import no.rosbach.pass.DesktopFixture.Companion.until
import no.rosbach.pass.app.AppState
import no.rosbach.pass.app.copy.EntryField
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.ClipboardBusy
import no.rosbach.pass.core.ok
import no.rosbach.pass.crypto.pin.Pin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.awt.EventQueue
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The popup with a test in the place of its window, for what takes only a moment there. No display is needed. */
@Timeout(30)
class PopupTest {
    @TempDir
    lateinit var directory: Path

    private class FakeClipboard : DesktopClipboard {
        @Volatile
        var copies = 0

        @Volatile
        var offers = 0

        override fun put(text: CharArray, secret: Boolean): Outcome<Unit, ClipboardBusy> = Unit.ok().also { copies++ }
        override fun clearOwn(): Outcome<Unit, ClipboardBusy> = Unit.ok()
        override fun hold() = Unit
        override fun offerAgain() = true.also { offers++ }
    }

    private val clipboard = FakeClipboard()
    private val app by lazy { DesktopFixture(directory, ::clipboard) }
    private val popup get() = app.popup

    @AfterEach
    fun close() = app.close()

    private fun onUi(block: () -> Unit) = EventQueue.invokeAndWait(block)

    /** Leaves the popup open, with the focus for good, and with the PIN remembered when [withPin]. */
    private fun open(withPin: Boolean = false) {
        app.setUp(listOf("personal/example.com"))
        val desktop = app.start(copiesNeedFocus = true)
        until("the app is ready") { desktop.state is AppState.Ready }
        show()
        if (!withPin) return
        choose()
        until("the PIN is asked for") { app.phase is QuickPhase.Pin }
        (app.phase as QuickPhase.Pin).prompt.submit(Pin("123456".toCharArray()))
        until("it is closed") { !popup.isVisible }
        onUi { leave() }
        show()
    }

    private fun show() {
        onUi { popup.show() }
        until("it is visible") { popup.isVisible }
        onUi { appear() }
        Thread.sleep(200)
    }

    private fun appear() {
        popup.onScreen(true)
        popup.onFocusGained()
    }

    private fun leave() {
        popup.onScreen(false)
        popup.onFocusLost()
    }

    private fun choose() {
        val search = popup.search
        until("the entry is found") { search.state.value.hits.isNotEmpty() }
        search.choose(EntryField.PASSWORD)
    }

    /** Lets the UI thread do what it has been asked to, also what that asks for. */
    private fun settle() = repeat(20) {
        Thread.sleep(5)
        onUi {}
    }

    @Test
    fun `asked for while it is hidden, it shows only once it is gone from the screen`() {
        open()
        onUi { popup.hide(); popup.show() }
        settle()
        assertFalse(popup.isVisible)

        onUi { popup.show() }
        settle()
        assertFalse(popup.isVisible)

        onUi { leave() }
        until("it is visible") { popup.isVisible }
    }

    @Test
    fun `a window that gets no focus is shown once more, and that is all`() {
        open()
        onUi { popup.hide(); leave(); popup.show() }
        until("it is visible") { popup.isVisible }
        onUi { popup.onScreen(true) }

        until("it is hidden") { !popup.isVisible }
        onUi { popup.onScreen(false) }
        until("it is visible again") { popup.isVisible }
        onUi { popup.onScreen(true) }
        Thread.sleep(1500)
        assertTrue(popup.isVisible)

        // Until someone asks.
        onUi { popup.show() }
        until("it is hidden") { !popup.isVisible }
    }

    @Test
    fun `asked for just before it hears that the focus is gone, it gets that back`() {
        open()
        onUi { popup.show() }
        onUi { popup.onFocusLost() }

        until("it is hidden") { !popup.isVisible }
        onUi { popup.onScreen(false) }
        until("it is visible again") { popup.isVisible }
        onUi { appear() }
        Thread.sleep(600)
        assertTrue(popup.isVisible)
    }

    @Test
    fun `asked for again while it has the focus, it stays where it is`() {
        open()
        onUi { popup.show() }
        repeat(40) {
            onUi { assertTrue(popup.isVisible) }
            Thread.sleep(10)
        }
    }

    @Test
    fun `a copy that ends just before it is asked for again doesn't close it`() {
        open(withPin = true)
        val copies = clipboard.copies
        until("the entry is found") { popup.search.state.value.hits.isNotEmpty() }
        onUi {
            // The popup hears about the copy on this thread, so not before the end of this block.
            popup.search.choose(EntryField.PASSWORD)
            until("it is copied") { clipboard.copies > copies && app.phase == QuickPhase.Searching }
            popup.show()
        }

        Thread.sleep(600)

        assertTrue(popup.isVisible)
        assertNull(popup.waiting)
    }

    @Test
    fun `a copy that ends while it comes back is offered when it has the focus, and closes it`() {
        open()
        val card = app.slowCard()
        choose()
        until("the PIN is asked for") { app.phase is QuickPhase.Pin }
        onUi { popup.onFocusLost() }
        // This leaves the PIN prompt and its copy.
        onUi { popup.show() }
        settle()
        assertFalse(popup.isVisible)
        (app.phase as QuickPhase.Pin).prompt.submit(Pin("123456".toCharArray()))
        card.countDown()
        until("it is copied") { clipboard.copies == 1 && app.phase == QuickPhase.Searching }
        settle()
        assertEquals(0, clipboard.offers)

        onUi { popup.onScreen(false) }
        until("it is visible") { popup.isVisible }
        assertNull(popup.waiting)
        onUi { appear() }

        assertEquals(1, clipboard.offers)
        until("it is closed") { !popup.isVisible }
    }

    @Test
    fun `asked for while a copy waits, it offers the text and stays open`() {
        open(withPin = true)
        val clearsAt = waitWithCopy()
        val offers = clipboard.offers

        onUi { popup.show() }
        settle()
        onUi { popup.onScreen(false) }
        until("it is visible") { popup.isVisible }
        assertEquals(offers, clipboard.offers)
        onUi { appear() }

        assertEquals(offers + 1, clipboard.offers)
        Thread.sleep(600)
        assertTrue(popup.isVisible)
        assertNull(popup.waiting)
        assertEquals(clearsAt, app.desktop.secrets?.clearsAt?.value)
        // Nothing is left to offer.
        onUi { popup.onFocusLost(); popup.onFocusGained() }
        assertEquals(offers + 1, clipboard.offers)
    }

    @Test
    fun `a copy that waits goes on waiting when it is asked for and gets no focus`() {
        open(withPin = true)
        val _ = waitWithCopy()

        onUi { popup.show() }
        until("it waits again", seconds = 15) {
            // The window does as it is told, but never gets the focus.
            onUi { popup.onScreen(popup.isVisible) }
            popup.waiting != null
        }

        assertTrue(popup.isVisible)
    }

    /** Copies while the focus is elsewhere, and returns when that will be cleared. */
    private fun waitWithCopy(): kotlin.time.Instant {
        val card = app.slowCard()
        choose()
        onUi { popup.onFocusLost() }
        card.countDown()
        until("the copy waits") { popup.waiting != null }
        return assertNotNull(app.desktop.secrets?.clearsAt?.value)
    }
}
