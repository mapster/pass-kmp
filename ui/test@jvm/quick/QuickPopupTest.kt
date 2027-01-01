package no.rosbach.pass.ui.quick

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.isSelected
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.store.KeyWarning
import no.rosbach.pass.core.errors.CardUnavailableReason.NO_CARD
import no.rosbach.pass.core.errors.CardUnavailableReason.NO_SERVICE
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.RemoteUnreachable
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.sync.ConflictVersion
import no.rosbach.pass.core.sync.ConflictedFile
import no.rosbach.pass.core.sync.SyncState
import no.rosbach.pass.crypto.keys.SubkeyUsage
import no.rosbach.pass.ui.AppTheme
import no.rosbach.pass.ui.components.LocalClock
import no.rosbach.pass.ui.edit.EditFixture
import no.rosbach.pass.ui.semantics
import no.rosbach.pass.ui.typeText
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

@OptIn(ExperimentalTestApi::class)
@Timeout(60)
class QuickPopupTest {
    @TempDir
    lateinit var directory: Path

    private val fixture by lazy { PopupFixture(directory) }
    private val model get() = fixture.model
    private val focus = FocusRequester()
    private var closed = 0

    @AfterTest
    fun stop() = fixture.close()

    private fun ComposeUiTest.show(
        names: List<String> = listOf("personal/mail", "personal/shop", "work/mail"),
        isMac: Boolean = false,
    ) {
        fixture.start(names)
        setContent {
            CompositionLocalProvider(LocalIsMac provides isMac) {
                AppTheme { Box(Modifier.size(640.dp, 420.dp)) { QuickPopup(model, { closed++ }, focus) } }
            }
        }
        waitUntil { model.state.value.hits.size == names.size }
        waitForIdle()
    }

    private fun ComposeUiTest.press(keys: List<Key>, with: Key? = null) = onRoot().performKeyInput {
        for (key in keys) if (with == null) pressKey(key) else withKeyDown(with) { pressKey(key) }
    }

    private fun ComposeUiTest.await(condition: () -> Boolean) {
        waitUntil(timeoutMillis = 10_000) { condition() }
        waitForIdle()
    }

    private fun ComposeUiTest.searchField() = onNode(hasContentDescription("Search"))
    private fun ComposeUiTest.pinField() = onNode(PASSWORD_FIELD)
    private fun ComposeUiTest.query() =
        searchField().fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    private val selected get() = model.state.value.let { it.hits[it.selected].name.path }

    private fun ComposeUiTest.awaitPin() {
        await { model.state.value.phase is QuickPhase.Pin }
        pinField().assertIsFocused()
    }

    // Keys.

    @Test
    fun `Enter copies the password`() = copies("secret", Key.Enter)

    @Test
    fun `Shift and Enter copies the login`() = copies("me", Key.Enter, with = Key.ShiftLeft)

    @Test
    fun `Ctrl and Enter copies the URL`() = copies("example.com", Key.Enter, with = Key.CtrlLeft)

    @Test
    fun `on macOS it is Cmd and Enter`() = copies("example.com", Key.Enter, with = Key.MetaLeft, isMac = true)

    private fun copies(expected: String, key: Key, with: Key? = null, isMac: Boolean = false) {
        runComposeUiTest {
            show(isMac = isMac)
            fixture.unlock()
            press(listOf(key), with = with)
            await { fixture.clipboard != null }
            assertEquals(expected, fixture.clipboard)
        }
    }

    @Test
    fun `the other of Ctrl and Cmd with Enter does nothing`() {
        runComposeUiTest {
            show()
            press(listOf(Key.Enter), with = Key.MetaLeft)
            assertEquals(QuickPhase.Searching, model.state.value.phase)
        }
    }

    @Test
    fun `Up and Down move, and so do Ctrl with P, N, K and J`() {
        runComposeUiTest {
            show()
            val moves = listOf(
                Triple(Key.DirectionDown, null, 1), Triple(Key.DirectionUp, null, 0),
                Triple(Key.N, Key.CtrlLeft, 1), Triple(Key.P, Key.CtrlLeft, 0),
                Triple(Key.J, Key.CtrlLeft, 1), Triple(Key.K, Key.CtrlLeft, 0),
            )
            for ([key, with, expected] in moves) {
                press(listOf(key), with = with)
                waitForIdle()
                assertEquals(expected, model.state.value.selected, "$key")
            }
            assertEquals("", query())
        }
    }

