package no.rosbach.pass

import no.rosbach.pass.DesktopFixture.Companion.hasFocus
import no.rosbach.pass.DesktopFixture.Companion.key
import no.rosbach.pass.DesktopFixture.Companion.run
import no.rosbach.pass.DesktopFixture.Companion.type
import no.rosbach.pass.DesktopFixture.Companion.until
import no.rosbach.pass.app.AppState
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.setup.SetupStep
import no.rosbach.pass.ipc.Command
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.nio.file.Files
import java.nio.file.Path
import java.util.zip.CRC32
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The whole app as its user has it, from an empty directory: real windows that only get keys, a git server over SSH,
 * and what Wayland programs can paste. Only the card is simulated.
 */
@Tag("sway")
@Timeout(90)
class DesktopEndToEndTest {
    @TempDir
    lateinit var directory: Path

    private val home by lazy { Files.createDirectory(directory.resolve("home")) }
    private val app by lazy { DesktopFixture(home, PIN, ::AwtClipboard) }
    private val step get() = (app.desktop.state as? AppState.SettingUp)?.setup?.step?.value
    private val hits get() = app.popup.search.state.value.hits.map { it.name.path }

    private fun paste() = run("wl-paste", "--no-newline")

    /** Goes [tabs] stops on, and presses the button there. */
    private fun press(tabs: Int) {
        repeat(tabs) { key("Tab") }
        key("space")
    }

    /**
     * Does [action], and waits until [isDone]. That is about the models, which are ahead of the windows, so this then
     * waits until the screen has changed and stands still. Keys that come before that go elsewhere.
     */
    private fun andDraw(what: String, isDone: () -> Boolean, action: () -> Unit) {
        val before = screen()
        action()
        until(what, condition = isDone)
        var last = before
        until("$what, on the screen") {
            val now = screen()
            (now == last && now != before).also { last = now }
        }
    }

    /** What is on the screen, as a checksum. */
    private fun screen(): String {
        val picture = directory.resolve("screen.ppm")
        val _ = run("grim", "-t", "ppm", "$picture")
        Thread.sleep(100)
        return CRC32().apply { update(picture.readBytes()) }.value.toString()
    }

    /** Waits until the main window has been drawn, when its search takes typing, and leaves that empty. */
    private fun awaitSearch() {
        val browser = checkNotNull(app.desktop.main).browser
        until("the main window has the focus") { hasFocus("pass") }
        until("the search takes typing") {
            type("z")
            browser.state.value.hits.isEmpty()
        }
        key("ctrl+a")
        key("BackSpace")
        until("everything is listed") { browser.state.value.hits.isNotEmpty() }
    }

    private fun enterPin() {
        type(PIN)
        key("Return")
    }

    /** Searches for [query] in the popup, which must find [entry], and copies its password. */
    private fun copy(query: String, entry: String, asksForPin: Boolean) {
        app.quick()
        type(query)
        until("$entry is found") { hits == listOf(entry) }
        key("Return")
        if (asksForPin) {
            until("the PIN is asked for") { app.phase is QuickPhase.Pin }
            enterPin()
        }
        until("the popup is closed") { !app.popup.isVisible }
    }

    @Test
    fun `from an empty directory to daily use, and no secret is left anywhere`() {
        assumeTrue(System.getenv("PASSKMP_UI_SESSION") == "1")
        LogRecorder().use { log ->
            try {
                use()
            } finally {
                app.close()
            }
            assertNoSecrets(log)
        }
    }

