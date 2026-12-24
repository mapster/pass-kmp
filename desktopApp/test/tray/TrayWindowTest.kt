package no.rosbach.pass.tray

import no.rosbach.pass.AwtClipboard
import no.rosbach.pass.DesktopFixture
import no.rosbach.pass.DesktopFixture.Companion.hasFocus
import no.rosbach.pass.DesktopFixture.Companion.key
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
import java.nio.file.Path
import kotlin.test.Test

/** The whole app in a private session, with its tray in waybar. */
@Tag("sway")
@Timeout(50)
class TrayWindowTest {
    @TempDir
    lateinit var directory: Path

    private val session by lazy { TraySession(directory.resolve("session")) }
    private val app by lazy { DesktopFixture(directory.resolve("app"), ::AwtClipboard) }

    @BeforeEach
    fun start() {
        assumeTrue(System.getenv("PASSKMP_UI_SESSION") == "1")
        session.startWaybar()
        session.startMako()
    }

    @AfterEach
    fun stop() {
        if (System.getenv("PASSKMP_UI_SESSION") != "1") return
        app.close()
        session.close()
    }

    private fun startApp() = app.startWithWindows { onAction -> DbusTray(session.address, onAction = onAction) }

    @Test
    fun `Activate shows the popup, whose copy is told about`() {
        app.setUp(listOf("personal/example.com"))
        startApp()

        app.quick { session.activate() }

        type("exa")
        key("Return")
        until("the PIN is asked for") { app.phase is QuickPhase.Pin }
        type("123456")
        key("Return")
        until("it is told about") { session.notifications.any { it.endsWith("Copied personal/example.com") } }
        until("the PIN can be forgotten") { "Forget PIN" in session.menu }
    }

    @Test
    fun `the menu opens the main window, and ends the app`() {
        app.setUp(listOf("personal/example.com"))
        startApp()

        session.choose("Open passkmp")
        until("the main window has the focus") { hasFocus("pass") }
        session.choose("Quit")

        until("the windows are gone") { app.isWindowsGone }
    }

    @Test
    fun `a copy in the main window is told about while that has the focus`() {
        app.setUp(listOf("personal/example.com"))
        startApp()
        session.choose("Open passkmp")
        until("the main window has the focus") { hasFocus("pass") }
        val main = checkNotNull(app.desktop.main)
        main.browser.select(main.listing.value.names.single())

        main.browser.copy(EntryField.PASSWORD)
        until("the PIN is asked for") { main.browser.state.value.phase is QuickPhase.Pin }
        (main.browser.state.value.phase as QuickPhase.Pin).prompt.submit(Pin("123456".toCharArray()))

        until("it is told about") { session.notifications.any { it.endsWith("Copied personal/example.com") } }
    }

    @Test
    fun `a sync from the menu shows the prompt, which takes the PIN`() {
        app.setUpClone(isHostKnown = true)
        startApp()

        session.choose("Sync now")
        until("the main window has the focus") { hasFocus("pass") }
        Thread.sleep(300)
        type("123456")
        key("Return")

        until("it is synced") { app.desktop.main?.syncState?.value?.lastSynced != null }
    }

    @Test
    fun `without a session bus the app starts, and only the tray is missing`() {
        app.setUp(listOf("personal/example.com"))
        app.startWithWindows { onAction -> DbusTray("unix:path=${directory.resolve("no bus")}", onAction = onAction) }

        app.quick()
        app.send(Command.OPEN)
        until("the main window has the focus") { hasFocus("pass") }
    }
}
