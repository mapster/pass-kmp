package no.rosbach.pass

import no.rosbach.pass.DesktopFixture.Companion.until
import no.rosbach.pass.app.AppState
import no.rosbach.pass.app.copy.EntryField
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.ClipboardBusy
import no.rosbach.pass.crypto.pin.Pin
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.awt.EventQueue
import java.awt.datatransfer.DataFlavor
import java.nio.file.Path
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The popup with a test in the place of its window, for what takes only a moment there. No display is needed. */
@Timeout(30)
class PopupTest {
    @TempDir
    lateinit var directory: Path

    /** Counts what [clipboard] is asked for. */
    private class CountingClipboard(private val clipboard: DesktopClipboard) : DesktopClipboard by clipboard {
        @Volatile
        var copies = 0

        @Volatile
        var offers = 0

        override fun put(text: CharArray, secret: Boolean): Outcome<Unit, ClipboardBusy> =
            clipboard.put(text, secret).also { copies++ }

        /** How many times the popup has heard of a copy. */
        @Volatile
        var holds = 0

        override fun offerAgain() = clipboard.offerAgain().also { offers++ }
        override fun hold() = clipboard.hold().also { holds++ }
    }

    private val system = FakeAwtClipboard()
    private val clipboard = CountingClipboard(AwtClipboard(system))
    private val app by lazy { DesktopFixture(directory, ::clipboard) }
    private val popup get() = app.popup

    @AfterEach
    fun close() = app.close()

    private fun onUi(block: () -> Unit) = EventQueue.invokeAndWait(block)

    /** Leaves the popup open, with the focus for good, and with the PIN remembered when [withPin]. */
    private fun open(withPin: Boolean = false, clipboardSeconds: Int = 45) {
        app.setUp(listOf("personal/example.com"), clipboardSeconds = clipboardSeconds)
        val desktop = app.start(copiesNeedFocus = true)
        until("the app is ready") { desktop.state is AppState.Ready }
        show()
        if (!withPin) return
        choose()
        until("the PIN is asked for") { app.phase is QuickPhase.Pin }
        (app.phase as QuickPhase.Pin).prompt.submit(Pin("123456".toCharArray()))
        until("it is closed") { !popup.isVisible }
        // So that only a new copy puts something there.
        onUi { leave(); system.takenByAnother() }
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
        popup.onKeys(true)
    }

    private fun leave() {
        popup.onKeys(false)
        popup.onScreen(false)
        popup.onFocusLost()
    }

    private fun choose() {
        val search = popup.search
        until("the entry is found") { search.state.value.hits.isNotEmpty() }
        search.choose(EntryField.PASSWORD)
    }

    /** Copies, and waits until the popup knows. A text that is taken before that is gone, which is an error at once. */
    private fun copy() {
        val holds = clipboard.holds
        choose()
        until("it is copied") { system.text() == "password" && clipboard.holds > holds }
    }

    /** Lets the UI thread do what it has been asked to, also what that asks for. */
    private fun settle() = repeat(20) {
        Thread.sleep(5)
        onUi {}
    }