    @Test
    fun `Tab goes to the next profile, and the search field keeps the focus`() {
        runComposeUiTest {
            show()
            press(listOf(Key.Tab))
            await { model.state.value.profile == "personal" }
            assertEquals(2, model.state.value.hits.size)
            searchField().assertIsFocused()
        }
    }

    @Test
    fun `Esc goes back, and closes when there is nothing to go back from`() {
        runComposeUiTest {
            show()
            press(listOf(Key.Enter))
            awaitPin()

            press(listOf(Key.Escape))
            await { model.state.value.phase == QuickPhase.Searching }
            assertEquals(0, closed)
            searchField().assertIsFocused()

            press(listOf(Key.Escape))
            assertEquals(1, closed)
        }
    }

    // Typing.

    @Test
    fun `letters typed at once are all kept`() {
        runComposeUiTest {
            show()
            mainClock.autoAdvance = false
            typeText("personalsh")
            mainClock.autoAdvance = true

            await { model.state.value.hits.size == 1 }
            assertEquals("personalsh", query())
            assertEquals("personal/shop", selected)
        }
    }

    @Test
    fun `letters and Enter at once copy what was typed for`() {
        runComposeUiTest {
            show()
            fixture.unlock()
            mainClock.autoAdvance = false
            typeText("work\n")
            mainClock.autoAdvance = true

            await { fixture.copied.isNotEmpty() }
            assertEquals(listOf("work/mail"), fixture.copied)
        }
    }

    @Test
    fun `opening it empties the search field, and keeps what is typed right after`() {
        runComposeUiTest {
            show()
            typeText("sh")
            await { model.state.value.hits.size == 1 }

            mainClock.autoAdvance = false
            model.opened()
            typeText("wo")
            mainClock.autoAdvance = true

            await { model.state.value.hits.size == 1 && selected == "work/mail" }
            assertEquals("wo", query())
            press(listOf(Key.Z), with = Key.CtrlLeft)
            waitForIdle()
            assertTrue("sh" !in query())
        }
    }

    // The PIN.

    @Test
    fun `Enter in the PIN field sends the PIN, not the search`() {
        runComposeUiTest {
            show()
            typeText("sh")
            press(listOf(Key.Enter))
            awaitPin()

            typeText("123456")
            press(listOf(Key.Enter))

            await { fixture.copied.isNotEmpty() }
            assertEquals(listOf("personal/shop"), fixture.copied)
            assertEquals("secret", fixture.clipboard)
            assertEquals("sh", query())
            searchField().assertIsFocused()
        }
    }

    /** The search field has only [query], also after undoing, and [typed] is nowhere. */
    private fun ComposeUiTest.assertNotReadable(typed: String, query: String) {
        waitForIdle()
        assertTrue(typed !in semantics(), semantics())
        assertEquals(query, query())
        assertTrue(model.state.value.hits.isNotEmpty(), "that wasn't searched for")
    }

    private fun ComposeUiTest.dots() = pinField().fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    @Test
    fun `a PIN typed at once waits in its field for a slow card`() {
        runComposeUiTest {
            show()
            val ready = fixture.slowCard()
            mainClock.autoAdvance = false
            // Not even a frame between the Enter that copies and the PIN.
            typeText("sh\n739164")
            mainClock.autoAdvance = true
            waitForIdle()
            pinField().assertIsFocused()
            assertEquals("••••••", dots())
            assertNotReadable("739164", "sh")

            typeText("82")
            assertEquals("••••••••", dots())
            press(listOf(Key.Backspace, Key.Backspace))
            assertEquals("••••••", dots())
            assertNotReadable("739164", "sh")
            assertEquals(emptyList(), fixture.copied)
            ready.countDown()
        }
    }

    @Test
    fun `text that comes without keys doesn't get into the search field either`() {
        runComposeUiTest {
            show()
            val ready = fixture.slowCard()
            val insert = searchField().fetchSemanticsNode().config[SemanticsActions.InsertTextAtCursor].action
            mainClock.autoAdvance = false
            typeText("sh\n")
            // As an input method does, before the PIN field shows.
            runOnUiThread { insert?.invoke(AnnotatedString("739164")) }
            mainClock.autoAdvance = true
            assertNotReadable("739164", "sh")
            ready.countDown()
        }
    }

