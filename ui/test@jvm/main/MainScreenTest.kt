package no.rosbach.pass.ui.main

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import no.rosbach.pass.app.copy.Copied
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.text.message
import no.rosbach.pass.core.errors.CardUnavailableReason.NO_CARD
import no.rosbach.pass.core.errors.CardUnavailableReason.NO_SERVICE
import no.rosbach.pass.core.errors.ClipboardBusy
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.ui.AppTheme
import no.rosbach.pass.ui.quick.PopupFixture
import no.rosbach.pass.ui.semantics
import no.rosbach.pass.ui.typeText
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** With a real store and a simulated card, but no clone. */
@OptIn(ExperimentalTestApi::class)
@Timeout(60)
class MainScreenTest {
    @TempDir
    lateinit var directory: Path

    private lateinit var fixture: PopupFixture
    private val browser get() = fixture.main.browser
    private val state get() = browser.state.value
    private var quits = 0
    private var waitingCopy: Copied? by mutableStateOf(null)

    @AfterTest
    fun stop() = fixture.close()

    private fun ComposeUiTest.show(
        content: String = "hunter2-example\nlogin: me\nurl: https://example.com\notpauth://totp/example\n",
        names: List<String> = listOf("personal/mail", "personal/shop", "work/mail"),
        isClone: Boolean = false,
        needsHandOver: Boolean = false,
        window: @Composable (@Composable () -> Unit) -> Unit = { it() },
    ) {
        fixture = PopupFixture(directory, content, isClone, needsHandOver)
        fixture.start(names)
        setContent {
            window {
                AppTheme { Box(Modifier.size(720.dp, 480.dp)) { MainScreen(fixture.main, waitingCopy) { quits++ } } }
            }
        }
        await { state.hits.size == names.size }
    }

    private fun ComposeUiTest.await(condition: () -> Boolean) {
        waitUntil(timeoutMillis = 10_000) { condition() }
        waitForIdle()
    }

