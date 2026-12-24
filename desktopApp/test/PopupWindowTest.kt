package no.rosbach.pass

import no.rosbach.pass.DesktopFixture.Companion.hasFocus
import no.rosbach.pass.DesktopFixture.Companion.key
import no.rosbach.pass.DesktopFixture.Companion.run
import no.rosbach.pass.DesktopFixture.Companion.type
import no.rosbach.pass.DesktopFixture.Companion.until
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.ipc.Command
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.awt.Component
import java.awt.Container
import java.awt.EventQueue
import java.awt.Frame
import java.awt.Window
import java.nio.file.Path
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The whole app in a private session, with keys from `xdotool`. */
@Tag("sway")
@Timeout(50)
class PopupWindowTest {
    @TempDir
    lateinit var directory: Path

    private val app by lazy { DesktopFixture(directory) { TakenClipboard(AwtClipboard()) } }
    private val processes = mutableListOf<Process>()

    /** Eight letters each, without the same one twice. */
    private val words = List(10) { ('a'..'z').shuffled(Random(it)).take(8).joinToString("") }

    @BeforeEach
    fun checkSession() = assumeTrue(System.getenv("PASSKMP_UI_SESSION") == "1")

    @AfterEach
    fun stop() {
        processes.forEach { it.destroyForcibly().waitFor() }
        if (System.getenv("PASSKMP_UI_SESSION") == "1") app.close()
    }

    private fun start(clipboardSeconds: Int = 45) {
        app.setUp(words.map { "test/$it" } + "personal/example.com", clipboardSeconds = clipboardSeconds)
        app.startWithWindows()
    }

    /** Whether exactly [word] is searched for. One letter less would mark one less in the name. */
    private fun isFound(word: String): Boolean {
        val hit = app.popup.search.state.value.hits.singleOrNull() ?: return false
        return hit.name.path == "test/$word" && hit.matched.size == word.length
    }

    /** A Wayland program that takes the focus. */
    private fun openOtherWindow() {
        val process = ProcessBuilder("foot", "--app-id=other", "sleep", "60")
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        processes += process
        until("the other window has the focus") { focusedApp() == "other" }
    }

    /** The app ID of the Wayland window that has the focus. */
    private fun focusedApp(): String? =
        Regex(""""app_id": "([^"]*)"""").find(focusedNode())?.groupValues?.get(1)

    private fun focusedNode(): String {
        val tree = run("swaymsg", "-t", "get_tree", "-r")
        val focused = tree.indexOf("\"focused\": true").takeIf { it >= 0 } ?: return ""
        // The properties of a window follow, and no other node comes before them.
        return tree.substring(focused, minOf(focused + 2000, tree.length))
    }

    private fun focus(criteria: String) {
        val _ = run("swaymsg", "[$criteria] focus")
    }

    private fun paste() = run("wl-paste", "--no-newline")

    /** So that what is pasted later can't be from an earlier copy of ours. wl-copy stays in the background. */
    private fun copyElsewhere() {
        val process = ProcessBuilder("wl-copy", "other")
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD).start()
        assertTrue(process.waitFor(3, TimeUnit.SECONDS))
        assertEquals("other", paste())
    }

    private fun enterPin() {
        until("the PIN is asked for") { app.phase is QuickPhase.Pin }
        type("123456")
        key("Return")
    }

    @Test
    fun `the popup takes typing every time it is shown`() {
        start()
        for ([i, word] in words.withIndex()) {
            if (i == 0) {
                app.quick()
            } else {
                app.send(Command.QUICK)
                until("the popup has the focus") { hasFocus("passkmp-quick") }
            }
            // At once, as someone does who knows the key. For the first time, see [DesktopFixture.quick].
            type(word)
            until("$word is found in round $i") { isFound(word) }
            println("Round $i: first frame after ${app.popup.firstFrameAfter}")
            key("Escape")
            until("it is closed") { !app.popup.isVisible && !hasFocus("passkmp-quick") }
        }
    }

