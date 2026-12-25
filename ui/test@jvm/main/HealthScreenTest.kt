package no.rosbach.pass.ui.main

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import no.rosbach.pass.app.health.RepairPhase
import no.rosbach.pass.cardsim.encryptUnprotected
import no.rosbach.pass.core.Entry
import no.rosbach.pass.ui.AppTheme
import no.rosbach.pass.ui.edit.EditFixture
import no.rosbach.pass.ui.edit.EditFixture.Companion.expiredKey
import no.rosbach.pass.ui.edit.EditFixture.Companion.testKey
import no.rosbach.pass.ui.semantics
import no.rosbach.pass.ui.typeText
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.readBytes
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The health of the store in the main window, with a clone of a real server. */
@OptIn(ExperimentalTestApi::class)
@Timeout(60)
class HealthScreenTest {
    @TempDir
    lateinit var directory: Path

    private var recipients = listOf(testKey)
    private val fixture by lazy { EditFixture(directory, recipients) }
    private val health get() = fixture.main.health
    private val state get() = health.state.value
    private val shown: Entry? get() = (state.repair?.phase as? RepairPhase.Shown)?.entry

    @AfterTest
    fun stop() = fixture.close()

    /** Opens the screen from the settings, in a store with two entries and [files]. */
    private fun ComposeUiTest.show(vararg files: Pair<String, ByteArray>, prepare: () -> Unit = {}) {
        fixture.start(MAIL to "mail\n", SHOP to "shop\n")
        if (files.isNotEmpty()) fixture.addFiles(*files)
        prepare()
        setContent { AppTheme { Box(Modifier.size(DpSize(720.dp, 480.dp))) { MainScreen(fixture.main) {} } } }
        await { fixture.main.browser.state.value.hits.size == fixture.listed.size }
        openHealth()
    }

    private fun ComposeUiTest.openHealth() {
        click("Settings")
        onNodeWithText("Store health").performScrollTo().performClick()
        await { state.scan != null && !state.isScanning }
    }

    private fun old(content: String) = recipients.encryptUnprotected(content.encodeToByteArray())

    private fun ComposeUiTest.await(condition: () -> Boolean) {
        waitUntil(timeoutMillis = 10_000) { condition() }
        waitForIdle()
    }

    private fun ComposeUiTest.click(text: String) = onNodeWithText(text).performClick()
    private fun ComposeUiTest.scrollAndClick(text: String) = onNodeWithText(text).performScrollTo().performClick()
    private fun ComposeUiTest.press(key: Key) = onRoot().performKeyInput { pressKey(key) }
    private fun file(path: String) = fixture.paths.store.resolve("$path.gpg").readBytes()

    /** Presses the button that accepts the entry, once it can be. */
    private fun ComposeUiTest.accept() {
        mainClock.advanceTimeBy(600)
        waitForIdle()
        scrollAndClick("It looks right")
    }

    @Test
    fun `a store where nothing is wrong says so`() {
        runComposeUiTest {
            show()
            onNodeWithText("All 2 entries are protected.").assertIsDisplayed()
            onNodeWithText("Not protected", substring = true).assertDoesNotExist()
            onNodeWithText("Scan again").assertIsDisplayed()
            press(Key.Escape)
            onNodeWithText("Scan again").assertDoesNotExist()
        }
    }

    @Test
    fun `each kind of trouble has its entries, and what it means`() {
        runComposeUiTest {
            show(
                "old.gpg" to old("old\n"),
                "br\u202Eoken.gpg" to "garbage".encodeToByteArray(),
                "team/.gpg-id" to "${expiredKey.recipient}\n".encodeToByteArray(),
                ".gpg-identities/team.asc" to expiredKey.publicArmored(),
                "team/mail.gpg" to old("mail\n"),
            )
            onNodeWithText("are protected.", substring = true).assertDoesNotExist()
            onNodeWithText("Not protected (2)").performScrollTo().assertIsDisplayed()
            onNodeWithText(WARNING).performScrollTo().assertIsDisplayed()
            onNodeWithContentDescription("Check team/mail").assertExists()
            onNodeWithText("Not readable (1)").performScrollTo().assertIsDisplayed()
            // Also among all the entries.
            onAllNodesWithText("br\uFFFDoken").assertCountEquals(2)
            onNodeWithText("For other recipients (1)").performScrollTo().assertIsDisplayed()
            assertNull(state.repair, "nothing is opened by itself")
        }
    }

    @Test
    fun `entries are shown and accepted one by one, with the password hidden until Show`() {
        runComposeUiTest {
            show("a.gpg" to old("first-secret\nlogin: me\nnote: changed\n"), "b.gpg" to old("second-secret\n"))
            val before = file("b")
            scrollAndClick("Check one by one")
            await { shown != null }
            onNodeWithText("Entry 1 of 2").assertIsDisplayed()
            onNodeWithText("me").assertExists()
            assertFalse("first-secret" in semantics())
            onNodeWithText("note: changed").assertExists()
            onNodeWithText("Press Show to check the password too.", substring = true).assertExists()
            scrollAndClick("Show")
            onNodeWithText("first-secret").assertExists()

            accept()
            await { state.repair?.index == 1 && shown != null }
            onNodeWithText("Entry 2 of 2").assertIsDisplayed()
            assertFalse("second-secret" in semantics(), "each is hidden at first")
            assertEquals("first-secret\nlogin: me\nnote: changed\n", fixture.content("a"))

            scrollAndClick("Skip")
            await { state.repair == null }
            assertContentEquals(before, file("b"))
            onNodeWithText("Not protected (1)").assertExists()
            onNodeWithText("Check one by one").assertDoesNotExist()

            onNodeWithContentDescription("Check b").performScrollTo().performClick()
            await { shown != null }
            accept()
            await { state.repair == null }
            onNodeWithText("All 4 entries are protected.").assertIsDisplayed()
        }
    }

