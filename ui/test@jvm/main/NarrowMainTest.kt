package no.rosbach.pass.ui.main

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onFirst
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.runBlocking
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.ui.Phone
import no.rosbach.pass.ui.assertReachable
import no.rosbach.pass.ui.quick.PopupFixture
import no.rosbach.pass.ui.runPhoneTest
import no.rosbach.pass.ui.semantics
import org.junit.jupiter.api.Timeout
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What is the same on every phone, or about their sizes. For what each must have room for, see [ReachableMain]. */
@OptIn(ExperimentalTestApi::class)
@Timeout(120)
internal class NarrowMainTest : MainOnPhone() {
    @Test
    fun `a tap opens the entry, and back returns to the same place in the list`() {
        val names = List(60) { "personal/site-%02d".format(it) }
        val phone = Phone()
        start(names)
        test(phone) {
            onNode(hasScrollToIndexAction()).performScrollToIndex(30)
            waitForIdle()
            fun place() = row("personal/site-32").fetchSemanticsNode().positionInRoot
            val before = place()
            open("personal/site-32")
            assertListGone()
            onNodeWithText("personal/site-32").assertIsDisplayed()
            assertNull(browser.state.value.entry)
            scrollAndClick("Unlock")
            await { browser.state.value.entry != null }

            phone.goBack(this)
            assertListShown()
            assertEquals(before, place())
            // It doesn't stay open behind the list.
            assertNull(browser.state.value.entry)
            assertFalse(phone.canGoBack)

            // The button on the screen does the same.
            open("personal/site-32")
            click("← Back")
            assertListShown()
            assertEquals(before, place())
        }
    }

    @Test
    fun `another search starts at the top of what it finds`() {
        start(List(60) { "personal/site-%02d".format(it) })
        test(Phone()) {
            onNode(hasScrollToIndexAction()).performScrollToIndex(50)
            searchField().performTextInput("site")
            waitForIdle()
            row("personal/site-00").assertIsDisplayed()
        }
    }

    @Test
    fun `another profile starts at the top, and back doesn't`() {
        start(List(40) { "personal/site-%02d".format(it) } + List(40) { "work/site-%02d".format(it) })
        val phone = Phone()
        test(phone) {
            val list = onNode(hasScrollToIndexAction())
            list.performScrollToIndex(60)
            onAllNodesWithText("work", useUnmergedTree = true).onFirst().performClick()
            await { browser.state.value.hits.size == 40 }
            row("work/site-00").assertIsDisplayed()

            list.performScrollToIndex(30)
            waitForIdle()
            open("work/site-31")
            phone.goBack(this)
            row("work/site-31").assertIsDisplayed()
            row("work/site-00").assertDoesNotExist()
        }
    }

    @Test
    fun `a copy that fails tells so in the list`() {
        start()
        test(Phone()) {
            fixture.paths.store.resolve("$SHOP.gpg").writeText("broken")
            onNodeWithContentDescription("Copy the password of $SHOP").performClick()
            await { browser.state.value.phase is QuickPhase.Failed }
            assertListShown()
            val _ = assertReachable()
            click("Dismiss")
            onNodeWithText("Dismiss").assertDoesNotExist()
        }
    }

    @Test
    fun `a form without changes is left at once, and what was saved shows`() {
        val phone = Phone()
        start()
        test(phone) {
            click("New entry")
            assertListGone()
            phone.goBack(this)
            assertListShown()

            click("New entry")
            onNode(hasSetTextAction() and hasText("Name")).performTextInput("personal/new")
            onNode(hasSetTextAction() and hasText("Login")).performScrollTo().performTextInput("me")
            passwordField().performScrollTo().performTextInput("typed-secret")
            waitForIdle()
            click("Save")
            await { fixture.main.editor.state.value == null && browser.state.value.selected?.path == "personal/new" }
            onNodeWithText("personal/new").assertIsDisplayed()
            assertListGone()
            assertEquals("typed-secret", fixture.content("personal/new").lines().first())
        }
    }

    @Test
    fun `quitting asks about a changed draft first`() {
        start()
        test(Phone()) {
            click("New entry")
            onNode(hasSetTextAction() and hasText("Name")).performTextInput("personal/new")
            waitForIdle()
            isQuitWanted = true
            waitForIdle()
            onNodeWithText("Discard your changes?").assertIsDisplayed()
            click("Keep editing")
            assertEquals(false to 0, isQuitWanted to quits)
            isQuitWanted = true
            waitForIdle()
            click("Discard")
            assertEquals(1, quits)
        }
    }

    @Test
    fun `the PIN pad takes the place of the field, and the choice of the keyboard is saved`() {
        val phone = Phone()
        start()
        fixture.forgetPin()
        test(phone) {
            onNodeWithContentDescription("Copy the password of $SHOP").performClick()
            await { browser.state.value.phase is QuickPhase.Pin }
            onNodeWithText("Use the keyboard").performClick()
            await { fixture.settings.current.value.pinKeyboard }
            onNode(hasContentDescription("YubiKey PIN") and hasSetTextAction()).assertIsDisplayed()
            onNodeWithText("Use the PIN pad").performClick()
            await { !fixture.settings.current.value.pinKeyboard }
            for (digit in "123456") onNodeWithText("$digit").performClick()
            onNodeWithText("OK").performClick()
            await { fixture.clipboard == "hunter2-example" }
            assertListShown()
        }
    }