    @Test
    fun `a PIN and Enter at once are kept until the card is ready`() {
        runComposeUiTest {
            show()
            val ready = fixture.slowCard()
            mainClock.autoAdvance = false
            typeText("sh\n123456\n")
            mainClock.autoAdvance = true
            assertNotReadable("123456", "sh")
            assertTrue(model.state.value.phase is QuickPhase.Working)

            ready.countDown()

            await { fixture.copied.isNotEmpty() }
            assertEquals(listOf("personal/shop"), fixture.copied)
            press(listOf(Key.Z), with = Key.CtrlLeft)
            waitForIdle()
            assertTrue("123" !in query())
        }
    }

    @Test
    fun `what was typed before the hint for a card is gone, and typing goes nowhere then`() {
        runComposeUiTest {
            show()
            fixture.missing = NO_CARD
            val ready = fixture.slowCard()
            typeText("sh\n739")
            waitForIdle()
            assertEquals("•••", dots())

            ready.countDown()
            await { model.state.value.phase is QuickPhase.WaitingForCard }
            pinField().assertDoesNotExist()
            typeText("739164")
            press(listOf(Key.Backspace))
            assertNotReadable("739164", "sh")

            fixture.missing = null
            awaitPin()
            assertEquals("", dots())
            typeText("123456\n")
            await { fixture.copied.isNotEmpty() }
        }
    }

    @Test
    fun `when the copy fails while the PIN is typed, the rest goes nowhere`() {
        runComposeUiTest {
            show()
            fixture.missing = NO_SERVICE
            val ready = fixture.slowCard()
            typeText("sh\n739")
            ready.countDown()
            await { model.state.value.phase is QuickPhase.Failed }
            typeText("739164")
            press(listOf(Key.Backspace))
            assertNotReadable("739164", "sh")
            assertTrue(model.state.value.phase is QuickPhase.Failed, "the error stays")
            onNodeWithText("Enter tries again. Esc goes back.").assertIsDisplayed()

            press(listOf(Key.Escape))
            assertEquals(QuickPhase.Searching, model.state.value.phase)
            assertNotReadable("739164", "sh")
            typeText("o")
            assertEquals("sho", query())
            assertEquals(0, closed)
        }
    }

    @Test
    fun `when the PIN is accepted elsewhere, its field gives way to the hint about the touch`() {
        runComposeUiTest {
            show()
            val ready = fixture.slowCard()
            val touched = CountDownLatch(1)
            fixture.onDecipher = { touched.await() }
            typeText("sh\n739")
            val _ = fixture.useCardElsewhere()
            ready.countDown()
            fixture.enterPinElsewhere()

            await { (model.state.value.phase as? QuickPhase.Working)?.since != null }
            pinField().assertDoesNotExist()
            typeText("739164\n")
            assertNotReadable("739164", "sh")
            mainClock.advanceTimeBy(2_000)
            onNodeWithText("Touch your YubiKey if it blinks.").assertIsDisplayed()
            touched.countDown()
            await { fixture.copied.isNotEmpty() }
            assertEquals(listOf("personal/shop"), fixture.copied)
        }
    }

    @Test
    fun `when the PIN is accepted elsewhere after a wrong one, Enter tries again without asking for it`() {
        runComposeUiTest {
            show()
            typeText("sh\n654321\n")
            await { (model.state.value.phase as? QuickPhase.Pin)?.error == WrongPin(2) }
            typeText("739")
            val _ = fixture.useCardElsewhere()
            fixture.enterPinElsewhere()

            await { model.state.value.phase is QuickPhase.Failed }
            pinField().assertDoesNotExist()
            onNodeWithText("Enter tries again. Esc goes back.").assertIsDisplayed()
            typeText("739164")
            assertNotReadable("739164", "sh")
            assertEquals(emptyList(), fixture.copied)

            typeText("\n")
            await { fixture.copied.isNotEmpty() }
            assertEquals(listOf("personal/shop"), fixture.copied)
        }
    }