    @Test
    fun `asked for while it is hidden, it shows only once it is gone from the screen`() {
        open()
        val start = System.nanoTime()
        // After a second it is shown all the same, which a busy computer may take for the steps here.
        fun assertHidden() {
            val isVisible = popup.isVisible
            if (System.nanoTime() - start < 1_000_000_000) assertFalse(isVisible)
        }
        onUi { popup.hide(); popup.show() }
        settle()
        assertHidden()

        onUi { popup.show() }
        settle()
        assertHidden()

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

    @Test
    fun `a copy survives that the clipboard is taken before it hears that the focus is gone`() {
        open(withPin = true)
        val _ = waitWithCopy()
        system.takenByAnother()

        onUi { popup.show() }
        settle()
        onUi { popup.onScreen(false) }
        until("it is visible") { popup.isVisible }
        // The focus flickers when a window appears.
        onUi {
            appear()
            system.takenByAnother()
            popup.onFocusLost()
            popup.onFocusGained()
        }

        assertEquals("password", system.text())
        val own = checkNotNull(system.native)
        Thread.sleep(300)
        // Others have it now, so it is no longer kept.
        onUi { system.takenByAnother() }
        assertFails { own.getTransferData(DataFlavor.stringFlavor) }
    }

    @Test
    fun `a new copy survives that the clipboard is taken just after it`() {
        open(withPin = true)
        copy()
        onUi {
            assertTrue(popup.isVisible)
            system.takenByAnother()
            popup.onFocusLost()
            popup.onFocusGained()
        }

        assertEquals("password", system.text())
        until("it is closed") { !popup.isVisible }
    }

    /** As Sway does at times, without a focus event. Not before there is something to take. */
    private fun takeBack() {
        until("there is something on the clipboard") { system.native != null }
        onUi { system.takenByAnother() }
    }

    /** Asks for the popup while a copy waits, and leaves it just when it gets the focus and offers the text. */
    private fun showWithCopy() {
        val _ = waitWithCopy()
        system.takenByAnother()
        onUi { popup.show() }
        settle()
        onUi { popup.onScreen(false) }
        until("it is visible") { popup.isVisible }
        onUi { appear() }
    }

    @Test
    fun `a text that is taken back without a focus event is offered again`() {
        open(withPin = true)
        showWithCopy()

        repeat(3) { takeBack() }

        until("it is offered again") { system.text() == "password" }
        Thread.sleep(300)
        assertEquals("password", system.text())
        assertTrue(popup.isVisible)
        assertEquals(QuickPhase.Searching, app.phase)
    }

    @Test
    fun `a text that is taken back every time is a copy that failed`() {
        open(withPin = true)
        showWithCopy()
        val offers = clipboard.offers

        repeat(4) { takeBack() }

        until("it says so") { app.phase == QuickPhase.Failed(ClipboardBusy) }
        assertEquals(offers + 3, clipboard.offers)
        assertTrue(popup.isVisible)
        assertNull(app.desktop.secrets?.clearsAt?.value)
        assertEquals(null, system.native)
        // Nothing is left to offer.
        onUi { popup.onFocusLost(); popup.onFocusGained() }
        assertEquals(offers + 3, clipboard.offers)
    }

    @Test
    fun `a new copy that is taken back is offered again, and then closes it`() {
        open(withPin = true)
        val offers = clipboard.offers
        copy()
        takeBack()

        until("it is closed") { !popup.isVisible }

        assertEquals("password", system.text())
        assertEquals(offers + 1, clipboard.offers)
    }

    @Test
    fun `a new copy that is taken back every time doesn't close it, and can be tried again`() {
        open(withPin = true)
        copy()

        repeat(4) { takeBack() }

        until("it says so") { app.phase == QuickPhase.Failed(ClipboardBusy) }
        assertTrue(popup.isVisible)
        popup.search.choose(EntryField.PASSWORD)
        until("it is closed") { !popup.isVisible }
        assertEquals("password", system.text())
    }

    @Test
    fun `a text whose time runs out while it is handed over isn't offered again, and nothing failed`() {
        open(withPin = true)
        showWithCopy()
        val offers = clipboard.offers

        onUi {
            system.takenByAnother()
            app.desktop.secrets?.clearNow()
        }
        Thread.sleep(600)

        assertEquals(offers, clipboard.offers)
        assertEquals(null, system.native)
        assertEquals(QuickPhase.Searching, app.phase)
    }

    @Test
    fun `a copy that waits is wiped when its time runs out, also when another program has the clipboard`() {
        open(withPin = true, clipboardSeconds = 5)
        val _ = waitWithCopy()
        val own = checkNotNull(system.native)
        system.takenByAnother()
        assertEquals("password", own.getTransferData(DataFlavor.stringFlavor))

        until("it is closed") { !popup.isVisible }

        assertFails { own.getTransferData(DataFlavor.stringFlavor) }
    }

    @Test
    fun `a copy that waits is wiped when it is closed`() {
        open(withPin = true)
        val _ = waitWithCopy()
        val own = checkNotNull(system.native)
        system.takenByAnother()

        onUi { popup.hide() }

        assertFails { own.getTransferData(DataFlavor.stringFlavor) }
    }

    /** Copies from an entry whose rename is recorded but isn't in the files yet. */
    private fun copyOld(copiesNeedFocus: Boolean) {
        app.setUpClone(isHostKnown = true, entry = "password\n")
        val desktop = app.start(copiesNeedFocus = copiesNeedFocus)
        until("the app is ready") { desktop.state is AppState.Ready }
        app.paths.store.resolve(".git/index.lock").writeText("")
        val main = checkNotNull(desktop.main)
        main.browser.select(main.listing.value.names.single())
        main.browser.askRename()
        main.browser.confirmRename("personal/new")
        until("it is recorded") { main.changeNote.value != null }
        show()
        choose()
        until("the PIN is asked for") { app.phase is QuickPhase.Pin }
        (app.phase as QuickPhase.Pin).prompt.submit(Pin("123456".toCharArray()))
        until("it is copied") { popup.search.state.value.outdated != null }
        assertEquals("password", system.text())
    }

    @Test
    fun `a copy that may be old stays open to say so, until the user goes elsewhere`() {
        copyOld(copiesNeedFocus = false)
        Thread.sleep(600)
        assertTrue(popup.isVisible)

        onUi { popup.onFocusLost() }
        until("it is closed") { !popup.isVisible }
    }

    @Test
    fun `under Sway, such a copy is handed over, and it stays open too`() {
        copyOld(copiesNeedFocus = true)
        Thread.sleep(600)
        assertTrue(popup.isVisible)
        assertNull(popup.waiting)
        // Nothing is left to offer.
        val offers = clipboard.offers
        onUi { popup.onFocusLost(); popup.onFocusGained() }
        assertEquals(offers, clipboard.offers)

        onUi { popup.onFocusLost() }
        until("it is closed") { !popup.isVisible }
    }

    @Test
    fun `a window that has the focus but gets no keys is shown again, and then replaced`() {
        open()
        onUi { popup.hide(); leave(); popup.show() }
        repeat(2) { round ->
            until("it is visible in round $round") { popup.isVisible }
            assertEquals(0, popup.replacements)
            onUi { popup.onScreen(true); popup.onFocusGained() }
            until("it is hidden in round $round") { !popup.isVisible }
            onUi { popup.onScreen(false) }
        }

        until("there is another one") { popup.isVisible && popup.replacements == 1 }
        onUi { appear() }
        Thread.sleep(600)
        assertTrue(popup.isVisible)
        assertEquals(1, popup.replacements)
    }

    @Test
    fun `keys that are gone for a moment are no reason to show it again`() {
        open()
        onUi { popup.show(); popup.onKeys(false) }
        Thread.sleep(50)
        onUi { popup.onKeys(true) }
        repeat(40) {
            onUi { assertTrue(popup.isVisible) }
            Thread.sleep(10)
        }
    }

    @Test
    fun `asked for again after a window that never got on the screen, it tries again`() {
        open()
        onUi { popup.hide(); leave(); popup.show() }
        until("it is visible") { popup.isVisible }

        // Longer than it waits for that, twice.
        Thread.sleep(11_000)
        assertTrue(popup.isVisible)
        onUi { popup.onScreen(true) }

        onUi { popup.show() }

        Thread.sleep(300)
        assertFalse(popup.isVisible)
        onUi { popup.onScreen(false) }
        until("it is visible again") { popup.isVisible }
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
