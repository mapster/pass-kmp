package no.rosbach.pass.ui.edit

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.text.input.then
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.ExperimentalComposeUiApi
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.platform.ClipEntry
import androidx.compose.ui.platform.Clipboard
import androidx.compose.ui.platform.InterceptPlatformTextInput
import androidx.compose.ui.platform.LocalClipboard
import androidx.compose.ui.platform.PlatformTextInputInterceptor
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.input.ImeOptions
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.first
import no.rosbach.pass.app.browse.ChangeState
import no.rosbach.pass.app.edit.Draft
import no.rosbach.pass.app.edit.EditorPhase
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.cardsim.TestKey
import no.rosbach.pass.core.search.profile
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.ui.AppTheme
import no.rosbach.pass.ui.COMMAND
import no.rosbach.pass.ui.Device
import no.rosbach.pass.ui.LocalDevice
import no.rosbach.pass.ui.components.typed
import no.rosbach.pass.ui.main.MainScreen
import no.rosbach.pass.ui.semantics
import no.rosbach.pass.ui.typeText
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.awt.datatransfer.StringSelection
import java.nio.file.Path
import kotlin.io.path.appendText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The form in the main window, with a real store. */
@OptIn(ExperimentalTestApi::class, ExperimentalComposeUiApi::class)
@Timeout(60)
class EditScreenTest {
    @TempDir
    lateinit var directory: Path

    private lateinit var fixture: EditFixture
    private val editor get() = fixture.main.editor
    private val browser get() = fixture.main.browser
    private val draft get() = assertNotNull(editor.state.value)
    private val password get() = editor.password().concatToString()
    private var isShown by mutableStateOf(true)
    private var isQuitWanted by mutableStateOf(false)
    private var quits = 0

    /** What Ctrl+V pastes. */
    private var pasted = ""
    private val system = object : Clipboard {
        @Suppress("OVERRIDE_DEPRECATION")
        override val nativeClipboard get() = error("Not used")
        override suspend fun getClipEntry() = ClipEntry(StringSelection(pasted))
        override suspend fun setClipEntry(clipEntry: ClipEntry?) = error("Not used")
    }

    @AfterTest
    fun stop() = fixture.close()

    private fun ComposeUiTest.show(
        vararg entries: Pair<String, String> = arrayOf(SHOP to CONTENT, MAIL to CONTENT),
        recipients: List<TestKey> = listOf(EditFixture.testKey),
    ) {
        fixture = EditFixture(directory, recipients)
        fixture.start(*entries)
        setContent {
            CompositionLocalProvider(LocalClipboard provides system) {
                AppTheme {
                    Box(Modifier.size(720.dp, 480.dp)) {
                        if (isShown) MainScreen(
                            fixture.main,
                            isQuitWanted = isQuitWanted,
                            onStay = { isQuitWanted = false },
                            onQuit = { quits++ },
                        )
                    }
                }
            }
        }
        await { browser.state.value.hits.size == entries.size }
    }

    private fun ComposeUiTest.await(condition: () -> Boolean) {
        waitUntil(timeoutMillis = 10_000) { condition() }
        waitForIdle()
    }