    @Test
    fun `Esc closes it`() {
        start()
        app.quick()

        key("Escape")

        until("it is closed") { !app.popup.isVisible && !hasFocus("passkmp-quick") }
    }

    @Test
    fun `it closes when another window takes the focus`() {
        start()
        app.quick()

        openOtherWindow()

        until("it is closed") { !app.popup.isVisible }
    }

    @Test
    fun `not while the PIN is asked for`() {
        start()
        app.quick()
        key("Return")
        until("the PIN is asked for") { app.phase is QuickPhase.Pin }
        type("123")

        openOtherWindow()
        Thread.sleep(600)

        assertTrue(app.popup.isVisible)
        // Asked for again, it comes back with the focus, and what was typed of the PIN is still there.
        app.quick()
        type("456")
        key("Return")
        until("it was copied") { !app.popup.isVisible }
        assertEquals("password", paste())
    }

    @Test
    fun `what was typed of a PIN is gone after the computer slept`() {
        start()
        app.quick()
        key("Return")
        until("the PIN is asked for") { app.phase is QuickPhase.Pin }
        type("123")

        app.desktop.onAway()
        until("it is closed") { !app.popup.isVisible }

        assertEquals(QuickPhase.Searching, app.phase)
        app.quick()
        assertEquals(QuickPhase.Searching, app.phase)
        key("Return")
        // With the rest of the old one in the field, this would be a wrong PIN.
        enterPin()
        until("it was copied") { !app.popup.isVisible }
        assertEquals("password", paste())
    }

    @Test
    fun `a password reaches Wayland programs, and then it closes`() {
        start()
        app.quick()
        key("Return")
        enterPin()
        until("it is closed") { !app.popup.isVisible }
        assertEquals("password", paste())

        repeat(5) { round ->
            copyElsewhere()
            app.quick()
            key("Return")
            until("it is closed") { !app.popup.isVisible }
            assertEquals("password", paste(), "Round $round")
        }

        app.close()
        assertEquals("", paste())
    }

    @Test
    fun `what is copied while the focus is elsewhere is copied again when it comes back`() {
        start()
        copyElsewhere()
        app.quick()
        val card = app.slowCard()
        key("Return")
        enterPin()
        openOtherWindow()
        card.countDown()

        until("the copy waits") { app.popup.waiting != null }
        Thread.sleep(500)
        assertTrue(app.popup.isVisible)
        assertEquals("other", paste())

        focus("title=\"passkmp-quick\"")
        until("it is closed") { !app.popup.isVisible }
        assertEquals("password", paste())
    }

    @Test
    fun `a copy that waits for the focus is cleared in time, and it closes`() {
        start(clipboardSeconds = 5)
        app.quick()
        val card = app.slowCard()
        key("Return")
        enterPin()
        openOtherWindow()
        card.countDown()
        until("the copy waits") { app.popup.waiting != null }
        assertNotNull(app.desktop.secrets?.clearsAt?.value)

        until("it is closed") { !app.popup.isVisible }

        assertEquals(null, app.desktop.secrets?.clearsAt?.value)
    }

    @Test
    fun `asking for it while it is about to close keeps it open`() {
        start()
        app.quick()
        openOtherWindow()
        Thread.sleep(200)

        // Twice at once, as a key that is held down can do. The second comes before the window is back.
        app.quick(times = 2) {
            EventQueue.invokeAndWait { repeat(2) { app.popup.show() } }
        }
        Thread.sleep(600)

        assertTrue(app.popup.isVisible)
        assertIs<QuickPhase.Searching>(app.phase)
        type(words[0])
        until("${words[0]} is found") { isFound(words[0]) }
        assertNull(app.popup.waiting)
    }