    @Test
    fun `the next entry can't be accepted by the second click of a double click`() {
        runComposeUiTest {
            show("a.gpg" to old("a\n"))
            mainClock.autoAdvance = false
            onNodeWithContentDescription("Check a").performScrollTo().performClick()
            waitUntil(timeoutMillis = 10_000) {
                mainClock.advanceTimeByFrame()
                shown != null && onAllNodesWithText("It looks right").fetchSemanticsNodes().isNotEmpty()
            }
            onNodeWithText("It looks right").assertIsNotEnabled()
            mainClock.advanceTimeBy(600)
            onNodeWithText("It looks right").performClick()
            mainClock.autoAdvance = true
            await { state.repair == null }
        }
    }

    @Test
    fun `leaving the screen wipes the entry, and so does Esc, which leaves the screen after that`() {
        runComposeUiTest {
            show("a.gpg" to old("a\n"))
            onNodeWithContentDescription("Check a").performScrollTo().performClick()
            await { shown != null }
            val first = checkNotNull(shown)
            press(Key.Escape)
            assertTrue(first.password.all { it == '\u0000' })
            onNodeWithText("Not protected (1)").assertExists()

            onNodeWithContentDescription("Check a").performScrollTo().performClick()
            await { shown != null }
            val second = checkNotNull(shown)
            click("Settings")
            waitForIdle()
            assertTrue(second.password.all { it == '\u0000' })
            assertNull(state.repair)
            scrollAndClick("Store health")
            waitForIdle()
            press(Key.Escape)
            onNodeWithText("Choose an entry to see it here.").assertIsDisplayed()
        }
    }

    @Test
    fun `the PIN is asked for when an entry is opened`() {
        runComposeUiTest {
            show("a.gpg" to old("a\n")) { fixture.forgetPin() }
            onNodeWithContentDescription("Check a").performScrollTo().performClick()
            typeText("123456\n")
            await { shown != null }
            // Typing goes nowhere, and Enter accepts nothing.
            typeText("\n")
            waitForIdle()
            assertTrue(shown != null)
        }
    }

    @Test
    fun `an expired key is asked about above the entry`() {
        recipients = listOf(testKey, expiredKey)
        runComposeUiTest {
            show("a.gpg" to old("a\n"))
            onNodeWithContentDescription("Check a").performScrollTo().performClick()
            await { shown != null }
            accept()
            await { state.repair?.phase is RepairPhase.ConfirmExpired }
            onNodeWithText("Encrypt to the expired key anyway?", substring = true).assertIsDisplayed()
            onNodeWithText("It looks right").assertDoesNotExist()
            click("Cancel")
            await { shown != null }
            accept()
            await { state.repair?.phase is RepairPhase.ConfirmExpired }
            click("Encrypt anyway")
            await { state.repair == null }
            assertEquals("a\n", fixture.content("a"))
        }
    }

    @Test
    fun `a failure stays until it is read, whatever is asked meanwhile`() {
        runComposeUiTest {
            show("a.gpg" to old("mine\n"))
            onNodeWithContentDescription("Check a").performScrollTo().performClick()
            await { shown != null }
            fixture.addFiles("a.gpg" to old("theirs\n"))
            accept()
            await { state.failed.isNotEmpty() }
            onNodeWithText("a wasn't repaired.", substring = true).assertIsDisplayed()
            onNodeWithText("Open again").performScrollTo().assertIsDisplayed()

            click("New entry")
            onNode(hasSetTextAction() and hasText("Name")).performTextInput("personal/new")
            click("Settings")
            onNodeWithText("Discard your changes?").assertIsDisplayed()
            onNodeWithText("a wasn't repaired.", substring = true).assertIsDisplayed()
            click("Discard")
            onNodeWithText("a wasn't repaired.", substring = true).assertIsDisplayed()
            click("Dismiss")
            onNodeWithText("a wasn't repaired.", substring = true).assertDoesNotExist()
        }
    }

    @Test
    fun `very many entries show some at a time`() {
        runComposeUiTest {
            val content = old("a\n")
            show(*Array(130) { "many/${"%03d".format(it)}.gpg" to content })
            onNodeWithText("Not protected (130)").assertExists()
            onAllNodesWithText("Check").assertCountEquals(50)
            scrollAndClick("Show 50 of 80 more")
            scrollAndClick("Show 30 of 30 more")
            onAllNodesWithText("Check").assertCountEquals(130)
        }
    }

    @Test
    fun `without a repository nothing can be repaired`() {
        runComposeUiTest {
            show("a.gpg" to old("a\n"), "b.gpg" to old("b\n")) { fixture.breakClone() }
            onNodeWithText("Not protected (2)").assertExists()
            onNodeWithText("Check one by one").assertIsNotEnabled()
            onNodeWithContentDescription("Check a").assertDoesNotExist()
        }
    }

    private companion object {
        const val MAIL = "personal/mail"
        const val SHOP = "personal/shop"
        const val WARNING = "These entries have no protection against tampering, so someone may have changed them. " +
            "Check that each looks right before you accept it."
    }
}
