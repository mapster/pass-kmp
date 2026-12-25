package no.rosbach.pass.ui.main

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isSelectable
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
import no.rosbach.pass.core.errors.FilesChangedOutside
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.ui.AppTheme
import no.rosbach.pass.ui.edit.EditFixture
import no.rosbach.pass.ui.semantics
import no.rosbach.pass.ui.typeText
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Conflicts, and files that were changed outside the app, in the main window, with a clone of a real server. */
@OptIn(ExperimentalTestApi::class)
@Timeout(60)
class ConflictScreenTest {
    @TempDir
    lateinit var directory: Path

    private val fixture by lazy { EditFixture(directory) }
    private val resolver get() = fixture.main.conflicts
    private val state get() = resolver.state.value

    @AfterTest
    fun stop() = fixture.close()

    private fun ComposeUiTest.show(prepare: () -> Unit) {
        fixture.start(MAIL to "base\n", SHOP to "base\n")
        prepare()
        setContent { AppTheme { Box(Modifier.size(DpSize(720.dp, 480.dp))) { MainScreen(fixture.main) {} } } }
        await { fixture.main.browser.state.value.hits.size == fixture.listed.size }
    }

    /** With the mail changed on both sides, and the shop changed here and deleted there. */
    private fun ComposeUiTest.showConflicts() {
        show {
            fixture.changeOnBoth(
                Triple(MAIL, "mine-secret\nlogin: me\n", "theirs-secret\n"), Triple(SHOP, "mine\n", null),
            )
        }
        click("Choose which to keep")
        await { state.conflicts.size == 2 }
    }

    private fun ComposeUiTest.await(condition: () -> Boolean) {
        waitUntil(timeoutMillis = 10_000) { condition() }
        waitForIdle()
    }

    private fun ComposeUiTest.click(text: String) = onNodeWithText(text).performClick()
    private fun ComposeUiTest.press(key: Key) = onRoot().performKeyInput { pressKey(key) }

    /** The [index]th of the choices, of which each conflict has two. */
    private fun ComposeUiTest.choice(index: Int) = onAllNodes(isSelectable() and RADIO)[index]

    private fun ComposeUiTest.showVersion(side: String, entry: String) {
        onNodeWithContentDescription("Show $side of $entry").performScrollTo().performClick()
    }

    @Test
    fun `each conflict has both versions, and nothing is chosen`() {
        runComposeUiTest {
            showConflicts()
            onAllNodesWithText("Choose which to keep").assertCountEquals(1)
            onAllNodesWithText("This device").assertCountEquals(2)
            onAllNodesWithText("Other device").assertCountEquals(2)
            onAllNodesWithText("Changed just now").assertCountEquals(3)
            onAllNodesWithText("Deleted just now").assertCountEquals(1)
            onNodeWithContentDescription("Show Other device of $SHOP").assertDoesNotExist()
            repeat(4) { choice(it).assertIsNotSelected() }
            onNodeWithText("Keep the chosen versions").performScrollTo().assertIsNotEnabled()
            onNodeWithText("The others stay in the git history.").assertIsDisplayed()
        }
    }

    @Test
    fun `the chosen versions are kept, and the screen goes away`() {
        runComposeUiTest {
            showConflicts()
            choice(1).performScrollTo().performClick()
            choice(1).assertIsSelected()
            choice(2).performScrollTo().performClick()
            onNodeWithText("Keep the chosen versions").performScrollTo().assertIsEnabled().performClick()
            await { state.conflicts.isEmpty() && !state.isResolving }

            assertEquals("theirs-secret\n", fixture.content(MAIL))
            assertEquals("mine\n", fixture.content(SHOP))
            onNodeWithText("Keep the chosen versions").assertDoesNotExist()
            onNodeWithText("Choose an entry to see it here.").assertIsDisplayed()
            onNodeWithText("Synced just now").assertIsDisplayed()
        }
    }

    @Test
    fun `a version is hidden like any opened entry, and leaving the screen wipes it`() {
        runComposeUiTest {
            showConflicts()
            showVersion("This device", MAIL)
            await { state.shown != null }
            onNodeWithText("me").performScrollTo().assertIsDisplayed()
            assertFalse("mine-secret" in semantics())
            onNodeWithText("Copy").assertDoesNotExist()
            val entry = assertNotNull(state.shown).opened.single().entry

            showVersion("Other device", MAIL)
            await { state.shown?.opened?.single()?.entry?.password?.concatToString() == "theirs-secret" }
            assertTrue(entry.password.all { it == '\u0000' })
            val other = assertNotNull(state.shown).opened.single().entry

            click("Settings")
            waitForIdle()
            assertNull(state.shown)
            assertTrue(other.password.all { it == '\u0000' })
        }
    }

