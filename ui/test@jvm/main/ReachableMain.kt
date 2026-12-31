package no.rosbach.pass.ui.main

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.dp
import no.rosbach.pass.ui.Phone
import no.rosbach.pass.ui.assertReachable
import org.junit.jupiter.api.Timeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** That everything on the main screen can be reached with a finger, on each of the [phones]. */
@OptIn(ExperimentalTestApi::class)
@Timeout(120)
internal abstract class ReachableMain : MainOnPhone() {
    abstract val phones: List<Phone>

    private var keyboard = 0.dp

    /** Does [block], which needs what only shows in the list without the keyboard, as a user would close that first. */
    private fun ComposeUiTest.withoutKeyboard(phone: Phone, block: ComposeUiTest.() -> Unit) {
        phone.keyboard = 0.dp
        waitForIdle()
        block()
        phone.keyboard = keyboard
        waitForIdle()
    }

    private fun onEachPhone(prepare: () -> Unit = {}, block: suspend ComposeUiTest.(Phone) -> Unit) {
        for (phone in phones) {
            keyboard = phone.keyboard
            start(prepare = prepare)
            test(phone) { block(phone) }
        }
    }

    @Test
    fun `the list has the search at the top and one line for the sync at the bottom`() = onEachPhone { phone ->
        assertListShown()
        // Or the keyboard would hide the entries.
        searchField().assertIsNotFocused()
        val screen = phone.size
        assertTrue(searchField().fetchSemanticsNode().positionInRoot.y < 20)
        withoutKeyboard(phone) {
            val sync = onNodeWithText("Details").fetchSemanticsNode()
            assertTrue(sync.positionInRoot.y + sync.size.height > screen.height.value - 10, "${sync.boundsInRoot}")
            onNodeWithText("Not synced yet").assertIsDisplayed()
        }
        onNodeWithText("Choose an entry", substring = true).assertDoesNotExist()
        assertFalse(phone.canGoBack)

        searchField().performTextInput("sho")
        await { browser.state.value.hits.size == 1 }
        row(SHOP).assertIsDisplayed()
        row(MAIL).assertDoesNotExist()
        val _ = assertReachable()
    }

    @Test
    fun `the button of a row copies the password without opening the entry`() = onEachPhone { phone ->
        onNodeWithContentDescription("Copy the password of $SHOP").performClick()
        await { fixture.clipboard != null }
        assertEquals("hunter2-example", fixture.clipboard)
        assertListShown()
        assertNull(browser.state.value.entry)
        withoutKeyboard(phone) { onNodeWithText("Copied. Cleared", substring = true).assertIsDisplayed() }
        assertFalse(phone.canGoBack)
    }

    @Test
    fun `every button of an entry is within reach`() = onEachPhone { phone ->
        open(SHOP)
        assertListGone()
        assertEquals(
            listOf("← Back", "Unlock", "Copy password", "Copy login", "Copy URL", "Rename", "Delete"),
            assertReachable(),
        )
        scrollAndClick("Unlock")
        await { browser.state.value.entry != null }
        scrollAndClick("Show all lines")
        val shown = assertReachable()
        assertTrue(shown.containsAll(listOf("Show", "Copy", "Hide all lines", "Edit", "Rename", "Delete")), "$shown")

        for (question in listOf("Rename", "Delete")) {
            scrollAndClick(question)
            await { browser.changing.value != null }
            assertTrue("Cancel" in assertReachable())
            phone.goBack(this)
            await { browser.changing.value == null }
        }
        assertListGone()
    }

    @Test
    fun `the settings, the health and the sync fill the screen, and back leaves them`() = onEachPhone { phone ->
        withoutKeyboard(phone) { click("Settings") }
        assertListGone()
        val settings = assertReachable()
        val expected = listOf("Store health", "Copy the address", "Licences", "Forget PIN", "Quit")
        assertTrue(settings.containsAll(expected), "$settings")

        scrollAndClick("Store health")
        await { fixture.main.health.state.value.scan != null && !fixture.main.health.state.value.isScanning }
        assertListGone()
        assertTrue("Scan again" in assertReachable())
        phone.goBack(this)
        onNodeWithText("Trusted keys").assertExists()

        scrollAndClick("Licences")
        assertListGone()
        onNodeWithText("Trusted keys").assertDoesNotExist()
        revealed(onNodeWithText(LAST_PARAGRAPH)).assertIsDisplayed()
        phone.goBack(this)
        onNodeWithText("Trusted keys").assertExists()
        phone.goBack(this)
        assertListShown()

        withoutKeyboard(phone) { click("Details") }
        assertListGone()
        assertEquals(listOf("← Back", "Sync now"), assertReachable())
        scrollAndClick("Sync now")
        await { !fixture.main.isSyncing.value }
        phone.goBack(this)
        assertListShown()
        assertFalse(phone.canGoBack)
        withoutKeyboard(phone) { onNodeWithText("Synced just now").assertIsDisplayed() }
    }

    @Test
    fun `the conflicts fill the screen`() = onEachPhone(
        prepare = {
            fixture.changeOnBoth(
                Triple(MAIL, "mine-secret\nlogin: me\n", "theirs-secret\n"), Triple(SHOP, "mine\n", null),
            )
        },
    ) { phone ->
        withoutKeyboard(phone) {
            onNodeWithText("Sync stopped", substring = true).assertIsDisplayed()
            click("Details")
        }
        assertTrue("Choose which to keep" in assertReachable())
        scrollAndClick("Choose which to keep")
        assertListGone()
        val choices = assertReachable()
        assertTrue("Keep the chosen versions" in choices, "$choices")
        revealed(onNodeWithContentDescription("Show This device of $MAIL")).performClick()
        await { fixture.main.conflicts.state.value.shown != null }
        val shown = assertReachable()
        assertTrue("Hide this version" in shown, "$shown")
        // The version is wiped with it.
        phone.goBack(this)
        assertNull(fixture.main.conflicts.state.value.shown)
        assertListShown()
    }

    @Test
    fun `the form fills the screen, and back asks first when it has changes`() = onEachPhone { phone ->
        unlock()
        scrollAndClick("Edit")
        assertListGone()
        val fields = assertReachable()
        assertTrue(fields.containsAll(listOf("Generate", "Save", "Cancel")), "$fields")
        scrollAndClick("Generate")
        val more = assertReachable()
        assertTrue("Close generator" in more, "$more")

        revealed(onNode(hasSetTextAction() and hasText("me"))).performTextReplacement("someone")
        waitForIdle()
        phone.goBack(this)
        onNodeWithText("Discard your changes?").assertIsDisplayed()
        assertNotNull(fixture.main.editor.state.value)
        assertTrue(assertReachable().containsAll(listOf("Keep editing", "Discard")))
        // Once more is for the question.
        phone.goBack(this)
        onNodeWithText("Discard your changes?").assertDoesNotExist()
        assertNotNull(fixture.main.editor.state.value)

        phone.goBack(this)
        scrollAndClick("Discard")
        assertNull(fixture.main.editor.state.value)
        // Where it was opened from.
        onNodeWithText(SHOP).assertIsDisplayed()
        assertListGone()
        phone.goBack(this)
        assertListShown()
    }
}