    @Test
    fun `during a copy with a remembered PIN typing goes nowhere, and Esc stops it`() {
        runComposeUiTest {
            show()
            fixture.unlock()
            val touched = CountDownLatch(1)
            fixture.onDecipher = { touched.await() }
            typeText("sh\n739164")
            await { model.state.value.phase is QuickPhase.Working }
            typeText("739164")
            press(listOf(Key.Backspace, Key.Tab, Key.DirectionDown))
            assertNotReadable("739164", "sh")
            assertTrue(model.state.value.phase is QuickPhase.Working)

            press(listOf(Key.Escape))
            assertEquals(QuickPhase.Searching, model.state.value.phase)
            touched.countDown()
            waitForIdle()
            typeText("o")
            assertEquals("sho", query())
            assertEquals(0, closed)
            assertNull(fixture.clipboard)
        }
    }

    @Test
    fun `after a wrong PIN the field is there with the message above it`() {
        runComposeUiTest {
            show()
            typeText("sh\n654321\n")
            await { (model.state.value.phase as? QuickPhase.Pin)?.error != null }
            onNodeWithText("Wrong PIN. 2 attempts left.").assertIsDisplayed()
            onNodeWithText("2 attempts left.").assertDoesNotExist()
            pinField().assertIsFocused()
            assertEquals("", dots())

            // From habit, without another Enter first.
            typeText("123456")
            assertNotReadable("123456", "sh")
            typeText("\n")
            await { fixture.copied.isNotEmpty() }
            assertEquals(listOf("personal/shop"), fixture.copied)
        }
    }

    @Test
    fun `Esc after a wrong PIN returns to the search`() {
        runComposeUiTest {
            show()
            typeText("sh\n654321\n")
            await { (model.state.value.phase as? QuickPhase.Pin)?.error != null }
            press(listOf(Key.Escape))
            waitForIdle()
            searchField().assertIsFocused()
            assertEquals("sh", query())
            assertEquals(0, closed)
        }
    }

    @Test
    fun `once the PIN is blocked there is no field`() {
        runComposeUiTest {
            show()
            typeText("\n")
            for (left in 2 downTo 0) {
                awaitPin()
                typeText("654321\n")
                await {
                    val phase = model.state.value.phase
                    (phase as? QuickPhase.Pin)?.error == WrongPin(left) || phase is QuickPhase.Failed
                }
            }
            onNodeWithText("The PIN is blocked.", substring = true).assertIsDisplayed()
            pinField().assertDoesNotExist()
            typeText("739164\n")
            assertNotReadable("739164", "")
            pinField().assertDoesNotExist()
            press(listOf(Key.Escape))
            assertEquals(QuickPhase.Searching, model.state.value.phase)
        }
    }

    @Test
    fun `a PIN for a copy that was cancelled doesn't answer a sync`() {
        runComposeUiTest {
            show()
            val ready = fixture.slowCard()
            typeText("sh\n123456\n")
            // Otherwise the sync could be first, and its prompt would be what Escape is for.
            await { fixture.isOpening }
            val elsewhere = fixture.useCardElsewhere()
            press(listOf(Key.Escape))
            ready.countDown()

            await { model.state.value.phase is QuickPhase.Pin }
            onNodeWithText("YubiKey PIN to sync").assertIsDisplayed()
            assertEquals("", dots())
            assertTrue(!elsewhere.isCompleted)
            typeText("123456\n")
            await { elsewhere.isCompleted }
            assertEquals(emptyList(), fixture.copied)
        }
    }

    @Test
    fun `a PIN that the main window asks for says which entry it is for`() {
        runComposeUiTest {
            show()
            val browser = fixture.main.browser
            browser.select(fixture.store.listing.value.names.first { it.path == "personal/shop" })
            browser.unlock()
            awaitPin()
            waitForIdle()
            onNodeWithText("personal/shop").assertIsDisplayed()
        }
    }

    @Test
    fun `opening it again keeps what was typed of the PIN, and says what it is for`() {
        runComposeUiTest {
            show()
            typeText("sh\n123")
            awaitPin()
            model.opened()
            waitForIdle()
            assertEquals("•••", dots())
            assertEquals("", query())
            onNodeWithText("personal/shop").assertIsDisplayed()

            typeText("456\n")
            await { fixture.copied.isNotEmpty() }
            assertEquals(listOf("personal/shop"), fixture.copied)
        }
    }

    // The mouse.

