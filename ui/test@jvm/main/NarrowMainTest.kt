package no.rosbach.pass.ui.main

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasScrollToIndexAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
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
import no.rosbach.pass.ui.edit.EditFixture
import no.rosbach.pass.ui.quick.PopupFixture
import no.rosbach.pass.ui.runPhoneTest
import no.rosbach.pass.ui.semantics
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** The main screen on a phone, with a clone from a real server and a simulated card whose PIN is remembered. */
@OptIn(ExperimentalTestApi::class)
@Timeout(120)
class NarrowMainTest {
    @TempDir
    lateinit var directory: Path

    private var fixtures = 0
    private lateinit var fixture: EditFixture
    private val browser get() = fixture.main.browser
    private var quits = 0
    private var isQuitWanted by mutableStateOf(false)

    @AfterTest
    fun stop() {
        if (::fixture.isInitialized) fixture.close()
    }

    private fun start(names: List<String> = listOf(MAIL, SHOP), content: String = CONTENT, prepare: () -> Unit = {}) {
        if (::fixture.isInitialized) fixture.close()
        fixture = EditFixture(directory.resolve("${fixtures++}"))
        fixture.start(*names.map { it to content }.toTypedArray())
        prepare()
    }

    private fun test(phone: Phone, block: suspend ComposeUiTest.() -> Unit) = runPhoneTest(phone) {
        setContent {
            phone.Screen {
                MainScreen(fixture.main, isQuitWanted = isQuitWanted, onStay = { isQuitWanted = false }) { quits++ }
            }
        }
        await { browser.state.value.hits.size == fixture.listed.size }
        block()
    }

    /** On a small phone, a large one, and the small one with large letters. */
    private fun onEachPhone(prepare: () -> Unit = {}, block: suspend ComposeUiTest.(Phone) -> Unit) {
        for (phone in listOf(Phone(Phone.SMALL), Phone(Phone.LARGE), Phone(Phone.SMALL, fontScale = 1.5f))) {
            start(prepare = prepare)
            test(phone) { block(phone) }
        }
    }

    private fun ComposeUiTest.await(condition: () -> Boolean) {
        waitUntil(timeoutMillis = 10_000) { condition() }
        waitForIdle()
    }

    private fun ComposeUiTest.click(text: String) {
        onNodeWithText(text).performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.scrollAndClick(text: String) {
        onNodeWithText(text).performScrollTo().performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.searchField() = onNode(hasContentDescription("Search") and hasSetTextAction())
    private fun ComposeUiTest.passwordField() = onNode(hasContentDescription("Password") and hasSetTextAction())
    private fun ComposeUiTest.row(name: String) = onNodeWithText(name.substringAfter('/'), useUnmergedTree = true)
    private fun ComposeUiTest.open(name: String) {
        row(name).performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.unlock(name: String = SHOP) {
        open(name)
        scrollAndClick("Unlock")
        await { browser.state.value.entry != null && browser.state.value.phase == QuickPhase.Searching }
    }

    private fun Phone.goBack(test: ComposeUiTest) {
        back()
        test.waitForIdle()
    }

    private fun ComposeUiTest.assertListShown() {
        searchField().assertIsDisplayed()
        onNodeWithText("← Back").assertDoesNotExist()
    }

    private fun ComposeUiTest.assertListGone() {
        searchField().assertDoesNotExist()
        onNodeWithText("← Back").assertIsDisplayed()
    }

    // The list, and an entry.

    @Test
    fun `the list has the search at the top and one line for the sync at the bottom`() = onEachPhone { phone ->
        assertListShown()
        // Or the keyboard would hide the entries.
        searchField().assertIsNotFocused()
        val screen = phone.size
        assertTrue(searchField().fetchSemanticsNode().positionInRoot.y < 20)
        val sync = onNodeWithText("Details").fetchSemanticsNode()
        assertTrue(sync.positionInRoot.y + sync.size.height > screen.height.value - 10, "${sync.boundsInRoot}")
        onNodeWithText("Not synced yet").assertIsDisplayed()
        onNodeWithText("Choose an entry", substring = true).assertDoesNotExist()
        assertFalse(phone.canGoBack)

        searchField().performTextInput("sho")
        await { browser.state.value.hits.size == 1 }
        row(SHOP).assertIsDisplayed()
        row(MAIL).assertDoesNotExist()
        val _ = assertReachable()
    }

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
    fun `the button of a row copies the password without opening the entry`() = onEachPhone { phone ->
        onNodeWithContentDescription("Copy the password of $SHOP").performClick()
        await { fixture.clipboard != null }
        assertEquals("hunter2-example", fixture.clipboard)
        assertListShown()
        assertNull(browser.state.value.entry)
        onNodeWithText("Copied. Cleared", substring = true).assertIsDisplayed()
        assertFalse(phone.canGoBack)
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

    // What fills the screen.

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
        click("Settings")
        assertListGone()
        val settings = assertReachable()
        assertTrue(settings.containsAll(listOf("Copy", "Store health", "Forget PIN", "Quit")), "$settings")

        scrollAndClick("Store health")
        await { fixture.main.health.state.value.scan != null && !fixture.main.health.state.value.isScanning }
        assertListGone()
        assertTrue("Scan again" in assertReachable())
        phone.goBack(this)
        onNodeWithText("Trusted keys").assertExists()
        phone.goBack(this)
        assertListShown()

        click("Details")
        assertListGone()
        assertEquals(listOf("← Back", "Sync now"), assertReachable())
        scrollAndClick("Sync now")
        await { !fixture.main.isSyncing.value }
        phone.goBack(this)
        assertListShown()
        assertFalse(phone.canGoBack)
        onNodeWithText("Synced just now").assertIsDisplayed()
    }

    @Test
    fun `the conflicts fill the screen`() = onEachPhone(
        prepare = {
            fixture.changeOnBoth(
                Triple(MAIL, "mine-secret\nlogin: me\n", "theirs-secret\n"), Triple(SHOP, "mine\n", null),
            )
        },
    ) { phone ->
        onNodeWithText("Sync stopped", substring = true).assertIsDisplayed()
        click("Details")
        assertTrue("Choose which to keep" in assertReachable())
        scrollAndClick("Choose which to keep")
        assertListGone()
        val choices = assertReachable()
        assertTrue("Keep the chosen versions" in choices, "$choices")
        onNodeWithContentDescription("Show This device of $MAIL").performScrollTo().performClick()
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

        onNode(hasSetTextAction() and hasText("me")).performScrollTo().performTextReplacement("someone")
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

    // The question about a key.

    @Test
    fun `the question about a key can be read and answered`() {
        for (scale in listOf(1f, 1.5f)) for (size in listOf(Phone.SMALL, Phone.LARGE)) {
            val popup = PopupFixture(directory.resolve("${fixtures++}"))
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

    // Wide, turned, and ended by Android.

    @Test
    fun `from 720 dp on, it is the layout of the desktop`() {
        for ([width, isWide] in listOf(719 to false, 720 to true, 914 to true)) {
            start()
            test(Phone(DpSize(width.dp, 600.dp))) {
                open(SHOP)
                if (isWide) searchField().assertIsDisplayed() else searchField().assertDoesNotExist()
                onNodeWithText("Unlock").assertIsDisplayed()
                if (isWide) onNodeWithText("Sync now").assertIsDisplayed()
            }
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

    private companion object {
        const val MAIL = "personal/mail"
        const val SHOP = "personal/shop"
        const val CONTENT = "hunter2-example\nlogin: me\nurl: https://example.com\notpauth://totp/example\n"
    }
}