    /** Asks for it [delay] ms after [close], which is run on the UI thread, and types. Null is in the same event. */
    private fun askAfterClosing(delay: Long?, word: String, close: () -> Unit) {
        if (delay == null) {
            app.ask { close(); app.popup.show() }
        } else {
            EventQueue.invokeAndWait(close)
            Thread.sleep(delay)
            app.ask { app.popup.show() }
        }
        type(word)
        until("$word is found when asked for after $delay ms") { isFound(word) }
    }

    @Test
    fun `asked for just after it closed, it takes typing`() {
        start()
        app.quick()
        // At once comes last, as the window may never have gone then. The popup must still know that it has the focus,
        // or a copy would wait for that.
        for ([i, delay] in DELAYS.reversed().withIndex()) {
            askAfterClosing(delay, words[i % words.size]) { app.popup.hide() }
        }
        key("Return")
        enterPin()
        until("it is closed") { !app.popup.isVisible }
        assertEquals("password", paste())
    }

    @Test
    fun `asked for just after it closed behind another window, it takes typing`() {
        start()
        app.quick()
        openOtherWindow()
        for ([i, delay] in DELAYS.withIndex()) {
            focus("app_id=\"other\"")
            until("the other window has the focus") { focusedApp() == "other" }
            askAfterClosing(delay, words[i % words.size]) { app.popup.hide() }
        }
    }

    @Test
    fun `asked for just after a copy, it takes typing, and the copy is there`() {
        start()
        app.quick()
        key("Return")
        enterPin()
        until("it is closed") { !app.popup.isVisible }

        for ([i, delay] in DELAYS.filterNotNull().withIndex()) {
            copyElsewhere()
            app.quick()
            key("Return")
            val end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
            while (app.popup.isVisible) assertTrue(System.nanoTime() < end, "It isn't closed")
            Thread.sleep(delay)
            app.ask { app.popup.show() }
            type(words[i])
            until("${words[i]} is found when asked for after $delay ms") { isFound(words[i]) }
            assertEquals("password", paste(), "After $delay ms")
            EventQueue.invokeAndWait { app.popup.hide() }
        }
    }

    @Test
    fun `visible without the focus, it gets that when it is asked for`() {
        start()
        app.quick()
        key("Return")
        until("the PIN is asked for") { app.phase is QuickPhase.Pin }
        openOtherWindow()
        Thread.sleep(1500)
        assertTrue(app.popup.isVisible)

        app.quick()

        type("123456")
        key("Return")
        until("it is closed") { !app.popup.isVisible }
        assertEquals("password", paste())
    }

    @Test
    fun `asked for while a copy waits for the focus, it copies again and is ready for a new search`() {
        start()
        copyElsewhere()
        app.quick()
        val card = app.slowCard()
        key("Return")
        enterPin()
        openOtherWindow()
        card.countDown()
        until("the copy waits") { app.popup.waiting != null }
        val clearsAt = assertNotNull(app.desktop.secrets?.clearsAt?.value)
        assertEquals("other", paste())

        app.quick()

        assertNull(app.popup.waiting)
        type(words[0])
        until("${words[0]} is found") { isFound(words[0]) }
        assertEquals("password", paste())
        Thread.sleep(500)
        assertTrue(app.popup.isVisible)
        assertEquals(clearsAt, app.desktop.secrets?.clearsAt?.value)
    }

    @Test
    fun `after copies that had to wait, it still takes typing`() {
        start()
        app.quick()
        key("Return")
        enterPin()
        until("it is closed") { !app.popup.isVisible }
        openOtherWindow()

        for ([i, word] in words.withIndex()) {
            copyElsewhere()
            app.quick()
            copyWhileElsewhere(i)
            click()
            until("it is closed in round $i") { !app.popup.isVisible }
            assertEquals("password", paste(), "Round $i")

            app.quick()
            type(word)
            until("$word is found in round $i") { isFound(word) }
            key("Escape")
            until("it is closed in round $i") { !app.popup.isVisible }
        }
        assertEquals(0, app.popup.replacements)
    }

