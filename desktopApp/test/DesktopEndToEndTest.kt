package no.rosbach.pass

import no.rosbach.pass.DesktopFixture.Companion.hasFocus
import no.rosbach.pass.DesktopFixture.Companion.key
import no.rosbach.pass.DesktopFixture.Companion.run
import no.rosbach.pass.DesktopFixture.Companion.type
import no.rosbach.pass.DesktopFixture.Companion.until
import no.rosbach.pass.app.AppState
import no.rosbach.pass.app.browse.ChangeState
import no.rosbach.pass.app.notices.Notice
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.setup.SetupStep
import no.rosbach.pass.core.generator.GeneratorOptions
import no.rosbach.pass.core.sync.ConflictSide
import no.rosbach.pass.ipc.Command
import no.rosbach.pass.tray.AppTray
import no.rosbach.pass.tray.TrayStatus
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.awt.Frame
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CopyOnWriteArrayList
import java.util.zip.CRC32
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/**
 * The whole app as its user has it, from an empty directory: real windows that only get keys, a git server over SSH,
 * and what Wayland programs can paste. Only the card is simulated, and the tray only records its notifications.
 */
@Tag("sway")
@Timeout(120)
class DesktopEndToEndTest {
    @TempDir
    lateinit var directory: Path

    private val home by lazy { Files.createDirectory(directory.resolve("home")) }
    private val app by lazy { DesktopFixture(home, PIN, ::AwtClipboard) }
    private val step get() = (app.desktop.state as? AppState.SettingUp)?.setup?.step?.value
    private val hits get() = app.popup.search.state.value.hits.map { it.name.path }

    private val main get() = checkNotNull(app.desktop.main)
    private val draft get() = main.editor.state.value
    private val sync get() = checkNotNull(main.syncState)

    /** The passwords that the app has made. */
    private val generated = mutableListOf<String>()
    private val tray = RecordingTray()

    /** All that was to be shown outside the windows. */
    private class RecordingTray : AppTray {
        val shown: MutableList<String> = CopyOnWriteArrayList()
        val bytes: ByteArray get() = shown.joinToString("\n").encodeToByteArray()

        override fun show(status: TrayStatus) {
            shown += status.tooltip
        }

        override fun notify(notice: Notice) {
            shown += "${notice.title}\n${notice.body}"
        }