    /** Presses the button, which is the first one with this text, so the one in a question if there is one. */
    private fun ComposeUiTest.click(text: String) {
        val node = onAllNodes(hasText(text) and hasClickAction()).onFirst()
        // Those in a question or below the form don't scroll with it.
        if (runCatching { node.assertIsDisplayed() }.isFailure) node.performScrollTo()
        node.performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.field(label: String): SemanticsNodeInteraction =
        onNode((if (label == "Password") hasContentDescription(label) else hasText(label)) and hasSetTextAction())

    private fun ComposeUiTest.type(label: String, text: String) {
        field(label).performScrollTo().performTextReplacement(text)
        waitForIdle()
    }

    private fun ComposeUiTest.text(label: String) =
        field(label).fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private fun ComposeUiTest.press(key: Key, with: Key? = null) {
        onRoot().performKeyInput { if (with == null) pressKey(key) else withKeyDown(with) { pressKey(key) } }
        waitForIdle()
    }

    private fun ComposeUiTest.ctrl(key: Key) = press(key, with = COMMAND)

    private fun ComposeUiTest.assertShows(text: String) = onNodeWithText(text, substring = true).assertIsDisplayed()
    private fun ComposeUiTest.assertGone(text: String) = onNodeWithText(text, substring = true).assertDoesNotExist()

    private fun ComposeUiTest.select(leaf: String) {
        onNodeWithText(leaf, useUnmergedTree = true).performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.edit(leaf: String = "shop") {
        select(leaf)
        click("Unlock")
        await { browser.state.value.entry != null }
        click("Edit")
        assertEquals("personal/$leaf", draft.editing?.path)
    }

    private fun ComposeUiTest.awaitSaved() = await { editor.state.value == null }

    @Test
    fun `an entry with bytes that aren't text says so, and what a copy gives`() {
        runComposeUiTest {
            show(SHOP to "p\u00E5ss\nlogin: b\u00E5\nnote \u00E5\n", MAIL to CONTENT)
            select("shop")
            click("Unlock")
            await { browser.state.value.entry != null }
            // Also before the password is shown, as it can be copied then.
            for (what in listOf("password", "login")) {
                assertShows("The $what has bytes that aren't text, shown as \uFFFD here. Copy gives \uFFFD for them too.")
            }
            click("Show all lines")
            onNodeWithText("\uFFFD stands for bytes that aren't text, or for a character that can't be seen.")
                .assertExists()
            click("Show")
            onNodeWithText("p\uFFFDss").assertExists()
        }
    }

    @Test
    fun `the keyboard doesn't correct what is typed, and doesn't learn the other lines`() {
        val options = mutableListOf<ImeOptions>()
        val seen = PlatformTextInputInterceptor { request, next ->
            options += request.imeOptions
            next.startInputMethod(request)
        }
        var unlearned = 0
        val asking = PlatformTextInputInterceptor { request, next ->
            unlearned++
            next.startInputMethod(request)
        }
        runComposeUiTest {
            fixture = EditFixture(directory)
            fixture.start(SHOP to CONTENT)
            setContent {
                InterceptPlatformTextInput(seen) {
                    CompositionLocalProvider(LocalDevice provides Device(false, false, unlearned = asking)) {
                        AppTheme {
                            Box(Modifier.size(720.dp, 480.dp)) {
                                MainScreen(fixture.main, isQuitWanted = false, onStay = {}, onQuit = {})
                            }
                        }
                    }
                }
            }
            await { browser.state.value.hits.size == 1 }
            click("New entry")
            // The first has the focus already.
            for (label in listOf("Name", "Login", "URL")) {
                if (label != "Name") {
                    options.clear()
                    field(label).performScrollTo().performClick()
                }
                await { options.isNotEmpty() }
                assertFalse(options.last().autoCorrect, label)
                assertEquals(0, unlearned, label)
            }
            options.clear()
            field("Other lines").performScrollTo().performClick()
            await { options.isNotEmpty() }
            assertFalse(options.last().autoCorrect)
            assertTrue(unlearned > 0)
        }
    }

    // Making and editing.

    @Test
    fun `a new entry is begun with Ctrl+N, saved with Ctrl+S, and then selected`() {
        runComposeUiTest {
            show()
            ctrl(Key.N)
            field("Name").assertIsFocused()
            type("Name", "work/new")
            type("Password", "pw-example")
            type("Login", "me")
            type("URL", "https://example.com")
            type("Other lines", "one\ntwo")
            ctrl(Key.S)
            awaitSaved()
            await { browser.state.value.selected?.path == "work/new" }
            assertEquals("pw-example\nlogin: me\nurl: https://example.com\none\ntwo\n", fixture.content("work/new"))
            onNodeWithText("Unlock").assertIsDisplayed()
        }
    }

    @Test
    fun `a new entry begins in the profile that is shown`() {
        runComposeUiTest {
            show(SHOP to CONTENT, "work/mail" to CONTENT)
            onNode(hasText("work") and hasText("mail").not()).performClick()
            await { browser.state.value.profile == "work" }
            click("New entry")
            assertEquals("work/", text("Name"))
            // It isn't wrong yet.
            assertGone("This name can't be used")
            assertShows("Enter a name and a password.")
        }
    }

    @Test
    fun `Edit is there once an entry is unlocked, and Rename and Delete before that`() {
        runComposeUiTest {
            show()
            select("shop")
            onNodeWithText("Rename").assertIsEnabled()
            onNodeWithText("Delete").assertIsEnabled()
            onNodeWithText("Edit").assertDoesNotExist()
            edit()
            assertEquals("me", text("Login"))
            assertEquals("https://example.com", text("URL"))
            assertEquals("note", text("Other lines"))
            field("Name").assertDoesNotExist()
            assertNull(browser.state.value.entry)
        }
    }

    @Test
    fun `an edit is saved with its button, and nothing else is changed`() {
        runComposeUiTest {
            show()
            edit()
            type("Login", "you")
            click("Save")
            awaitSaved()
            assertEquals(CONTENT.replace("login: me", "login: you"), fixture.content(SHOP))
        }
    }

    @Test
    fun `what was typed right before Ctrl+S is saved too`() {
        runComposeUiTest {
            show()
            edit()
            field("Login").performScrollTo().requestFocus()
            typeText("X", thenCtrl = Key.S)
            awaitSaved()
            assertEquals(CONTENT.replace("login: me", "login: meX"), fixture.content(SHOP))
        }
    }

    @Test
    fun `Save is off without a password or a valid name`() {
        runComposeUiTest {
            show()
            click("New entry")
            onNodeWithText("Save").assertIsNotEnabled()
            type("Name", "work/new")
            onNodeWithText("Save").assertIsNotEnabled()
            assertShows("Enter a password.")
            type("Password", "pw")
            onNodeWithText("Save").assertIsEnabled()
            type("Name", "work/../new")
            onNodeWithText("Save").assertIsNotEnabled()
            assertShows("This name can't be used")
            type("Name", "work/a:b")
            onNodeWithText("Save").assertIsEnabled()
            assertShows("Some of your devices may not be able to have this entry")
        }
    }

    @Test
    fun `Tab goes through the fields, and Enter in the other lines makes a new line`() {
        runComposeUiTest {
            show()
            click("New entry")
            val seen = mutableListOf<String>()
            repeat(10) {
                val config = onNode(isFocused()).fetchSemanticsNode().config
                seen += config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString()
                    ?: config.getOrNull(SemanticsProperties.Text)?.first()?.text.orEmpty()
                press(Key.Tab)
            }
            val expected = listOf("Name", "Password", "Show", "Generate", "Login", "URL", "Other lines", "Cancel")
            assertEquals(expected, seen.filter { it in expected })

            field("Other lines").requestFocus()
            typeText("a\nb")
            waitForIdle()
            assertEquals("a\nb", draft.draft.otherLines)
            press(Key.Tab, with = Key.ShiftLeft)
            field("URL").assertIsFocused()
            assertEquals("a\nb", draft.draft.otherLines)
        }
    }

    @Test
    fun `a store that can't be changed says why, and nothing can be made or changed`() {
        runComposeUiTest {
            show()
            isShown = false
            waitForIdle()
            fixture.breakClone()
            isShown = true
            await { browser.state.value.hits.isNotEmpty() }
            select("shop")
            for (each in listOf("New entry", "Rename", "Delete")) onNodeWithText(each).assertIsNotEnabled()
            assertShows("The store can't be synced.")
            assertShows("Passwords can still be read, but entries can't be changed.")
            ctrl(Key.N)
            assertNull(editor.state.value)
            click("Unlock")
            await { browser.state.value.entry != null }
            onNodeWithText("Edit").assertIsNotEnabled()
        }
    }

    // The password.

    @Test
    fun `the password isn't in the semantics tree until shown`() {
        runComposeUiTest {
            show()
            edit()
            assertEquals("•".repeat("hunter2-example".length), text("Password"))
            assertTrue("hunter2" !in semantics())
            type("Password", "typed-example")
            assertEquals("typed-example", password)
            assertTrue("typed-example" !in semantics())

            click("Show")
            assertEquals("typed-example", text("Password"))
            click("Hide")
            assertTrue("typed-example" !in semantics())
        }
    }

    @Test
    fun `a generated password goes in the field at once, and is shown`() {
        runComposeUiTest {
            show()
            edit()
            click("Generate")
            assertEquals("hunter2-example", password)
            click("New password")
            val generated = password
            assertEquals(24, generated.length)
            assertEquals(generated, text("Password"))
            // It can be typed on.
            field("Password").performScrollTo().requestFocus()
            typeText("x")
            waitForIdle()
            assertEquals(generated + "x", password)
        }
    }

    @Test
    fun `a pasted line break in the password is refused`() {
        runComposeUiTest {
            show()
            click("New entry")
            type("Password", "before")
            for (text in listOf("one\ntwo", "one\n", "one\r\n")) {
                pasted = text
                field("Password").requestFocus()
                ctrl(Key.V)
                assertEquals("before", password)
                assertShows("That text has a line break, which a password can't have. Nothing was changed.")
                pasted = "+"
                ctrl(Key.V)
                assertEquals("before+", password)
                assertGone("That text has a line break")
                type("Password", "before")
                // As an accessibility service does.
                field("Password").performTextInput(text)
                waitForIdle()
                assertEquals("before", password)
                assertShows("That text has a line break")
            }
        }
    }

    @Test
    fun `line breaks pasted in a field for one line become spaces, and those at the end go`() {
        runComposeUiTest {
            show()
            click("New entry")
            pasted = "one\r\ntwo\n"
            field("Login").performScrollTo().requestFocus()
            ctrl(Key.V)
            assertEquals("one two", text("Login"))
            assertEquals("one two", draft.draft.login)
            typeText("+")
            waitForIdle()
            assertEquals("one two+", draft.draft.login)
            pasted = "work/new\n"
            field("Name").performScrollTo().requestFocus()
            ctrl(Key.V)
            assertEquals("work/new", draft.draft.name)
        }
    }

    @Test
    fun `the password can be copied before it is saved`() {
        runComposeUiTest {
            show()
            click("New entry")
            onNodeWithText("Copy").assertIsNotEnabled()
            type("Password", "pw-example")
            click("Copy")
            assertEquals("pw-example", fixture.clipboard)
            assertShows("Copied. Cleared from the clipboard in")
        }
    }

    @Test
    fun `undoing brings nothing back once a field was left`() {
        runComposeUiTest {
            show()
            click("New entry")
            field("Password").requestFocus()
            typeText("first")
            ctrl(Key.Z)
            assertTrue(password.length < 5, "undoing works while the field has the focus")
            typeText("second")
            waitForIdle()
            val before = password
            field("Login").performScrollTo().requestFocus()
            field("Password").performScrollTo().requestFocus()
            ctrl(Key.Z)
            assertEquals(before, password)
        }
    }

    @Test
    fun `a password that isn't text says so, and is kept unless another is typed`() {
        runComposeUiTest {
            show(SHOP to "p\u00FFw\nlogin: me\n")
            edit()
            val note = "The password has bytes that aren't text, so it can't be shown as it is. It is kept unless you " +
                "type a new one."
            assertShows(note)
            type("Login", "you")
            click("Save")
            awaitSaved()
            assertEquals("p\u00FFw\nlogin: you\n", fixture.content(SHOP))

            edit()
            type("Password", "new")
            assertGone(note)
        }
    }

    @Test
    fun `a line that is changed and has bytes that aren't text gets a warning`() {
        runComposeUiTest {
            show(SHOP to "pw\ncaf\u00E9 one\n")
            edit()
            assertGone("bytes that aren't text")
            type("Other lines", "caf\uFFFD two")
            onNodeWithText("A line that you changed has bytes that aren't text", substring = true).assertExists()
        }
    }

    @Test
    fun `the refusal of a line break goes when a password is generated`() {
        runComposeUiTest {
            show()
            click("New entry")
            field("Password").performTextInput("one\ntwo")
            waitForIdle()
            assertShows("That text has a line break")
            click("Generate")
            click("New password")
            assertGone("That text has a line break")
        }
    }

    @Test
    fun `after a lock the other lines aren't in the semantics tree until they are asked for`() {
        runComposeUiTest {
            show()
            edit()
            type("Other lines", "example code")
            assertTrue("example code" in semantics())
            field("Other lines").requestFocus()

            // As the app does when the computer is locked, or the window is minimised or closed.
            editor.hide()
            waitForIdle()

            assertTrue("example code" !in semantics())
            field("Other lines").assertDoesNotExist()
            // What is typed on goes nowhere.
            typeText("X")
            waitForIdle()
            assertEquals("example code", draft.draft.otherLines)
            click("Show other lines")
            assertEquals("example code", text("Other lines"))
            field("Other lines").assertIsFocused()

            editor.hide()
            waitForIdle()
            type("Login", "you")
            click("Save")
            awaitSaved()
            assertEquals(
                "hunter2-example\nlogin: you\nurl: https://example.com\nexample code\n",
                fixture.content(SHOP),
            )
        }
    }

    // Leaving it.

    /** Has a changed draft, and does [leave], which must ask. Then it is discarded. */
    private fun ComposeUiTest.assertAsks(leave: () -> Unit) {
        if (editor.state.value == null) click("New entry")
        type("Password", "pw-example")
        leave()
        waitForIdle()
        assertShows("Discard your changes?")
        // Nothing is chosen by an Enter.
        typeText("\n")
        press(Key.Enter)
        assertShows("Discard your changes?")
        click("Keep editing")
        assertGone("Discard your changes?")
        assertEquals("pw-example", password)
        leave()
        waitForIdle()
        click("Discard")
        assertGone("Discard your changes?")
    }

    @Test
    fun `whatever takes the place of a changed draft asks first`() {
        runComposeUiTest {
            show()
            assertAsks { click("Cancel") }
            assertNull(editor.state.value)
            assertAsks { press(Key.Escape) }
            assertNull(editor.state.value)
            assertAsks { select("shop") }
            assertNull(editor.state.value)
            assertEquals(SHOP, browser.state.value.selected?.path)
            assertAsks { click("Settings") }
            onNodeWithText("Trusted keys").assertExists()
            assertAsks { ctrl(Key.N) }
            assertEquals("", password)
            assertEquals("", text("Password"))
            assertAsks { click("New entry") }
            assertEquals("", text("Password"))
            assertAsks { isQuitWanted = true }
            assertEquals(1, quits)
        }
    }

    @Test
    fun `without changes nothing asks`() {
        runComposeUiTest {
            show()
            edit()
            click("Cancel")
            assertNull(editor.state.value)
            edit()
            select("mail")
            assertNull(editor.state.value)
            assertEquals(MAIL, browser.state.value.selected?.path)
            click("New entry")
            isQuitWanted = true
            waitForIdle()
            assertEquals(1, quits)
        }
    }

    @Test
    fun `keeping the draft keeps the app, and quitting can be asked for again`() {
        runComposeUiTest {
            show()
            click("New entry")
            type("Login", "me")
            isQuitWanted = true
            waitForIdle()
            press(Key.Escape)
            assertGone("Discard your changes?")
            assertEquals(false, isQuitWanted)
            isQuitWanted = true
            waitForIdle()
            // Another way out takes its place.
            select("shop")
            assertEquals(false, isQuitWanted)
            click("Discard")
            assertEquals(0, quits)
            assertEquals(SHOP, browser.state.value.selected?.path)
        }
    }

    @Test
    fun `what was typed is there again after the screen was left and shown again`() {
        runComposeUiTest {
            show()
            click("New entry")
            type("Name", "work/new")
            type("Password", "pw-example")
            type("Other lines", "note")
            click("Show")
            isShown = false
            waitForIdle()
            // As the window does when it is closed.
            editor.hide()
            isShown = true
            waitForIdle()
            assertEquals("work/new", text("Name"))
            click("Show other lines")
            assertEquals("note", text("Other lines"))
            assertEquals("pw-example", password)
            assertTrue("pw-example" !in semantics())
            click("Show")
            assertEquals("pw-example", text("Password"))
        }
    }

    @Test
    fun `while it asks, Ctrl+S saves as Save does, and goes on`() {
        runComposeUiTest {
            show()
            edit()
            val saves = listOf<Pair<String, () -> Unit>>("one" to { ctrl(Key.S) }, "two" to { click("Save") })
            for ([login, save] in saves) {
                if (editor.state.value == null) edit()
                type("Login", login)
                select("mail")
                assertShows("Discard your changes?")
                save()
                awaitSaved()
                await { browser.state.value.selected?.path == MAIL }
                assertEquals(CONTENT.replace("login: me", "login: $login"), fixture.content(SHOP))
            }
        }
    }

    @Test
    fun `saving a draft whose changes were undone while it asked goes on too`() {
        runComposeUiTest {
            show()
            edit()
            type("Login", "you")
            select("mail")
            type("Login", "me")
            assertShows("Discard your changes?")
            click("Save")
            assertNull(editor.state.value)
            assertEquals(MAIL, browser.state.value.selected?.path)
        }
    }

    @Test
    fun `the question about discarding tells that the last save failed, also in a new window`() {
        runComposeUiTest {
            show()
            edit()
            type("Login", "mine")
            fixture.changeElsewhere(SHOP to "theirs\n")
            val held = fixture.holdSaves()
            click("Save")
            // The window is closed while it is being saved.
            isShown = false
            waitForIdle()
            held.countDown()
            await { draft.phase is EditorPhase.Failed }
            isQuitWanted = true
            isShown = true
            waitForIdle()
            assertShows("Discard your changes?")
            assertShows("Your changes couldn't be saved.")
            assertShows("was changed on another device")

            // Also after the user went on with the draft, which then has another phase.
            click("Keep editing")
            press(Key.Escape)
            type("Login", "mine too")
            select("mail")
            assertShows("Discard your changes?")
            assertShows("Your changes couldn't be saved the last time you tried.")
        }
    }

    @Test
    fun `the question about discarding says nothing about saving when that wasn't tried`() {
        runComposeUiTest {
            show()
            edit()
            type("Login", "mine")
            select("mail")
            assertShows("Discard your changes?")
            assertGone("couldn't be saved")
        }
    }

    // What a save may answer.

    /** Saves, leaves the form in both ways while that waits, and expects to stay there with [message]. */
    private fun ComposeUiTest.assertStaysWhenNotSaved(message: String, isExpected: (EditorPhase) -> Boolean) {
        for (leave in listOf({ select("mail") }, { isQuitWanted = true })) {
            val held = fixture.holdSaves()
            try {
                click("Save")
                leave()
                waitForIdle()
                assertEquals(EditorPhase.Saving, draft.phase)
            } finally {
                held.countDown()
            }
            await { isExpected(draft.phase) }
            assertGone("Discard your changes?")
            assertShows(message)
            assertEquals(false, isQuitWanted)
            assertEquals(0, quits)
            assertEquals("mine", draft.draft.login)
            assertEquals(SHOP, browser.state.value.selected?.path)
        }
    }

    @Test
    fun `a save that fails after something else was chosen is told about, and nothing is left`() {
        runComposeUiTest {
            show()
            edit()
            type("Login", "mine")
            fixture.paths.store.resolve("$SHOP.gpg").appendText("changed")
            val message = "$SHOP was changed on another device"
            assertStaysWhenNotSaved(message) { it is EditorPhase.Failed }

            // The same failure again, from the question.
            select("mail")
            assertShows("Discard your changes?")
            click("Save")
            await { onAllNodesWithText(message, substring = true).fetchSemanticsNodes().isNotEmpty() }
            assertGone("Discard your changes?")
            assertEquals(SHOP, browser.state.value.selected?.path)
            // Leaving after that asks as before.
            select("mail")
            click("Discard")
            assertEquals(MAIL, browser.state.value.selected?.path)
        }
    }

    @Test
    fun `a question about expired keys is asked after something else was chosen, and nothing is left`() {
        runComposeUiTest {
            show(recipients = listOf(EditFixture.testKey, EditFixture.expiredKey))
            edit()
            type("Login", "mine")
            assertStaysWhenNotSaved("Encrypt to the expired key anyway?") { it is EditorPhase.ConfirmExpired }
            click("Encrypt anyway")
            awaitSaved()
            assertEquals(CONTENT.replace("login: me", "login: mine"), fixture.content(SHOP))
            assertEquals(SHOP, browser.state.value.selected?.path)
        }
    }

    @Test
    fun `an entry that was changed elsewhere can be replaced, or mine discarded`() {
        runComposeUiTest {
            show()
            edit()
            type("Login", "mine")
            fixture.changeElsewhere(SHOP to "other\n")
            click("Save")
            await { draft.phase is EditorPhase.Failed }
            assertShows("$SHOP was changed on another device, or by another program, since you opened it.")
            assertShows("The other version stays in the git history.")
            typeText("\n")
            press(Key.Enter)
            assertEquals("other\n", fixture.content(SHOP))
            click("Replace it with mine")
            awaitSaved()
            assertEquals(CONTENT.replace("login: me", "login: mine"), fixture.content(SHOP))

            edit()
            type("Login", "again")
            fixture.changeElsewhere(SHOP to "newest\n")
            click("Save")
            await { draft.phase is EditorPhase.Failed }
            click("Discard mine")
            assertNull(editor.state.value)
            assertEquals("newest\n", fixture.content(SHOP))
        }
    }

    @Test
    fun `an entry that was deleted elsewhere can be saved as a new one`() {
        runComposeUiTest {
            show()
            edit()
            type("Login", "mine")
            fixture.changeElsewhere(SHOP to null)
            click("Save")
            await { draft.phase is EditorPhase.Failed }
            assertShows("$SHOP is no longer in the store.")
            click("Save as a new entry")
            awaitSaved()
            assertEquals(CONTENT.replace("login: me", "login: mine"), fixture.content(SHOP))
        }
    }

    @Test
    fun `an expired key asks first, and says how to renew it`() {
        runComposeUiTest {
            show(recipients = listOf(EditFixture.testKey, EditFixture.expiredKey))
            edit()
            type("Login", "you")
            click("Save")
            await { draft.phase is EditorPhase.ConfirmExpired }
            onNodeWithText("Encrypt to the expired key anyway? The app doesn't ask again until", substring = true)
                .assertIsDisplayed()
                .assertTextContains("The encryption key of ${EditFixture.expiredKey.recipient}", substring = true)
            // The warning about the key says so too, among other things.
            onNodeWithText("Renew it and commit the new public key to .gpg-identities/.").assertIsDisplayed()
            click("Cancel")
            assertEquals(EditorPhase.Editing, draft.phase)
            assertEquals(CONTENT, fixture.content(SHOP))

            click("Save")
            await { draft.phase is EditorPhase.ConfirmExpired }
            select("mail")
            assertShows("Discard your changes?")
            assertShows("Your changes haven't been saved: the encryption key of ${EditFixture.expiredKey.recipient} has")
            click("Keep editing")
            click("Encrypt anyway")
            awaitSaved()
            assertEquals(CONTENT.replace("login: me", "login: you"), fixture.content(SHOP))
        }
    }

    @Test
    fun `an error stays with the form, and goes with the next change`() {
        runComposeUiTest {
            show()
            click("New entry")
            type("Name", SHOP)
            type("Password", "pw")
            click("Save")
            await { draft.phase is EditorPhase.Failed }
            assertShows("There is an entry $SHOP already. Choose another name.")
            type("Name", "personal/other")
            assertGone("already")
            click("Save")
            awaitSaved()
        }
    }

    @Test
    fun `a change that the files don't have yet counts as saved`() {
        runComposeUiTest {
            show()
            edit()
            type("Login", "you")
            fixture.blockFiles()
            click("Save")
            awaitSaved()
            assertShows("The change is saved, so don't make it again.")
            onNodeWithText("Save").assertDoesNotExist()
            // The sync that follows fails for the same reason, which must not look as if the change did.
            await { fixture.main.syncState?.value?.lastError != null }
            onNodeWithText("Git failed", substring = true).assertDoesNotExist()
        }
    }

    @Test
    fun `while saving the form is read-only, and what was chosen then waits for it`() {
        runComposeUiTest {
            show()
            edit()
            type("Login", "you")
            type("Password", "new-example")
            val held = fixture.holdChanges()
            try {
                click("Save")
                assertEquals(EditorPhase.Saving, draft.phase)
                assertShows("Saving…")
                onNodeWithText("Save").assertIsNotEnabled()
                for ([label, text] in listOf("Login" to "you", "Password" to "•".repeat("new-example".length))) {
                    field(label).performScrollTo().requestFocus()
                    typeText("X")
                    ctrl(Key.Z)
                    assertEquals(text, text(label))
                }
                select("mail")
                assertGone("Discard your changes?")
                assertEquals(EditorPhase.Saving, draft.phase)
            } finally {
                held.countDown()
            }
            awaitSaved()
            await { browser.state.value.selected?.path == MAIL }
            assertEquals("new-example\nlogin: you\nurl: https://example.com\nnote\n", fixture.content(SHOP))
        }
    }

    // The PIN.

    @Test
    fun `typing a PIN that is asked for meanwhile never reaches the form`() {
        runComposeUiTest {
            show()
            click("New entry")
            type("Password", "pw")
            for (label in listOf("Name", "Password", "Login", "URL", "Other lines")) {
                field(label).performScrollTo().requestFocus()
                val insert = field(label).fetchSemanticsNode().config[SemanticsActions.InsertTextAtCursor].action
                mainClock.autoAdvance = false
                val asking = fixture.askForPin()
                waitUntil(timeoutMillis = 10_000) { browser.state.value.phase is QuickPhase.Pin }
                // Not even a frame between the prompt and the PIN.
                typeText("739164")
                // As an input method does.
                runOnUiThread { insert?.invoke(AnnotatedString("739164")) }
                mainClock.autoAdvance = true
                waitForIdle()
                assertTrue("739164" !in semantics(), label)
                press(Key.Escape)
                typeText("852\n")
                waitForIdle()
                assertEquals(Draft("", "", "", ""), draft.draft, label)
                assertEquals("pw", password, label)
                asking.cancel()
            }
        }
    }

    // Renaming and deleting.

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "Windows can't have such a name")
    fun `an entry is renamed, with a warning that doesn't keep it from that`() {
        runComposeUiTest {
            show()
            select("shop")
            click("Rename")
            field("New name").assertIsFocused()
            assertEquals(SHOP, text("New name"))
            type("New name", MAIL)
            click("Rename")
            await { (browser.changing.value as? ChangeState.Renaming)?.error != null }
            assertShows("There is an entry $MAIL already. Choose another name.")
            type("New name", "work/a:b")
            assertShows("Some of your devices may not be able to have this entry")
            press(Key.Enter)
            await { browser.state.value.selected?.path == "work/a:b" }
            assertEquals(listOf(MAIL, "work/a:b"), fixture.listed)
            onNodeWithText("New name").assertDoesNotExist()
        }
    }

    @Test
    fun `a name that isn't changed is no change`() {
        runComposeUiTest {
            show()
            select("shop")
            click("Rename")
            press(Key.Enter)
            assertNull(browser.changing.value)
            assertEquals(SHOP, browser.state.value.selected?.path)
            assertEquals(listOf(MAIL, SHOP), fixture.listed)
        }
    }

    @Test
    fun `an entry is deleted only after a yes`() {
        runComposeUiTest {
            show()
            select("shop")
            click("Delete")
            assertShows("Delete $SHOP? It stays in the git history.")
            typeText("\n")
            press(Key.Enter)
            assertNotNull(browser.changing.value)
            press(Key.Escape)
            assertNull(browser.changing.value)
            click("Delete")
            click("Cancel")
            assertNull(browser.changing.value)
            assertEquals(listOf(MAIL, SHOP), fixture.listed)
            click("Delete")
            click("Delete")
            await { fixture.listed == listOf(MAIL) }
        }
    }

    @Test
    fun `a deletion that the files don't have yet counts as done`() {
        runComposeUiTest {
            show()
            select("shop")
            click("Delete")
            fixture.blockFiles()
            click("Delete")
            await { browser.changing.value == null }
            assertShows("The change is saved, so don't make it again.")
        }
    }

    @Test
    fun `a deletion that fails after another entry was selected is told about until it is dismissed`() {
        runComposeUiTest {
            show()
            select("shop")
            click("Unlock")
            await { browser.state.value.entry != null }
            click("Delete")
            val held = fixture.holdChanges()
            click("Delete")
            select("mail")
            assertNull(browser.changing.value)
            fixture.paths.store.resolve("$SHOP.gpg").appendText("changed")
            held.countDown()
            await { browser.failedChange.value != null }
            assertShows("$SHOP wasn't deleted. $SHOP was changed on another device")
            // Also while something else is shown.
            click("Settings")
            assertShows("$SHOP wasn't deleted.")
            click("Dismiss")
            assertGone("wasn't deleted")
        }
    }

    private companion object {
        const val SHOP = "personal/shop"
        const val MAIL = "personal/mail"
        const val CONTENT = "hunter2-example\nlogin: me\nurl: https://example.com\nnote\n"
    }
}
