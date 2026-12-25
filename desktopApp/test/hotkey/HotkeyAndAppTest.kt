package no.rosbach.pass.hotkey

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import no.rosbach.pass.AwtClipboard
import no.rosbach.pass.DesktopApp
import no.rosbach.pass.DesktopFixture
import no.rosbach.pass.DesktopFixture.Companion.HOTKEY
import no.rosbach.pass.DesktopFixture.Companion.until
import no.rosbach.pass.FakeAwtClipboard
import no.rosbach.pass.app.AppState
import no.rosbach.pass.app.Hotkey
import no.rosbach.pass.app.HotkeyAnswer
import no.rosbach.pass.app.HotkeyStatus
import no.rosbach.pass.core.throwIfError
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.awt.EventQueue
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the app does with a hotkey, which is a fake. No display is needed. */
@Timeout(30)
class HotkeyAndAppTest {
    @TempDir
    lateinit var directory: Path

    private class FakeHotkey(val press: () -> Unit) : GlobalHotkey {
        val registered = CopyOnWriteArrayList<Hotkey?>()

        @Volatile
        var isOnUi = false

        @Volatile
        var taken: Hotkey? = null

        @Volatile
        var isClosed = false

        /** Keeps the answers until they are given by hand. */
        @Volatile
        var isBusy = false
        val answers = CopyOnWriteArrayList<CompletableDeferred<Boolean>>()

        override fun register(hotkey: Hotkey?): Deferred<Boolean> {
            isOnUi = isOnUi || EventQueue.isDispatchThread()
            val answer = CompletableDeferred<Boolean>().also { answers += it }
            registered += hotkey
            if (!isBusy) answer.complete(hotkey == null || hotkey != taken)
            return answer
        }

        override fun close() {
            isClosed = true
        }
    }

    private val app by lazy { DesktopFixture(directory) { AwtClipboard(FakeAwtClipboard()) } }
    private lateinit var hotkey: FakeHotkey

    @AfterEach
    fun close() = app.close()

    private fun start(taken: Hotkey? = null): DesktopApp {
        app.setUp(listOf("personal/example.com"))
        val desktop = app.start(createHotkey = { press -> FakeHotkey(press).also { it.taken = taken; hotkey = it } })
        until("the app is ready") { desktop.state is AppState.Ready }
        return desktop
    }

    private fun save(text: String?) {
        val _ = app.desktop.app.settings.update { it.copy(popupHotkey = text) }.throwIfError()
    }

    @Test
    fun `it opens the popup, and is gone when the app ends`() {
        val desktop = start()
        until("it is registered") { hotkey.registered.toList() == listOf(HOTKEY) }

        hotkey.press()

        until("the popup is open") { app.popup.isVisible }
        assertFalse(hotkey.isClosed)
        assertTrue(desktop.close())
        assertTrue(hotkey.isClosed)
    }

    @Test
    fun `it follows the settings, and not on the UI thread`() {
        val _ = start()
        until("it is registered") { hotkey.registered.size == 1 }
        save("meta+space")
        until("it is replaced") { hotkey.registered.size == 2 }
        save("")
        until("it is gone") { hotkey.registered.size == 3 }
        save(null)
        until("it is back") { hotkey.registered.size == 4 }

        assertEquals(listOf(HOTKEY, Hotkey.parse("meta+space"), null, HOTKEY), hotkey.registered.toList())
        assertFalse(hotkey.isOnUi)
    }

    @Test
    fun `one that is refused is told about until another works`() {
        val desktop = start(taken = HOTKEY)
        until("it is refused") { desktop.hotkey == HotkeyStatus(HOTKEY, HOTKEY, HotkeyAnswer.REFUSED) }

        save("meta+space")

        until("it works") { desktop.hotkey == HotkeyStatus(HOTKEY, Hotkey.parse("meta+space"), HotkeyAnswer.DONE) }
    }

    @Test
    fun `a system that is busy is told about, and corrected by its answer`() {
        val desktop = start()
        until("it is registered") { desktop.hotkey == HotkeyStatus(HOTKEY, HOTKEY, HotkeyAnswer.DONE) }
        hotkey.isBusy = true

        save("")
        until("it waits") { desktop.hotkey == HotkeyStatus(HOTKEY, null, HotkeyAnswer.WAITING) }
        // The next choice doesn't wait for the answer to this one.
        save("meta+space")
        val other = Hotkey.parse("meta+space")
        until("it waits for the other") { desktop.hotkey == HotkeyStatus(HOTKEY, other, HotkeyAnswer.WAITING) }
        hotkey.answers.last().complete(true)

        until("it works") { desktop.hotkey == HotkeyStatus(HOTKEY, other, HotkeyAnswer.DONE) }
    }

    @Test
    fun `a system without one says so`() {
        app.setUp(listOf("personal/example.com"))
        val desktop = app.start()
        until("the app is ready") { desktop.state is AppState.Ready }
        assertNull(desktop.hotkey)
    }
}