    @Test
    fun `asked for while copies wait, none of them is lost`() {
        start()
        app.quick()
        key("Return")
        enterPin()
        until("it is closed") { !app.popup.isVisible }
        openOtherWindow()

        for ([i, word] in words.withIndex()) {
            copyElsewhere()
            app.quick()
            copyWhileElsewhere(i)

            app.quick()
            // Sway may have taken the clipboard back, and then it takes a moment until the text is offered again.
            until("the text is there in round $i", seconds = 2) { paste() == "password" }
            type(word)
            until("$word is found in round $i") { isFound(word) }
            EventQueue.invokeAndWait { app.popup.hide() }
        }
        assertEquals(0, app.popup.replacements)
    }

    /** Copies, and goes to the other window before the card is ready. */
    private fun copyWhileElsewhere(round: Int) {
        until("the popup leaves the focus to others") { !app.popup.isPresenting }
        val card = app.slowCard()
        key("Return")
        until("the copy goes on in round $round") { app.phase is QuickPhase.Working }
        focus("app_id=\"other\"")
        until("the other window has the focus") { focusedApp() == "other" }
        card.countDown()
        until("the copy waits in round $round") { app.popup.waiting != null }
    }

    /** Another program takes the clipboard after the next [takes] offers, without a focus event, as Sway does. */
    private inner class TakenClipboard(private val clipboard: AwtClipboard) : DesktopClipboard by clipboard {
        override fun offerAgain(): Boolean = clipboard.offerAgain().also {
            if (takes.getAndUpdate { maxOf(0, it - 1) } > 0) copyElsewhere()
        }
    }

    private val takes = AtomicInteger()

    @Test
    fun `a text that is taken back during the hand-over gets there all the same`() {
        start()
        app.quick()
        key("Return")
        enterPin()
        until("it is closed") { !app.popup.isVisible }
        openOtherWindow()
        for (i in 1..3) {
            copyElsewhere()
            app.quick()
            copyWhileElsewhere(i)
            takes.set(i)

            app.quick()
            until("the text is there after it was taken $i times", seconds = 2) { paste() == "password" }

            assertEquals(0, takes.get())
            type(words[i])
            until("${words[i]} is found") { isFound(words[i]) }
            EventQueue.invokeAndWait { app.popup.hide() }
        }
    }

    @Test
    fun `a window that can't be made to take keys is replaced`() {
        start()
        app.quick()
        key("Escape")
        until("it is closed") { !app.popup.isVisible && !hasFocus("passkmp-quick") }
        EventQueue.invokeAndWait {
            val window = Window.getWindows().single { (it as? Frame)?.title == "passkmp-quick" && it.isDisplayable }
            for (component in window.all()) if (component.keyListeners.isNotEmpty()) component.isFocusable = false
        }

        app.send(Command.QUICK)
        until("there is another window") { app.popup.replacements == 1 }
        for (word in words.take(3)) {
            app.quick()
            type(word)
            until("$word is found") { isFound(word) }
            key("Escape")
            until("it is closed") { !app.popup.isVisible }
        }

        assertEquals(1, app.popup.replacements)
    }

    private fun Container.all(): List<Component> =
        components.flatMap { listOf(it) + (it as? Container)?.all().orEmpty() }

    /** In the middle of the screen, where the popup is. */
    private fun click() {
        val _ = run("swaymsg", "seat", "-", "cursor", "set", "640", "400")
        val _ = run("swaymsg", "seat", "-", "cursor", "press", "button1")
        val _ = run("swaymsg", "seat", "-", "cursor", "release", "button1")
    }

    private companion object {
        /** In milliseconds. Null is at once. */
        val DELAYS = listOf(null, 0L, 1L, 2L, 3L, 5L, 8L, 12L, 20L, 30L, 50L)
    }
}