    private fun use() {
        val server = app.serve(directory.resolve("remote.git"))
        val entries = mutableMapOf("personal/shop" to entry(PASSWORD))
        var tip = app.push(entries)
        app.startWithWindows(isSetUp = false)

        // Setup, in the main window.
        andDraw("the card is asked for", { hasFocus("pass") && step is SetupStep.Card }) { app.send(Command.OPEN) }
        andDraw("the address is asked for", { (step as? SetupStep.Remote)?.busy == false }) { press(tabs = 1) }
        // Past the button that copies the SSH key.
        repeat(2) { key("Tab") }
        andDraw("the host is asked about", { step is SetupStep.HostKey }) {
            type("ssh://git@127.0.0.1:${server.remote.port}/srv/it's%20a%20store.git")
            key("Return")
        }
        press(tabs = 1)
        until("the PIN is asked for") { app.desktop.app.card.prompt.value != null }
        andDraw("the keys are asked about", { step is SetupStep.TrustKeys }) { enterPin() }
        press(tabs = 1)
        until("the app is ready") { app.desktop.main != null }
        awaitSearch()

        // The settings: 5 seconds for the clipboard, and the PIN from the setup is forgotten.
        // Past the two profiles, the list and New entry.
        andDraw("the settings are open", { true }) { press(tabs = 5) }
        // Past the panel itself, which scrolls, and the time for the PIN.
        repeat(3) { key("Tab") }
        val settings = app.desktop.app.settings.current
        // The button that saves it is one stop more, until it is gone.
        andDraw("the setting is saved", { settings.value.clipboardSeconds == 5 }) {
            key("ctrl+a")
            type("5")
            key("Return")
        }
        assertTrue(app.desktop.app.card.pinCached.value)
        // Past two more numbers, the SSH key and Store health.
        press(tabs = 5)
        until("the PIN is forgotten") { !app.desktop.app.card.pinCached.value }
        val _ = run("swaymsg", "[title=\"^pass$\"] kill")
        until("the main window is closed") { !app.desktop.isMainOpen }

        // The first copy, and the sync that follows it.
        entries["work/early"] = entry(EARLY_PASSWORD)
        tip = app.push(entries)
        copy("shop", "personal/shop", asksForPin = true)
        val copiedAt = System.nanoTime()
        assertEquals(PASSWORD, paste())
        until("the clipboard is empty") { paste() == "" }
        val seconds = (System.nanoTime() - copiedAt) / 1e9
        assertTrue(seconds in 3.5..7.0, "It was emptied after $seconds s")
        val sync = checkNotNull(app.desktop.main?.syncState)
        until("it is synced") { sync.value.lastSynced != null && !sync.value.running }

        // Another device adds an entry. No sync is due after the next copy, so it takes the button.
        entries["work/later"] = entry(LATER_PASSWORD)
        tip = app.push(entries)
        copy("early", "work/early", asksForPin = false)
        assertEquals(EARLY_PASSWORD, paste())
        app.send(Command.OPEN)
        awaitSearch()
        val before = sync.value.lastSynced
        // Back from the search is the last stop.
        key("shift+Tab")
        key("space")
        until("it is synced again") { sync.value.lastSynced != before && !sync.value.running }
        copy("later", "work/later", asksForPin = false)
        assertEquals(LATER_PASSWORD, paste())

        // Quitting empties the clipboard without waiting for its time.
        app.send(Command.OPEN)
        until("the main window has the focus") { hasFocus("pass") }
        key("ctrl+q")
        until("the windows are gone") { app.isWindowsGone }
        assertTrue(app.desktop.close())
        assertEquals("", paste())
        assertFalse(app.socket.exists())

        // It only reads the store.
        assertEquals(tip, server.repository.resolve("main"))
        assertEquals(tip.name, app.paths.store.resolve(".git/refs/heads/main").readText().trim())
        assertTrue(server.commands.none { it.startsWith("git-receive-pack") }, "${server.commands}")
    }

    private fun assertNoSecrets(log: LogRecorder) {
        val secrets = listOf(PIN, PASSWORD, EARLY_PASSWORD, LATER_PASSWORD, LOGIN, URL, NOTE)
        assertEquals(emptyList(), findSecrets(secrets, home))
        assertEquals(emptyList(), findSecrets(secrets, log.bytes))

        // It has looked at the right places, and finds each of them there in every form.
        val text = log.bytes.decodeToString()
        assertContains(text, "The popup was drawn after")
        assertContains(text, "DEBUG .* org\\.(apache\\.sshd|eclipse\\.jgit)".toRegex())
        val forms = secrets.flatMap { secret -> formsOf(secret).map { [form, bytes] -> "$secret as $form" to bytes } }
        val control = app.paths.store.resolve(".git/control")
        control.writeBytes(forms.map { it.second }.reduce { all, next -> all + " and ".encodeToByteArray() + next })
        assertEquals(forms.map { "store/.git/control: ${it.first}" }.toSet(), findSecrets(secrets, home).toSet())
        val logger = LoggerFactory.getLogger("org.eclipse.jgit.Control")
        for ([form, bytes] in forms) {
            // A log is UTF-8, so UTF-16 can only be printed there.
            if ("UTF-16" in form) System.out.write(bytes) else logger.debug("It is {}", bytes.decodeToString())
        }
        assertEquals(forms.map { it.first }.toSet(), findSecrets(secrets, log.bytes).toSet())
    }

    private fun entry(password: String) = "$password\nlogin: $LOGIN\nurl: $URL\n$NOTE\n"

    private companion object {
        const val PIN = "73914682"
        const val PASSWORD = "corréct-Horse-6028"
        const val EARLY_PASSWORD = "early-Bättery-3375"
        const val LATER_PASSWORD = "later-Stæple-9146"
        const val LOGIN = "e2e-login@example.invalid"
        const val URL = "https://e2e-url.example.invalid/in"
        const val NOTE = "e2e-note about nothing"
    }
}