    @Test
    fun `without the PIN it is asked for, and Esc goes back one step at a time`() {
        runComposeUiTest {
            showConflicts()
            choice(0).performScrollTo().performClick()
            fixture.forgetPin()
            showVersion("This device", MAIL)
            typeText("123456\n")
            await { state.shown != null }
            fixture.forgetPin()
            showVersion("Other device", MAIL)
            waitForIdle()
            press(Key.Escape)
            onNodeWithText("Keep the chosen versions").assertExists()
            press(Key.Escape)
            onNodeWithText("Keep the chosen versions").assertDoesNotExist()
            assertEquals(1, state.choices.size, "it stays for the next time")
        }
    }

    @Test
    fun `a gpg-id shows both versions as text`() {
        runComposeUiTest {
            show { fixture.changeRecipientsOnBoth("mine@example.invalid", "theirs\u202E@example.invalid") }
            click("Choose which to keep")
            await { state.texts.isNotEmpty() }
            onNodeWithText("This file decides who can read new entries.").assertIsDisplayed()
            // All of it, as the warnings name the ones without a key too.
            val both = EditFixture.testKey.recipient
            onNodeWithText("$both\nmine@example.invalid").assertExists()
            onNodeWithText("$both\ntheirs\uFFFD@example.invalid").assertExists()
            onNodeWithText("Show").assertDoesNotExist()
            repeat(2) { choice(it).assertIsNotSelected() }
        }
    }

    @Test
    fun `a changed draft is asked about before the conflicts show`() {
        runComposeUiTest {
            show { fixture.changeOnBoth(Triple(MAIL, "mine\n", "theirs\n")) }
            click("New entry")
            onNode(hasSetTextAction() and hasText("Name")).performTextInput("personal/new")
            onNodeWithText("Choose which to keep").performClick()
            onNodeWithText("Discard your changes?").assertIsDisplayed()
            onNodeWithText("Keep the chosen versions").assertDoesNotExist()
            click("Discard")
            await { fixture.main.editor.state.value == null }
            onNodeWithText("Keep the chosen versions").assertExists()
        }
    }

    // Files that were changed outside the app.

    private val stray get() = fixture.paths.store.resolve("notes.txt")

    private fun ComposeUiTest.showChangedOutside() {
        show {}
        stray.writeText("mine")
        fixture.paths.store.resolve("$MAIL.gpg").deleteExisting()
        fixture.main.syncNow()
        await { fixture.main.syncState?.value?.lastError is FilesChangedOutside && !fixture.main.isSyncing.value }
    }

    @Test
    fun `putting the files back is asked about, with their names and where they go`() {
        runComposeUiTest {
            showChangedOutside()
            click("Put the files back")
            val question = onNodeWithText("Put these files back as the app left them?", substring = true)
            question.assertIsDisplayed()
            val text = question.fetchSemanticsNode().config[SemanticsProperties.Text].single().text
            for (part in listOf("notes.txt", "$MAIL.gpg", "${fixture.paths.setAside}")) assertTrue(part in text, text)
            assertTrue(stray.exists(), "nothing yet")

            press(Key.Escape)
            question.assertDoesNotExist()
            onNodeWithText("so nothing was synced", substring = true).assertExists()

            onNodeWithText("Put the files back").performScrollTo().performClick()
            click("Put the files back")
            await { !fixture.main.isSyncing.value && fixture.main.setAside.value != null }
            val moved = assertNotNull(fixture.main.setAside.value).throwIfError()
            assertEquals("mine", moved.directory.resolve("notes.txt").readText())
            assertEquals("base\n", fixture.content(MAIL))
            onNodeWithText("1 file moved to ${moved.directory}. 1 file put back.").assertIsDisplayed()
            onNodeWithText("Synced just now").assertIsDisplayed()
            click("Dismiss")
            onNodeWithText("1 file moved to", substring = true).assertDoesNotExist()
        }
    }

    @Test
    fun `when that fails it says so until it is read, also while something else is asked`() {
        runComposeUiTest {
            showChangedOutside()
            fixture.paths.setAside.writeText("in the way")
            click("Put the files back")
            onNodeWithText("Put the files back").performScrollTo().performClick()
            await { !fixture.main.isSyncing.value && fixture.main.setAside.value != null }
            onNodeWithText("The file notes.txt can't be moved", substring = true).assertExists()
            onNodeWithText("Put the files back").performScrollTo().performClick()
            onNodeWithText("Put these files back as the app left them?", substring = true).assertIsDisplayed()
            onNodeWithText("The file notes.txt can't be moved", substring = true).assertIsDisplayed()
            assertIs<FilesChangedOutside>(fixture.main.syncState?.value?.lastError)
            assertEquals("mine", stray.readText())
        }
    }

    private companion object {
        const val MAIL = "personal/mail"
        const val SHOP = "personal/shop"
        val RADIO = SemanticsMatcher.expectValue(SemanticsProperties.Role, Role.RadioButton)
    }
}