    private fun ComposeUiTest.click(text: String) = onNodeWithText(text).performClick()
    private fun ComposeUiTest.press(key: Key) = onRoot().performKeyInput { pressKey(key) }
    private fun ComposeUiTest.searchField() = onNode(hasContentDescription("Search") and hasSetTextAction())
    private fun ComposeUiTest.query() =
        searchField().fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private fun ComposeUiTest.pinField() = onNode(PASSWORD_FIELD)
    private fun ComposeUiTest.dots() = pinField().fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    /** Clicks on the entry whose name without the profile is [leaf], which must be there once. */
    private fun ComposeUiTest.select(leaf: String) {
        onNodeWithText(leaf, useUnmergedTree = true).performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.unlock(leaf: String = "shop") {
        select(leaf)
        click("Unlock")
        if (state.phase is QuickPhase.Pin) typeText("123456\n")
        await { state.entry != null && state.phase == QuickPhase.Searching }
    }

    /** [typed] can't be read anywhere, and neither the search nor any other field has the focus. */
    private fun ComposeUiTest.assertNotReadable(typed: String) {
        waitForIdle()
        assertTrue(typed !in semantics(), semantics())
        assertEquals("", query())
    }

    // The entry.

    @Test
    fun `selecting shows the name, and nothing is decrypted`() {
        runComposeUiTest {
            show()
            onNodeWithText("Choose an entry to see it here.").assertIsDisplayed()
            select("shop")
            onNodeWithText("personal/shop").assertIsDisplayed()
            onNodeWithText("Unlock").assertIsDisplayed()
            assertNull(state.entry)
            pinField().assertDoesNotExist()
        }
    }

    @Test
    fun `the password isn't in the semantics tree until shown`() {
        runComposeUiTest {
            show()
            unlock()
            assertTrue("hunter2" !in semantics())

            click("Show")
            onNodeWithText("hunter2-example").assertIsDisplayed()

            click("Hide")
            assertTrue("hunter2" !in semantics())
        }
    }

    @Test
    fun `other lines are hidden at first`() {
        runComposeUiTest {
            show()
            unlock()
            onNodeWithText("me").assertIsDisplayed()
            onNodeWithText("https://example.com").assertIsDisplayed()
            assertTrue("otpauth" !in semantics())

            onNodeWithText("Show all lines").performScrollTo().performClick()
            onNodeWithText("otpauth://totp/example").performScrollTo().assertIsDisplayed()

            onNodeWithText("Hide all lines").performScrollTo().performClick()
            assertTrue("otpauth" !in semantics())
        }
    }

    @Test
    fun `without other lines there is nothing more to show`() {
        runComposeUiTest {
            show("secret\nuser: me\n")
            unlock()
            onNodeWithText("me").assertIsDisplayed()
            onNodeWithText("Show all lines").assertDoesNotExist()
            onNodeWithText("URL").assertDoesNotExist()
        }
    }

    @Test
    fun `a password with characters that can't be seen says so, and is copied as it is`() {
        runComposeUiTest {
            show("pa\u200Bss\u202E \nnote \u200B\n")
            unlock()
            click("Show")
            onNodeWithText("pa\uFFFDss\uFFFD\uFFFD").assertIsDisplayed()
            onNodeWithText("The password has characters that can't be seen", substring = true).assertIsDisplayed()
            click("Copy")
            assertEquals("pa\u200Bss\u202E ", fixture.clipboard)

            onNodeWithText("Show all lines").performScrollTo().performClick()
            onNodeWithText("note \uFFFD").assertExists()
        }
    }

    @Test
    fun `selecting another entry or opening the settings hides it`() {
        runComposeUiTest {
            show()
            unlock()
            click("Show")
            searchField().requestFocus()
            press(Key.DirectionDown)
            waitForIdle()
            assertEquals("work/mail", state.selected?.path)
            assertTrue("hunter2" !in semantics())
            assertNull(state.entry)

            unlock()
            onNodeWithText("Show").assertIsDisplayed()
            click("Settings")
            assertNull(state.entry)
            onNodeWithText("Trusted keys").assertExists()
            click("Close settings")
            onNodeWithText("Unlock").assertIsDisplayed()
        }
    }

    @Test
    fun `each field is copied, also without unlocking`() {
        runComposeUiTest {
            show()
            fixture.unlock()
            select("shop")
            for ([label, expected] in listOf(
                "Copy password" to "hunter2-example", "Copy login" to "me", "Copy URL" to "https://example.com",
            )) {
                click(label)
                await { fixture.clipboard == expected && state.phase == QuickPhase.Searching }
            }
            assertNull(state.entry)
            onNodeWithText("Copied. Cleared from the clipboard in", substring = true).assertIsDisplayed()
        }
    }

    @Test
    fun `it says that something was copied only when others can get it, and until then what that takes`() {
        runComposeUiTest {
            show(needsHandOver = true)
            fixture.unlock()
            select("shop")
            val copies = mutableListOf<Copied>()
            val collecting = fixture.scope.launch(start = CoroutineStart.UNDISPATCHED) {
                browser.copied.collect { copies += it }
            }
            click("Copy password")
            await { copies.isNotEmpty() && state.phase == QuickPhase.Searching }
            onNodeWithText("Copied.", substring = true).assertDoesNotExist()

            waitingCopy = copies.single()
            waitForIdle()
            onNodeWithText("Ready to copy from personal/shop. Click this window to finish.").assertIsDisplayed()
            onNodeWithText("Copied.", substring = true).assertDoesNotExist()

            waitingCopy = null
            assertTrue(fixture.clipboardModel.handedOver(copies.single().number))
            waitForIdle()
            onNodeWithText("Copied. Cleared from the clipboard in", substring = true).assertIsDisplayed()
            onNodeWithText("Ready to copy", substring = true).assertDoesNotExist()

            fixture.clipboardModel.clearNow()
            browser.notDelivered(copies.single())
            waitForIdle()
            onNodeWithText(ClipboardBusy.message()).assertIsDisplayed()
            collecting.cancel()
        }
    }

    @Test
    fun `without a card it says to connect one, and that can be cancelled`() {
        runComposeUiTest {
            show()
            fixture.missing = NO_CARD
            select("shop")
            click("Unlock")
            await { state.phase is QuickPhase.WaitingForCard }
            onNodeWithText("Insert or tap your YubiKey.").assertIsDisplayed()

            click("Cancel")
            onNodeWithText("Unlock").assertIsDisplayed()
        }
    }

    @Test
    fun `an entry that a sync deleted goes away`() {
        runComposeUiTest {
            show()
            unlock()
            click("Show")
            fixture.paths.store.resolve("personal/shop.gpg").deleteExisting()
            val _ = runBlocking { fixture.store.refresh() }
            await { state.selected == null }
            onNodeWithText("Choose an entry to see it here.").assertIsDisplayed()
            assertTrue("hunter2" !in semantics())
        }
    }

    // The PIN.

    @Test
    fun `a PIN typed at once goes to its field, also when the search had the focus`() {
        runComposeUiTest {
            show()
            val ready = fixture.slowCard()
            select("shop")
            searchField().requestFocus()
            val insert = searchField().fetchSemanticsNode().config[SemanticsActions.InsertTextAtCursor].action
            mainClock.autoAdvance = false
            onNodeWithText("Unlock").performClick()
            // Not even a frame between the click and the PIN.
            typeText("739164")
            // Letters that no hash code has, as the semantics are full of those.
            runOnUiThread { insert?.invoke(AnnotatedString("zq8")) }
            mainClock.autoAdvance = true
            waitForIdle()

            pinField().assertIsFocused()
            assertEquals("••••••", dots())
            for (typed in listOf("739164", "zq8")) assertTrue(typed !in semantics(), "$typed is in ${semantics()}")
            press(Key.Escape)
            assertNotReadable("739164")
            ready.countDown()
        }
    }

    @Test
    fun `when the PIN field goes away while typing, the rest goes nowhere`() {
        runComposeUiTest {
            show()
            fixture.missing = NO_CARD
            val ready = fixture.slowCard()
            select("shop")
            searchField().requestFocus()
            click("Unlock")
            typeText("739")
            ready.countDown()
            await { state.phase is QuickPhase.WaitingForCard }
            typeText("739164\n")
            assertNotReadable("739164")

            // The same for one from elsewhere, with the focus in the search field before it.
            click("Cancel")
            fixture.missing = null
            searchField().requestFocus()
            val _ = fixture.useCardElsewhere()
            await { state.phase is QuickPhase.Pin }
            typeText("739")
            runOnIdle { assertTrue(browser.back()) }
            await { state.phase == QuickPhase.Searching }
            typeText("739164\n")
            assertNotReadable("739164")
            assertEquals(QuickPhase.Searching, state.phase)
        }
    }

    @Test
    fun `when unlocking fails while the PIN is typed, the rest goes nowhere`() {
        runComposeUiTest {
            show()
            fixture.missing = NO_SERVICE
            val ready = fixture.slowCard()
            select("shop")
            searchField().requestFocus()
            click("Unlock")
            typeText("739")
            ready.countDown()
            await { state.phase is QuickPhase.Failed }
            typeText("739164\n")
            assertNotReadable("739164")
            assertTrue(state.phase is QuickPhase.Failed, "the error stays")

            press(Key.Escape)
            typeText("739164\n")
            assertNotReadable("739164")
            // Only when the user goes there.
            searchField().requestFocus()
            typeText("sh")
            assertEquals("sh", query())
        }
    }

    @Test
    fun `after a wrong PIN another one can be typed, and once it is blocked typing goes nowhere`() {
        runComposeUiTest {
            show()
            select("shop")
            searchField().requestFocus()
            click("Unlock")
            for (left in 2 downTo 1) {
                typeText("654321\n")
                await { (state.phase as? QuickPhase.Pin)?.error == WrongPin(left) }
            }
            onNodeWithText("Wrong PIN. 1 attempt left before the PIN is blocked.").assertIsDisplayed()
            onNodeWithText("personal/shop").assertIsDisplayed()
            typeText("654321\n")
            await { state.phase is QuickPhase.Failed }
            typeText("739164\n")
            assertNotReadable("739164")
            onNodeWithText("The PIN is blocked.", substring = true).assertIsDisplayed()
        }
    }

    @Test
    fun `Tab reaches Cancel, which Enter presses, and Esc cancels too`() {
        runComposeUiTest {
            show()
            select("shop")
            click("Unlock")
            press(Key.Tab)
            onNodeWithText("Cancel").assertIsFocused()
            press(Key.Tab)
            pinField().assertIsFocused()
            press(Key.Tab)
            press(Key.Enter)
            await { state.phase == QuickPhase.Searching }

            click("Unlock")
            pinField().assertIsFocused()
            press(Key.Escape)
            await { state.phase == QuickPhase.Searching }
        }
    }

    @Test
    fun `Enter pressed twice after the PIN doesn't show the password`() {
        runComposeUiTest {
            show()
            select("shop")
            click("Unlock")
            typeText("123456\n\n")
            await { state.entry != null }
            typeText("\n\n")
            waitForIdle()
            assertNotNull(state.entry)
            assertTrue("hunter2" !in semantics())
            press(Key.Tab)
            onNodeWithText("Show").assertIsFocused()
        }
    }

    // When what has the focus goes away.

    /** The focus is where a PIN goes nowhere, and where Tab goes on to [next]. */
    private fun ComposeUiTest.assertResting(next: String) {
        onNode(isFocused()).assertExists()
        typeText("739164\n")
        assertNotReadable("739164")
        press(Key.Tab)
        onNodeWithText(next).assertIsFocused()
    }

    @Test
    fun `when the entry is cleared, the focus isn't lost with its buttons`() {
        runComposeUiTest {
            show()
            unlock()
            onNodeWithText("Show").requestFocus()
            runOnIdle { browser.hide() }
            waitForIdle()
            assertResting("Unlock")
        }
    }

    @Test
    fun `when Cancel goes away, Esc still reaches the screen`() {
        runComposeUiTest {
            show()
            fixture.missing = NO_CARD
            select("shop")
            click("Unlock")
            await { state.phase is QuickPhase.WaitingForCard }
            onNodeWithText("Cancel").requestFocus()
            fixture.missing = NO_SERVICE
            await { state.phase is QuickPhase.Failed }

            press(Key.Escape)
            assertEquals(QuickPhase.Searching, state.phase)
            assertResting("Unlock")
        }
    }

    @Test
    fun `when Save goes away, Esc still closes the settings`() {
        runComposeUiTest {
            show()
            click("Settings")
            onNode(hasContentDescription("Clear the clipboard after", substring = true)).performTextReplacement("33")
            onNodeWithText("Save").requestFocus()
            press(Key.Enter)
            await { fixture.settings.current.value.clipboardSeconds == 33 }
            onNodeWithText("Save").assertDoesNotExist()

            press(Key.Escape)
            onNodeWithText("Close settings").assertDoesNotExist()
        }
    }

    @Test
    fun `when a focused button goes away as the PIN is asked for, that goes to its field`() {
        runComposeUiTest {
            show()
            unlock()
            onNodeWithText("Show").requestFocus()
            fixture.main.forgetPin()
            await { !fixture.main.pinCached.value }
            runOnIdle {
                browser.hide()
                browser.unlock()
            }
            await { state.phase is QuickPhase.Pin }
            typeText("739164")
            pinField().assertIsFocused()
            assertEquals("••••••", dots())
        }
    }

    @Test
    fun `the focus never goes to something that isn't there`() {
        val out = System.out
        val printed = ByteArrayOutputStream()
        System.setOut(PrintStream(printed, true))
        try {
            runComposeUiTest {
                var isOpen by mutableStateOf(true)
                show { if (isOpen) it() }
                unlock()
                // The place of the entry goes away with it, while it is where the focus rests.
                browser.hide()
                click("Settings")
                fixture.main.forgetPin()
                await { !fixture.main.pinCached.value }
                runOnIdle {
                    browser.select(state.hits.first().name)
                    browser.unlock()
                }
                await { state.phase is QuickPhase.Pin }
                pinField().assertIsFocused()
                press(Key.Escape)
                waitForIdle()

                // And everything goes away with the window.
                runOnIdle { browser.unlock() }
                await { state.phase is QuickPhase.Pin }
                isOpen = false
                waitForIdle()
            }
        } finally {
            System.setOut(out)
        }
        // Compose only warns about it.
        assertTrue("FocusRequester" !in printed.toString(), printed.toString())
    }

    // The list.

    @Test
    fun `it starts in the search field, and arrows select from there`() {
        runComposeUiTest {
            show()
            searchField().assertIsFocused()
            typeText("mail")
            await { state.hits.size == 2 }
            press(Key.DirectionDown)
            assertEquals("work/mail", state.selected?.path)
            press(Key.DirectionDown)
            press(Key.DirectionDown)
            assertEquals("personal/mail", state.selected?.path)
            press(Key.DirectionUp)
            press(Key.DirectionDown)

            typeText("zz")
            await { state.hits.isEmpty() }
            onNodeWithText("Nothing found.").assertIsDisplayed()
            onNodeWithText("personal/mail").assertIsDisplayed()
        }
    }

    @Test
    fun `a profile limits the list`() {
        runComposeUiTest {
            show()
            onNode(hasText("work") and hasText("mail").not()).performClick()
            await { state.profile == "work" && state.hits.size == 1 }
            click("All")
            await { state.hits.size == 3 }
        }
    }

    @Test
    fun `Tab goes through everything`() {
        runComposeUiTest {
            show()
            unlock()
            val seen = mutableSetOf<String>()
            repeat(20) {
                press(Key.Tab)
                waitForIdle()
                val config = onNode(isFocused()).fetchSemanticsNode().config
                seen += config.getOrNull(SemanticsProperties.ContentDescription)?.joinToString()
                    ?: config.getOrNull(SemanticsProperties.Text)?.joinToString() ?: "?"
            }
            val expected = setOf(
                "Search", "All", "personal", "work", "Entries", "Settings", "Show", "Copy", "Show all lines",
            )
            assertEquals(emptySet(), expected - seen)
        }
    }

    @Test
    fun `all key warnings show, the most urgent first`() {
        runComposeUiTest {
            show()
            onNodeWithText("The store has no key", substring = true).assertDoesNotExist()
            // The test key is there, but isn't trusted. The others aren't there.
            fixture.paths.store.resolve(".gpg-id")
                .writeText("${fixture.recipient}\nb@example.invalid\na@example.invalid\n")
            fixture.paths.store.resolve(".gpg-identities").createDirectories().resolve("test.asc")
                .writeBytes(fixture.publicKey)
            runBlocking { fixture.store.refresh() }.throwIfError()
            waitForIdle()

            val texts = listOf(
                "The store has no key to encrypt to a@example.invalid with. Commit the public key to .gpg-identities/.",
                "The store has no key to encrypt to b@example.invalid with. Commit the public key to .gpg-identities/.",
                "You haven't trusted the key of ${fixture.recipient}.",
            )
            val tops = texts.map { onNodeWithText(it, substring = true).fetchSemanticsNode().positionInRoot.y }
            assertEquals(tops.sorted(), tops)
            assertEquals(texts.size, tops.toSet().size)
            for (text in texts) onNodeWithText(text, substring = true).performScrollTo().assertIsDisplayed()
        }
    }

    @Test
    fun `another YubiKey is offered in the settings only where it can work, and says why it didn't`() {
        runComposeUiTest {
            show(isClone = true)
            fixture.missing = NO_CARD
            click("Settings")
            onNodeWithText("Use this YubiKey").performScrollTo().performClick()
            await { !fixture.main.isSyncing.value }
            onNodeWithText("Insert or tap your YubiKey.").assertIsDisplayed()
        }
    }

    @Test
    fun `in a store that isn't a clone, it says so`() {
        runComposeUiTest {
            show()
            onNodeWithText("Passwords can still be read, but entries can't be changed.").assertIsDisplayed()
        }
    }

    private companion object {
        val PASSWORD_FIELD = SemanticsMatcher.keyIsDefined(SemanticsProperties.Password)
    }
}