    @Test
    fun `a click on a row selects it and copies its password`() {
        runComposeUiTest {
            show()
            onNodeWithText("shop", useUnmergedTree = true).performClick()
            assertEquals("personal/shop", selected)
            awaitPin()
            typeText("123456\n")
            await { fixture.copied.isNotEmpty() }
            assertEquals(listOf("personal/shop"), fixture.copied)
            assertEquals("secret", fixture.clipboard)
            searchField().assertIsFocused()
        }
    }

    @Test
    fun `the window can give the focus to the field that is showing`() {
        runComposeUiTest {
            show()
            runOnIdle { focus.requestFocus() }
            searchField().assertIsFocused()
            press(listOf(Key.Enter))
            awaitPin()
            runOnIdle { focus.requestFocus() }
            pinField().assertIsFocused()
        }
    }

    // What it shows.

    @Test
    fun `names are shown through forDisplay`() {
        runComposeUiTest {
            show(listOf("per\u202Esonal/ab\u200Bcd"))
            onNodeWithText("per\uFFFDsonal", useUnmergedTree = true).assertIsDisplayed()
            onNodeWithText("ab\uFFFDcd", useUnmergedTree = true).assertIsDisplayed()
        }
    }

    @Test
    fun `the selection stays in view, and only one row is selected`() {
        runComposeUiTest {
            show(List(100) { "personal/entry%03d".format(it) })
            press(List(40) { Key.DirectionDown })
            waitForIdle()
            onNode(isSelected()).assertIsDisplayed()
            assertEquals("personal/entry040", selected)
            onNodeWithText("entry040", useUnmergedTree = true).assertIsDisplayed()

            press(List(35) { Key.DirectionUp })
            waitForIdle()
            onNodeWithText("entry005", useUnmergedTree = true).assertIsDisplayed()

            typeText("1")
            await { model.state.value.hits.size < 100 }
            onNode(isSelected()).assertIsDisplayed()
        }
    }

    @Test
    fun `it says that nothing is found`() {
        runComposeUiTest {
            show()
            typeText("zz")
            await { model.state.value.hits.isEmpty() }
            mainClock.advanceTimeBy(500)
            onNodeWithText("Nothing found.").assertIsDisplayed()
        }
    }

    @Test
    fun `without a card it says to connect one`() {
        runComposeUiTest {
            show()
            fixture.missing = NO_CARD
            press(listOf(Key.Enter))
            await { model.state.value.phase is QuickPhase.WaitingForCard }
            onNodeWithText("Insert or tap your YubiKey.").assertIsDisplayed()
        }
    }

    @Test
    fun `after 1_5 seconds of work it says to touch the YubiKey if it blinks`() {
        runComposeUiTest {
            show()
            fixture.unlock()
            val touched = CountDownLatch(1)
            fixture.onDecipher = { touched.await() }
            mainClock.autoAdvance = false
            press(listOf(Key.Enter))
            val end = System.nanoTime() + 5.seconds.inWholeNanoseconds
            while ((model.state.value.phase as? QuickPhase.Working)?.since == null && System.nanoTime() < end) {
                Thread.sleep(5)
            }
            mainClock.advanceTimeBy(1_400)
            onNodeWithText(TOUCH).assertDoesNotExist()
            mainClock.advanceTimeBy(300)
            onNodeWithText(TOUCH).assertIsDisplayed()

            touched.countDown()
            mainClock.autoAdvance = true
            await { fixture.copied.isNotEmpty() }
            onNodeWithText(TOUCH).assertDoesNotExist()
        }
    }

    // The footer.

    @Test
    fun `the PIN can be forgotten, and the search field keeps the focus`() {
        runComposeUiTest {
            show()
            onNodeWithText("Forget").assertDoesNotExist()
            fixture.unlock()
            waitForIdle()

            onNodeWithText("Forget").performClick()

            await { !model.pinCached.value }
            onNodeWithText("Forget").assertDoesNotExist()
            searchField().assertIsFocused()
        }
    }

    private val time = Instant.fromEpochSeconds(1_800_000_000)
    private val idle = SyncState(running = false, unpushed = 0, lastSynced = null, lastError = null, emptyList())