        override fun close() = Unit
    }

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
        val browser = main.browser
        until("the main window has the focus") { hasFocus("pass") }
        // What was searched for in the last window may have found nothing. A new one begins with an empty search.
        until("the last search is gone") { browser.state.value.hits.isNotEmpty() }
        until("the search takes typing") {
            type("z")
            browser.state.value.hits.isEmpty()
        }
        key("ctrl+a")
        key("BackSpace")
        until("everything is listed") { browser.state.value.hits.isNotEmpty() }
    }

    /** Closes the main window, and waits until it is gone. If it is asked for before that, it just stays. */
    private fun closeMain() {
        val _ = run("swaymsg", "[title=\"^pass$\"] kill")
        until("the main window is closed") {
            !app.desktop.isMainOpen && Frame.getFrames().none { it.title == "pass" && it.isDisplayable }
        }
    }

    /** Has a new main window, where the search takes typing, wherever the focus was in the last one. */
    private fun reopen() {
        closeMain()
        app.send(Command.OPEN)
        awaitSearch()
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

    /** Selects the entry that a search for [query] finds, which is [name]. */
    private fun select(query: String, name: String) {
        reopen()
        type(query)
        until("$name is found") { main.browser.state.value.hits.map { it.name.path } == listOf(name) }
        andDraw("$name is selected", { main.browser.state.value.selected?.path == name }) { key("Down") }
    }

    /**
     * Goes to a button of the entry that is selected, from the search, and presses it. [number] counts from 1. In
     * between are the three profiles, the list, New entry and Settings.
     */
    private fun pressOfEntry(number: Int) = press(tabs = 6 + number)

    /** Begins a new entry, and waits until its name takes typing. */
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
        app.startWithWindows(isSetUp = false, createTray = { tray })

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
        // Past two more numbers, the SSH key, Store health, the address of the project and Licences.
        press(tabs = 7)
        until("the PIN is forgotten") { !app.desktop.app.card.pinCached.value }
        closeMain()

        // The first copy, and the sync that follows it.
        entries["work/early"] = entry(EARLY_PASSWORD)
        tip = app.push(entries)
        copy("shop", "personal/shop", asksForPin = true)
        val copiedAt = System.nanoTime()
        assertEquals(PASSWORD, paste())
        until("the clipboard is empty") { paste() == "" }
        val seconds = (System.nanoTime() - copiedAt) / 1e9
        assertTrue(seconds in 3.5..7.0, "It was emptied after $seconds s")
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

        // So far, it has only read the store.
        assertEquals(tip, server.repository.resolve("main"))
        assertEquals(tip.name, app.paths.store.resolve(".git/refs/heads/main").readText().trim())
        assertTrue(server.commands.none { it.startsWith("git-receive-pack") }, "${server.commands}")

        change(entries)
        quitWithDraft()

        assertEquals("", paste())
        assertFalse(app.socket.exists())
        // What the app has is what the other device gets.
        val last = checkNotNull(server.repository.resolve("main"))
        assertEquals(last.name, app.paths.store.resolve(".git/refs/heads/main").readText().trim())
    }

    /** Makes an entry, edits it on two devices at once, and then renames and deletes it. */
    private fun change(entries: MutableMap<String, String>) {
        app.send(Command.OPEN)
        until("the main window has the focus") { hasFocus("pass") }

        // A new entry with a generated password, which gets to the other device by itself, as the PIN is remembered.
        create()
        type("work/made")
        // Past the password, Show and Generate, as Copy is off.
        repeat(4) { key("Tab") }
        type(LOGIN)
        until("the login is typed") { draft?.draft?.login == LOGIN }
        key("shift+Tab")
        andDraw("the generator is open", { true }) { key("space") }
        // Past the length.
        press(tabs = 2)
        until("there is a password") { draft?.hasPassword == true }
        val made = main.editor.password().concatToString().also { generated += it }
        assertEquals(GeneratorOptions().length, made.length)
        key("ctrl+s")
        until("it is saved") { draft == null }
        until("the other device has it") { app.pushed("work/made") != null }
        assertEquals("$made\nlogin: $LOGIN\n", app.pushed("work/made"))

        // Both devices edit it, from the same version.
        until("the sync is done") { !sync.value.running && sync.value.unpushed == 0 }
        select("made", "work/made")
        andDraw("it is unlocked", { main.browser.state.value.entry != null }) { pressOfEntry(1) }
        // Past Show, and Copy for the password and the login.
        andDraw("it can be edited", { draft?.editing?.path == "work/made" }) { press(tabs = 4) }
        key("Tab")
        key("ctrl+a")
        type(OWN_PASSWORD)
        until("the password is typed") { main.editor.password().concatToString() == OWN_PASSWORD }
        entries["work/made"] = entry(OTHER_PASSWORD)
        val theirs = app.push(entries)
        key("ctrl+s")
        until("it is saved") { draft == null }
        until("there is a conflict") { sync.value.conflicts.isNotEmpty() && !sync.value.running }
        assertEquals(entry(OTHER_PASSWORD), app.pushed("work/made"))

        // The user looks at the other version, and keeps the own one.
        reopen()
        val conflicts = main.conflicts.state
        // Back from the search is the last stop.
        andDraw("the conflict is shown", { conflicts.value.conflicts.size == 1 }) {
            key("shift+Tab")
            key("space")
        }
        // Each side can be chosen, and then shown.
        andDraw("the other version is shown", { conflicts.value.shown != null }) { press(tabs = 4) }
        val shown = checkNotNull(conflicts.value.shown).opened.single().entry
        assertEquals(OTHER_PASSWORD, shown.password.concatToString())
        // From the title again.
        press(tabs = 1)
        until("the own version is chosen") { conflicts.value.choices.values.singleOrNull() == ConflictSide.LOCAL }
        // Past Show, the other side and its Show, and what the shown version has: Hide, Show, and Show all lines.
        press(tabs = 7)
        until("the conflict is settled") { conflicts.value.conflicts.isEmpty() }
        until("it is pushed") { sync.value.conflicts.isEmpty() && !sync.value.running && sync.value.unpushed == 0 }
        assertEquals("$OWN_PASSWORD\nlogin: $LOGIN\n", app.pushed("work/made"))
        assertTrue(app.isPushed(theirs), "the other version stays in the history")

        select("made", "work/made")
        // Past Unlock and three to copy.
        andDraw("the new name is asked for", { main.browser.changing.value is ChangeState.Renaming }) {
            pressOfEntry(5)
        }
        key("ctrl+a")
        type("work/renamed")
        key("Return")
        until("the other device has the new name") { app.pushed("work/renamed") != null }
        assertEquals("$OWN_PASSWORD\nlogin: $LOGIN\n", app.pushed("work/renamed"))
        assertNull(app.pushed("work/made"))

        select("renamed", "work/renamed")
        andDraw("it asks whether to delete it", { main.browser.changing.value is ChangeState.Deleting }) {
            pressOfEntry(6)
        }
        press(tabs = 1)
        until("the other device doesn't have it") { app.pushed("work/renamed") == null }
        assertEquals(entry(PASSWORD), app.pushed("personal/shop"))
        until("the sync is done") { !sync.value.running && sync.value.unpushed == 0 }
    }

    /** Quitting discards the draft after a yes, and empties the clipboard without waiting for its time. */
    private fun quitWithDraft() {
        create()
        type("work/never")
        key("Tab")
        type(DRAFT_PASSWORD)
        until("it is typed") { main.editor.password().concatToString() == DRAFT_PASSWORD }
        // Past Show.
        press(tabs = 2)
        until("it can be pasted") { paste() == DRAFT_PASSWORD }
        andDraw("it asks about the draft", { app.desktop.isQuitWanted }) { key("ctrl+q") }
        // Past the one that keeps it.
        press(tabs = 2)
        until("the windows are gone") { app.isWindowsGone }
        assertTrue(app.desktop.close())
    }

    private fun assertNoSecrets(log: LogRecorder) {
        assertEquals(1, generated.size)
        val passwords = listOf(PASSWORD, EARLY_PASSWORD, LATER_PASSWORD, OWN_PASSWORD, OTHER_PASSWORD, DRAFT_PASSWORD)
        val secrets = passwords + generated + listOf(PIN, LOGIN, URL, NOTE)
        assertEquals(emptyList(), findSecrets(secrets, home))
        assertEquals(emptyList(), findSecrets(secrets, app.historyBytes()))
        assertEquals(emptyList(), findSecrets(secrets, log.bytes), "in ${linesWith(secrets, log.bytes)}")
        assertEquals(emptyList(), findSecrets(secrets, tray.bytes))

        // It has looked at the right places, and finds each of them there in every form.
        val text = log.bytes.decodeToString()
        assertContains(text, "The popup was drawn after")
        assertContains(tray.bytes.decodeToString(), "personal/shop")
        assertContains(app.historyBytes().decodeToString(), "Rename work/made to work/renamed.")
        assertContains(text, "DEBUG .* org\\.(apache\\.sshd|eclipse\\.jgit)".toRegex())
        val forms = secrets.flatMap { secret -> formsOf(secret).map { [form, bytes] -> "$secret as $form" to bytes } }
        val control = app.paths.store.resolve(".git/control")
        val planted = forms.map { it.second }.reduce { all, next -> all + " and ".encodeToByteArray() + next }
        control.writeBytes(planted)
        assertEquals(forms.map { "store/.git/control: ${it.first}" }.toSet(), findSecrets(secrets, home).toSet())
        app.insertObject(planted)
        assertEquals(forms.map { it.first }.toSet(), findSecrets(secrets, app.historyBytes()).toSet())
        val logger = LoggerFactory.getLogger("org.eclipse.jgit.Control")
        for ([form, bytes] in forms) {
            // A log is UTF-8, so UTF-16 can only be printed there.
            if ("UTF-16" in form) System.out.write(bytes) else logger.debug("It is {}", bytes.decodeToString())
        }
        assertEquals(forms.map { it.first }.toSet(), findSecrets(secrets, log.bytes).toSet())
    }

    private fun entry(password: String) = "$password\nlogin: $LOGIN\nurl: $URL\n$NOTE\n"

    private companion object {
        /** Longer than the many nanoseconds in the log of JGit, which have any eight digits now and then. */
        const val PIN = "739146820517"
        const val PASSWORD = "corréct-Horse-6028"
        const val EARLY_PASSWORD = "early-Bättery-3375"
        const val LATER_PASSWORD = "later-Stæple-9146"
        const val OTHER_PASSWORD = "other-Søppel-7093"

        // These are typed, and xdotool isn't reliable with letters that the keyboard doesn't have.
        const val OWN_PASSWORD = "own-Kettle-5820"
        const val DRAFT_PASSWORD = "draft-Pebble-4418"

        const val LOGIN = "e2e-login@example.invalid"
        const val URL = "https://e2e-url.example.invalid/in"
        const val NOTE = "e2e-note about nothing"
    }
}
