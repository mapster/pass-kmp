package no.rosbach.pass

import no.rosbach.pass.DesktopFixture.Companion.hasFocus
import no.rosbach.pass.DesktopFixture.Companion.key
import no.rosbach.pass.DesktopFixture.Companion.run
import no.rosbach.pass.DesktopFixture.Companion.type
import no.rosbach.pass.DesktopFixture.Companion.until
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.generator.GeneratorOptions
import no.rosbach.pass.core.throwIfError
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
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Changing the store in the whole app, in a private session, with keys from `xdotool`. */
@Tag("sway")
@Timeout(50)
class EditingTest {
    @TempDir
    lateinit var directory: Path

    private val app by lazy { DesktopFixture(directory, ::AwtClipboard) }
    private val main get() = checkNotNull(app.desktop.main)
    private val draft get() = main.editor.state.value
    private val password get() = main.editor.password().concatToString()

    @BeforeEach
    fun start() {
        assumeTrue(System.getenv("PASSKMP_UI_SESSION") == "1")
        app.setUpClone(isHostKnown = true)
        app.startWithWindows()
    }

    @AfterEach
    fun stop() {
        if (System.getenv("PASSKMP_UI_SESSION") == "1") app.close()
    }

    /** Opens the main window, and waits until it takes typing, which goes to the search or the name of the draft. */
    private fun open() {
        app.send(Command.OPEN)
        until("the main window has the focus") { hasFocus("pass") }
    }

    /** Begins a new entry with the keys. The first may come before the window has been drawn. */
    private fun create() {
        until("there is a draft") {
            key("ctrl+n")
            draft != null
        }
        until("the name takes typing") {
            type("z")
            draft?.draft?.name?.isNotEmpty() == true
        }
        key("ctrl+a")
        key("BackSpace")
        until("the name is empty") { draft?.draft?.name == "" }
    }

    private fun tab(times: Int) = repeat(times) { key("Tab") }

    @Test
    fun `an entry with a generated password is made by keyboard, and copied in the popup`() {
        open()
        create()
        type("personal/new.example")
        // Past the password and Show, as Copy is off.
        tab(3)
        key("space")
        // Until the generator is there, as Tab goes past it otherwise.
        Thread.sleep(500)
        // Past the length.
        tab(2)
        key("space")
        until("there is a password") { draft?.hasPassword == true }
        val generated = password
        assertEquals(GeneratorOptions().length, generated.length)
        key("ctrl+s")
        until("it is saved") { draft == null }
        val name = EntryName.parse("personal/new.example").throwIfError()
        until("it is selected") { main.browser.state.value.selected == name }

        app.quick()
        type("new.example")
        until("it is found") { app.popup.search.state.value.hits.singleOrNull()?.name == name }
        key("Return")
        until("the PIN is asked for") { app.phase is QuickPhase.Pin }
        type("123456")
        key("Return")
        until("the popup is closed") { !app.popup.isVisible }
        assertEquals(generated, run("wl-paste", "--no-newline"))
    }

    @Test
    fun `the password of the draft can be pasted elsewhere before it is saved`() {
        open()
        create()
        tab(1)
        type("pw-example")
        until("it is typed") { password == "pw-example" }
        // Past Show.
        tab(2)
        key("space")
        until("it can be pasted") { run("wl-paste", "--no-newline") == "pw-example" }
        until("the window says so") { app.desktop.secrets?.isHandedOver?.value == true }
        assertNotNull(draft)
    }

    @Test
    fun `a draft is still there after the window was closed and the user was away, with its password hidden`() {
        open()
        create()
        type("personal/new.example")
        EventQueue.invokeAndWait { main.editor.generate(GeneratorOptions()) }
        val generated = password
        assertEquals(true, draft?.isPasswordShown)

        val window = Frame.getFrames().single { it.title == "pass" && it.isDisplayable }
        EventQueue.invokeAndWait { window.dispatchEvent(WindowEvent(window, WindowEvent.WINDOW_CLOSING)) }
        until("it is closed") { Frame.getFrames().none { it.title == "pass" && it.isDisplayable } }
        app.desktop.onAway()
        open()

        assertEquals("personal/new.example", draft?.draft?.name)
        assertEquals(generated, password)
        assertEquals(false, draft?.isPasswordShown)
        // The form has it again.
        until("Ctrl+S saves it") {
            key("ctrl+s")
            draft == null
        }
        until("it is listed") { "personal/new.example" in main.listing.value.names.map { it.path } }
    }

    /** Sway can't minimise a window, so this is only the event. */
    @Test
    fun `minimising the window hides the password and the other lines of a draft`() {
        open()
        create()
        EventQueue.invokeAndWait { main.editor.generate(GeneratorOptions()) }
        val generated = password
        assertEquals(true, draft?.isPasswordShown)

        val window = Frame.getFrames().single { it.title == "pass" && it.isDisplayable }
        EventQueue.invokeAndWait { window.dispatchEvent(WindowEvent(window, WindowEvent.WINDOW_ICONIFIED)) }

        assertEquals(false, draft?.isPasswordShown)
        assertEquals(false, draft?.areOtherLinesShown)
        assertEquals(generated, password)
    }

    @Test
    fun `Ctrl+Q with a draft asks, and quits only after a yes`() {
        open()
        create()
        type("draft")
        until("it is typed") { draft?.draft?.name == "draft" }

        key("ctrl+q")
        until("it asks") { app.desktop.isQuitWanted }
        // Until the question has the focus. An Enter that was meant for something else chooses nothing.
        Thread.sleep(500)
        key("Return")
        tab(1)
        key("space")
        until("it goes on") { !app.desktop.isQuitWanted }
        assertEquals("draft", draft?.draft?.name)
        assertFalse(app.desktop.isQuitting)

        key("ctrl+q")
        until("it asks again") { app.desktop.isQuitWanted }
        Thread.sleep(500)
        tab(2)
        key("space")
        until("the windows are gone") { app.isWindowsGone }
        assertTrue(app.desktop.isQuitting)
        assertNull(draft)
    }
}