    @Test
    fun `the footer says how the sync is`() {
        val conflict = ConflictedFile("a.gpg", ConflictVersion("1", time), ConflictVersion("2", time))
        val offline = RemoteUnreachable("example.com")
        val synced = idle.copy(lastSynced = time)
        val cases = listOf(
            idle to null,
            synced to "Synced just now",
            synced.copy(lastSynced = time + 1.minutes) to "Synced just now",
            synced.copy(lastSynced = time - 3.minutes) to "Synced 3 min ago",
            synced.copy(lastSynced = time - 5.hours) to "Synced 5 h ago",
            synced.copy(lastSynced = time - 1.days) to "Synced 1 day ago",
            synced.copy(lastSynced = time - 3.days) to "Synced 3 days ago",
            synced.copy(unpushed = 2) to "2 unpushed",
            synced.copy(unpushed = 2, lastError = offline) to
                "Can't reach example.com. Check the network and try again.",
            synced.copy(lastError = PinEntryCancelled) to "Synced just now",
            synced.copy(lastError = offline, running = true) to "Syncing…",
            synced.copy(conflicts = listOf(conflict), unpushed = 1) to "Sync stopped: 1 conflict",
            synced.copy(conflicts = listOf(conflict, conflict), lastError = offline) to "Sync stopped: 2 conflicts",
        )
        for ([state, expected] in cases) assertEquals(expected, syncStatus(state, null, time)?.text)
        assertNull(syncStatus(null, null, time))
    }

    @Test
    fun `how long ago it was synced follows the clock`() {
        runComposeUiTest {
            val clock = object : Clock {
                override fun now() = time + mainClock.currentTime.let { it / 1000 }.seconds
            }
            setContent {
                CompositionLocalProvider(LocalClock provides clock) {
                    AppTheme { Footer(idle.copy(lastSynced = time), null, isPinCached = false, {}, null) }
                }
            }
            onNodeWithText("Synced just now").assertIsDisplayed()
            mainClock.advanceTimeBy(3.minutes.inWholeMilliseconds + 11_000)
            onNodeWithText("Synced 3 min ago").assertIsDisplayed()
        }
    }

    @Test
    fun `the footer has the most urgent key warning`() {
        runComposeUiTest {
            val warning = KeyWarning.ExpiresSoon("test@example.invalid", SubkeyUsage.ENCRYPTION, time, 12)
            setContent { AppTheme { Footer(idle, null, isPinCached = false, {}, warning) } }
            onNodeWithText("The encryption subkey of test@example.invalid expires on", substring = true)
                .assertIsDisplayed()
        }
    }

    @Test
    fun `a copy that may be old says so in place of the list, until the user types or closes it`() {
        runComposeUiTest {
            EditFixture(directory).use { clone ->
                clone.start("personal/mail" to "old\n", "personal/shop" to "shop\n")
                val quick = clone.quick
                setContent {
                    AppTheme { Box(Modifier.size(640.dp, 420.dp)) { QuickPopup(quick, { closed++ }, focus) } }
                }
                await { quick.state.value.hits.size == 2 }
                clone.blockFiles()
                clone.main.browser.select(quick.state.value.hits.single { it.name.path == "personal/mail" }.name)
                clone.main.browser.askRename()
                clone.main.browser.confirmRename("personal/new")
                await { clone.main.changeNote.value != null && "personal/new" in clone.listed }

                fun copy() {
                    press(listOf(Key.Enter))
                    await { quick.state.value.outdated != null }
                    assertEquals("old", clone.clipboard)
                    onNodeWithText("The copy from personal/new may be an old one.", substring = true)
                        .assertIsDisplayed()
                    onNodeWithText("Esc closes this.", substring = true).assertIsDisplayed()
                    onNodeWithText("shop").assertDoesNotExist()
                }
                searchField().performTextInput("new")
                await { quick.state.value.hits.size == 1 }
                copy()
                searchField().performTextInput("x")
                await { quick.state.value.hits.isEmpty() }
                onNodeWithText("may be an old one", substring = true).assertDoesNotExist()
                searchField().performTextReplacement("new")
                await { quick.state.value.hits.size == 1 }
                copy()

                press(listOf(Key.Enter))
                assertEquals(1, closed, "the user has read it")
                press(listOf(Key.Escape))
                assertEquals(2, closed)
            }
        }
    }

    private companion object {
        const val TOUCH = "Touch your YubiKey if it blinks."
        val PASSWORD_FIELD = SemanticsMatcher.keyIsDefined(SemanticsProperties.Password)
    }
}
