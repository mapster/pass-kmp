package no.rosbach.pass.ui.fill

import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasScrollToNodeAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import kotlinx.coroutines.runBlocking
import no.rosbach.pass.app.fill.FillModel
import no.rosbach.pass.app.fill.FillState
import no.rosbach.pass.app.fill.FormKind
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.cardsim.ManualTap
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.site.AppId
import no.rosbach.pass.core.site.FillTarget
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.ui.LocalIsAsking
import no.rosbach.pass.ui.Phone
import no.rosbach.pass.ui.assertReachable
import no.rosbach.pass.ui.edit.EditFixture
import no.rosbach.pass.ui.main.MainScreen
import no.rosbach.pass.ui.reveal
import no.rosbach.pass.ui.runPhoneTest
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
@Timeout(180)
class FillScreenTest {
    @TempDir
    lateinit var directory: Path

    private var fixtures = 0
    private val tap = ManualTap()
    private lateinit var fixture: EditFixture
    private lateinit var model: FillModel
    private var cancelled = 0

    private val phones = listOf(
        { Phone(Phone.SMALL) },
        { Phone(Phone.SMALL, fontScale = 1.5f) },
        { Phone(Phone.SMALL_TURNED, keyboard = Phone.TURNED_KEYBOARD) },
        { Phone(Phone.LARGE) },
    )

    private fun test(
        phone: Phone = Phone(Phone.LARGE),
        target: FillTarget = SITE,
        start: String? = SHOP,
        hasPin: Boolean = true,
        block: ComposeUiTest.() -> Unit,
    ) {
        fixture = EditFixture(directory.resolve("${fixtures++}"), phone = tap)
        try {
            fixture.start(SHOP to "hunter2-example\nlogin: me\n", BANK to "pw\n")
            tap.remove()
            if (!hasPin) fixture.card.clearPin()
            model = FillModel(
                fixture.filling, target, FormKind.LOGIN, start?.let { EntryName.parse(it).throwIfError() },
            )
            runPhoneTest(phone) {
                setContent { phone.Screen { FillScreen(model, "Shop") { cancelled++ } } }
                block()
            }
            model.close()
        } finally {
            fixture.close()
        }
    }

    private fun ComposeUiTest.await(condition: () -> Boolean) {
        waitUntil(timeoutMillis = 10_000) { condition() }
        waitForIdle()
    }