    @Test
    fun `the question about a key can be read and answered`() {
        for (scale in listOf(1f, 1.5f)) for (size in listOf(Phone.SMALL, Phone.LARGE, Phone.TURNED)) {
            val popup = PopupFixture(newDirectory())
            popup.start(listOf(MAIL))
            popup.paths.store.resolve(".gpg-id").writeText("test@example.invalid\n")
            val keys = popup.paths.store.resolve(".gpg-identities").createDirectories()
            keys.resolve("a.asc").writeBytes(popup.publicKey)
            runBlocking { popup.store.refresh() }.throwIfError()
            val phone = Phone(size, scale)
            popup.use {
                runPhoneTest(phone) {
                    setContent { phone.Screen { MainScreen(popup.main, chooseFile = { null }) {} } }
                    waitForIdle()
                    assertTrue("Trust…" in assertReachable())
                    scrollAndClick("Trust…")
                    assertTrue(assertReachable().containsAll(listOf("Trust this key", "Cancel")))
                    phone.goBack(this)
                    onNodeWithText("Trust this key").assertDoesNotExist()
                }
            }
        }
    }

    @Test
    fun `from 720 dp in width and 480 dp in height on, it is the layout of the desktop, also with a keyboard`() {
        val sizes = listOf(
            DpSize(719.dp, 600.dp) to false, DpSize(720.dp, 479.dp) to false, Phone.TURNED to false,
            DpSize(720.dp, 480.dp) to true, DpSize(914.dp, 600.dp) to true,
        )
        for ([size, isWide] in sizes) for (keyboard in listOf(0.dp, Phone.TURNED_KEYBOARD)) {
            start()
            test(Phone(size, keyboard = keyboard)) {
                open(MAIL)
                if (isWide) searchField().assertIsDisplayed() else searchField().assertDoesNotExist()
                onNodeWithText("Unlock").assertIsDisplayed()
                if (isWide) onNodeWithText("Sync now").assertExists()
            }
        }
    }

    @Test
    fun `quitting from the settings of a tablet asks about a changed draft first`() {
        start()
        test(Phone(TABLET)) {
            click("New entry")
            onNode(hasSetTextAction() and hasText("Name")).performTextInput("personal/new")
            waitForIdle()
            click("Settings")
            onNodeWithText("Discard your changes?").assertIsDisplayed()
            click("Keep editing")
            onNode(hasSetTextAction() and hasText("personal/new")).assertExists()
            click("Settings")
            click("Discard")
            scrollAndClick("Quit")
            assertEquals(1, quits)
        }
    }

    @Test
    fun `every button of a tablet is within reach of a finger`() {
        start()
        test(Phone(TABLET)) {
            unlock()
            assertTrue(assertReachable().containsAll(listOf("New entry", "Settings", "Edit", "Sync now")))
        }
    }

    @Test
    fun `turning the phone loses nothing`() {
        val phone = Phone(DpSize(914.dp, 914.dp))
        phone.size = Phone.LARGE
        start()
        // The screen of the test is as large as both need.
        runPhoneTest(Phone(DpSize(914.dp, 914.dp))) {
            setContent { phone.Screen { MainScreen(fixture.main) {} } }
            await { browser.state.value.hits.size == 2 }
            unlock()
            scrollAndClick("Show")
            onNodeWithText("hunter2-example").assertIsDisplayed()
            for (size in listOf(Phone.TURNED, Phone.LARGE)) {
                phone.size = size
                waitForIdle()
                onNodeWithText("hunter2-example").assertExists()
            }
            scrollAndClick("Edit")
            onNode(hasSetTextAction() and hasText("me")).performScrollTo().performTextReplacement("someone")
            for (size in listOf(Phone.TURNED, Phone.LARGE)) {
                phone.size = size
                waitForIdle()
                onNode(hasSetTextAction() and hasText("someone")).assertExists()
            }
        }
    }

    @Test
    fun `after the process has ended, the entry is there again, locked, and nothing secret was saved`() {
        val phone = Phone()
        start()
        test(phone) {
            searchField().performTextInput("sho")
            await { browser.state.value.hits.size == 1 }
            unlock()
            scrollAndClick("Show")
            val text = phone.saved().toString()
            for (secret in listOf("hunter2", "shop", "personal", "sho,", "login")) assertTrue(secret !in text, text)

            phone.restart(this) {
                browser.hide()
                browser.select(null)
            }
            await { browser.state.value.selected?.path == SHOP }
            onNodeWithText(SHOP).assertIsDisplayed()
            assertListGone()
            assertNull(browser.state.value.entry)
            assertTrue("hunter2" !in semantics())
        }
    }

    @Test
    fun `nothing of a draft is saved for later`() {
        val phone = Phone()
        start()
        test(phone) {
            click("New entry")
            onNode(hasSetTextAction() and hasText("Name")).performTextInput("personal/new")
            passwordField().performScrollTo().performTextInput("typed-secret")
            waitForIdle()
            val text = phone.saved().toString()
            for (part in listOf("new", "typed", "secret")) assertTrue(part !in text, text)
        }
    }
}
