package no.rosbach.pass.ui.main

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.dp
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.ui.Phone
import no.rosbach.pass.ui.edit.EditFixture
import no.rosbach.pass.ui.reveal
import no.rosbach.pass.ui.runPhoneTest
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.AfterTest

/** The main screen on a phone, with a clone from a real server and a simulated card whose PIN is remembered. */
@OptIn(ExperimentalTestApi::class)
@Timeout(120)
internal abstract class MainOnPhone {
    @TempDir
    lateinit var directory: Path

    private var fixtures = 0
    protected lateinit var fixture: EditFixture
    protected val browser get() = fixture.main.browser
    protected var quits = 0
    protected var isQuitWanted by mutableStateOf(false)

    @AfterTest
    fun stop() {
        if (::fixture.isInitialized) fixture.close()
    }

    protected fun start(names: List<String> = listOf(MAIL, SHOP), content: String = CONTENT, prepare: () -> Unit = {}) {
        if (::fixture.isInitialized) fixture.close()
        fixture = EditFixture(directory.resolve("${fixtures++}"))
        fixture.start(*names.map { it to content }.toTypedArray())
        prepare()
    }

    protected fun test(phone: Phone, block: suspend ComposeUiTest.() -> Unit) = runPhoneTest(phone) {
        setContent {
            phone.Screen {
                MainScreen(
                    fixture.main, isQuitWanted = isQuitWanted, onStay = { isQuitWanted = false }, about = EXAMPLE_ABOUT,
                ) { quits++ }
            }
        }
        await { browser.state.value.hits.size == fixture.listed.size }
        block()
    }

    protected fun ComposeUiTest.await(condition: () -> Boolean) {
        waitUntil(timeoutMillis = 10_000) { condition() }
        waitForIdle()
    }

    protected fun ComposeUiTest.click(text: String) {
        onNodeWithText(text).performClick()
        waitForIdle()
    }

    protected fun ComposeUiTest.scrollAndClick(text: String) {
        revealed(onNodeWithText(text)).performClick()
        waitForIdle()
    }

    protected fun ComposeUiTest.revealed(found: SemanticsNodeInteraction) = found.also { reveal(it) }

    protected fun ComposeUiTest.searchField() = onNode(hasContentDescription("Search") and hasSetTextAction())
    protected fun ComposeUiTest.passwordField() = onNode(hasContentDescription("Password") and hasSetTextAction())
    protected fun ComposeUiTest.row(name: String) = onNodeWithText(name.substringAfter('/'), useUnmergedTree = true)
    protected fun ComposeUiTest.open(name: String) {
        row(name).performClick()
        waitForIdle()
    }

    protected fun ComposeUiTest.unlock(name: String = SHOP) {
        open(name)
        scrollAndClick("Unlock")
        await { browser.state.value.entry != null && browser.state.value.phase == QuickPhase.Searching }
    }

    protected fun Phone.goBack(test: ComposeUiTest) {
        back()
        test.waitForIdle()
    }

    protected fun ComposeUiTest.assertListShown() {
        searchField().assertIsDisplayed()
        onNodeWithText("← Back").assertDoesNotExist()
    }

    protected fun ComposeUiTest.assertListGone() {
        searchField().assertDoesNotExist()
        // It may be scrolled away while there is little height.
        onNodeWithText("← Back").assertExists()
    }

    /** A new directory for another fixture. */
    protected fun newDirectory(): Path = directory.resolve("${fixtures++}")

    internal companion object {
        val TABLET = DpSize(800.dp, 600.dp)
        const val MAIL = "personal/mail"
        const val SHOP = "personal/shop"
        const val CONTENT = "hunter2-example\nlogin: me\nurl: https://example.com\notpauth://totp/example\n"
    }
}