    private fun ComposeUiTest.awaitText(text: String) =
        await { onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    private fun ComposeUiTest.click(text: String) {
        val node = onNodeWithText(text)
        reveal(node)
        node.performClick()
        waitForIdle()
    }

    @Test
    fun `the search says for what it is, and chooses an entry`() = test(target = APP, start = null) {
        awaitText("example.com")
        onNodeWithText("Fill in \"Shop\" (com.example.android)").assertIsDisplayed()
        onNodeWithText("What you choose is remembered for \"Shop\" (com.example.android).").assertIsDisplayed()
        onNode(hasSetTextAction()).performTextInput("wo ba")
        await { (model.state.value as? FillState.Choosing)?.hits?.size == 1 }
        onNodeWithText("example.com").assertDoesNotExist()
        click("bank")
        awaitText(HOLD)
        onNodeWithText("Fill in \"Shop\" (com.example.android)").assertIsDisplayed()
        onNodeWithText(BANK).assertIsDisplayed()
        onNodeWithText("If it is there already, take it away first.").assertIsDisplayed()

        // Back to the search, as it was.
        click("Cancel")
        awaitText("bank")
        onNodeWithText(HOLD).assertDoesNotExist()
        onNode(hasSetTextAction()).assertIsDisplayed()
        assertEquals("wo ba", assertIs<FillState.Choosing>(model.state.value).query)
        assertEquals(0, cancelled)
        click("Cancel")
        assertEquals(1, cancelled)
    }

    @Test
    fun `a page that isn't encrypted is asked about, and then it asks for the key`() =
        test(target = SITE.copy(isSecure = false)) {
            awaitText("This page isn't encrypted. Others on the network can read what you fill in.")
            onNodeWithText("Fill in example.com").assertIsDisplayed()
            onNodeWithText(SHOP).assertIsDisplayed()
            click("Fill in anyway")
            awaitText(HOLD)
            tap.hold(fixture.simulated)
            await { model.state.value is FillState.Done }
            // It is about to close. The card may be in use for a moment more.
            await { onAllNodesWithText("Fill in example.com").fetchSemanticsNodes().isEmpty() }
        }

    @Test
    fun `everything can be reached, on each phone`() {
        for (phone in phones) {
            test(phone(), target = APP) {
                awaitText("Fill the password for $SHOP in \"Shop\" (com.example.android)?")
                val question = assertReachable()
                assertTrue(question.containsAll(listOf("Fill in", "Search in pass…", "Cancel")), "$question")
                click("Search in pass…")
                await { (model.state.value as? FillState.Choosing)?.hits?.size == 2 }
                val search = assertReachable()
                assertTrue("Search" in search && "Cancel" in search, "$search")
                // On a low screen it isn't there before that.
                onNode(hasScrollToNodeAction()).performScrollToNode(hasText("bank"))
                onNodeWithText("bank").assertIsDisplayed()
            }
            test(phone(), hasPin = false) {
                awaitText("YubiKey PIN")
                val pad = assertReachable()
                assertTrue(pad.containsAll(listOf("1", "OK", "Use the keyboard", "Cancel")), "$pad")
                onNodeWithText("Fill in example.com").assertExists()
            }
        }
    }

    @Test
    fun `while the changes are sent, it says to keep the key there, and can be told to fill in now`() {
        for (phone in phones) {
            test(phone()) {
                val held = fixture.changeAndHang(BANK, "work/other")
                awaitText(HOLD)
                tap.hold(fixture.simulated)
                awaitText("Sending your changes to the server. Keep the key there.")
                onNodeWithText("Fill in example.com").assertExists()
                onNodeWithText(HOLD).assertDoesNotExist()
                assertEquals(listOf("Fill now"), assertReachable())
                click("Fill now")
                await { model.state.value is FillState.Done }
                assertEquals(1, fixture.unpushed)
                held.countDown()
                await { fixture.unpushed == 0 }
                assertEquals(0, cancelled)
            }
        }
    }

    @Test
    fun `what another fill asks for isn't said to be for this one`() = test(target = APP, start = null) {
        awaitText("bank")
        onNodeWithText("Fill in \"Shop\" (com.example.android)").assertIsDisplayed()
        FillModel(fixture.filling, SITE, FormKind.LOGIN, EntryName.parse(SHOP).throwIfError()).use {
            awaitText(HOLD)
            onNodeWithText(SHOP).assertIsDisplayed()
            onNodeWithText("Fill in \"Shop\" (com.example.android)").assertDoesNotExist()
        }
        awaitText("bank")
        onNodeWithText("Fill in \"Shop\" (com.example.android)").assertIsDisplayed()
    }

    @Test
    fun `the way back of the phone goes from the question to nothing`() {
        val phone = Phone(Phone.LARGE)
        test(phone, target = APP) {
            awaitText("Search in pass…")
            phone.back()
            waitForIdle()
            assertEquals(1, cancelled)
        }
    }

    @Test
    fun `the main window behind it asks for nothing meanwhile`() {
        var isAsking by mutableStateOf(false)
        val phone = Phone(Phone.LARGE)
        fixture = EditFixture(directory, phone = tap)
        fixture.start(SHOP to "hunter2-example\n")
        tap.remove()
        runPhoneTest(phone) {
            setContent {
                phone.Screen {
                    CompositionLocalProvider(LocalIsAsking provides isAsking) { MainScreen(fixture.main) {} }
                }
            }
            model = FillModel(fixture.filling, SITE, FormKind.LOGIN, EntryName.parse(SHOP).throwIfError())
            await { fixture.main.browser.state.value.phase is QuickPhase.Tap }
            onNodeWithText(HOLD).assertDoesNotExist()
            tap.hold(fixture.simulated)
            await { model.state.value is FillState.Done }
            mainClock.advanceTimeBy(500)
            assertEquals(emptyList(), phone.vibrations)
            tap.remove()

            // On its own, it does.
            isAsking = true
            waitForIdle()
            runBlocking { fixture.main.browser.select(EntryName.parse(SHOP).throwIfError()) }
            fixture.main.browser.unlock()
            awaitText(HOLD)
        }
        model.close()
        fixture.close()
    }

    private companion object {
        const val SHOP = "personal/example.com"
        const val BANK = "work/bank"
        const val HOLD = "Hold your YubiKey to the back of the phone, or plug it in."
        val SITE = FillTarget.Website("example.com", isSecure = true, AppId("com.android.chrome", "a".repeat(64)))
        val APP = FillTarget.App(AppId("com.example.android", "b".repeat(64)))
    }
}
