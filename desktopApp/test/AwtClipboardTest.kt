package no.rosbach.pass

import no.rosbach.pass.core.ok
import no.rosbach.pass.core.throwIfError
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Timeout
import java.awt.Frame
import java.awt.event.WindowAdapter
import java.awt.event.WindowEvent
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** With the clipboard of a private session, and the programs that others would read it with. */
@Tag("sway")
@Timeout(20)
class AwtClipboardTest {
    // Lazy, so that nothing is touched outside such a session.
    private val clipboard by lazy { AwtClipboard() }
    private var window: Frame? = null

    /** Sway passes on only what is copied while an X11 window has the focus. */
    @BeforeEach
    fun openWindow() {
        assumeTrue(System.getenv("PASSKMP_UI_SESSION") == "1")
        // AWT remembers for all tests in this process what it finds with the first window.
        prepareWindows()
        val focused = CountDownLatch(1)
        window = Frame("test").apply {
            setSize(200, 100)
            addWindowFocusListener(object : WindowAdapter() {
                override fun windowGainedFocus(e: WindowEvent) = focused.countDown()
            })
            isVisible = true
        }
        assertTrue(focused.await(5, TimeUnit.SECONDS), "The window has no focus")
    }

    @AfterEach
    fun closeWindow() {
        window?.dispose()
    }

    private fun put(text: String, secret: Boolean = true) = clipboard.put(text.toCharArray(), secret).throwIfError()

    /** What [command] prints. It gets 3 seconds. */
    private fun run(vararg command: String): String {
        val process = ProcessBuilder(*command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
        try {
            assertTrue(process.waitFor(3, TimeUnit.SECONDS), "${command.first()} takes too long")
            return process.inputStream.readBytes().decodeToString()
        } finally {
            process.destroyForcibly()
        }
    }

    private fun paste() = run("wl-paste", "--no-newline")

    private fun pasteX11(target: String) = run("xclip", "-o", "-selection", "clipboard", "-t", target)

    /** wl-copy stays in the background, and would keep our end of its output open. */
    private fun copyElsewhere(text: String) {
        val process = ProcessBuilder("wl-copy", text)
            .redirectOutput(ProcessBuilder.Redirect.DISCARD)
            .redirectError(ProcessBuilder.Redirect.DISCARD)
            .start()
        assertTrue(process.waitFor(3, TimeUnit.SECONDS))
    }

    /** Sway passes on what an X11 program copies after a moment. */
    private fun eventually(expected: String, actual: () -> String) {
        val end = System.nanoTime() + 5_000_000_000
        while (actual() != expected && System.nanoTime() < end) Thread.sleep(20)
        assertEquals(expected, actual())
    }

    @Test
    fun `the text reaches wl-paste`() {
        put("pässword 日本 \uD83D\uDE00")
        eventually("pässword 日本 \uD83D\uDE00", ::paste)
    }

    @Test
    fun `the password hint is offered to X11`() {
        put("password")
        assertEquals("secret", pasteX11("x-kde-passwordManagerHint"))
        assertEquals("password", pasteX11("UTF8_STRING"))

        put("login", secret = false)
        assertEquals("", pasteX11("x-kde-passwordManagerHint"))
        assertEquals("login", pasteX11("UTF8_STRING"))
    }

    @Test
    fun `what another program copied since isn't cleared`() {
        put("password")
        eventually("password", ::paste)
        copyElsewhere("other")
        eventually("other", ::paste)

        assertEquals(Unit.ok(), clipboard.clearOwn())

        Thread.sleep(200)
        assertEquals("other", paste())
    }

    @Test
    fun `clearing empties it`() {
        put("password")
        eventually("password", ::paste)

        assertEquals(Unit.ok(), clipboard.clearOwn())

        eventually("", ::paste)
        assertEquals("", pasteX11("UTF8_STRING"))
    }

    @Test
    fun `clearing works when the window is hidden`() {
        put("password")
        eventually("password", ::paste)
        window?.isVisible = false

        assertEquals(Unit.ok(), clipboard.clearOwn())

        eventually("", ::paste)
    }

    @Test
    fun `the second of two copies can be cleared`() {
        put("one")
        put("two")
        // Until AWT has told the first one that it is gone.
        Thread.sleep(200)
        eventually("two", ::paste)

        assertEquals(Unit.ok(), clipboard.clearOwn())

        eventually("", ::paste)
    }
}
