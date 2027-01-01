package no.rosbach.pass.ui.fill

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import no.rosbach.pass.app.fill.NewLogin
import no.rosbach.pass.app.fill.NewLoginState
import no.rosbach.pass.app.fill.TypedLogin
import no.rosbach.pass.cardsim.ManualTap
import no.rosbach.pass.cardsim.TestKey
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.site.AppId
import no.rosbach.pass.core.site.FillTarget
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.ui.Phone
import no.rosbach.pass.ui.assertReachable
import no.rosbach.pass.ui.edit.EditFixture
import no.rosbach.pass.ui.reveal
import no.rosbach.pass.ui.runPhoneTest
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
@Timeout(180)
class NewLoginScreenTest {
    @TempDir
    lateinit var directory: Path

    private var fixtures = 0
    private val tap = ManualTap()
    private lateinit var fixture: EditFixture
    private lateinit var model: NewLogin
    private var discarded = 0

    private val phones = listOf(
        { Phone(Phone.SMALL) },
        { Phone(Phone.SMALL, fontScale = 1.5f) },
        { Phone(Phone.SMALL_TURNED, keyboard = Phone.TURNED_KEYBOARD) },
        { Phone(Phone.LARGE) },
    )

    private fun test(
        phone: Phone = Phone(Phone.LARGE),
        target: FillTarget = NEW_SITE,
        typed: String? = null,
        isFilling: Boolean = typed == null,
        isChange: Boolean = false,
        isAgain: Boolean = false,
        recipients: List<TestKey> = listOf(EditFixture.testKey),
        block: ComposeUiTest.() -> Unit,
    ) {
        fixture = EditFixture(directory.resolve("${fixtures++}"), recipients, tap)
        try {
            fixture.start(SHOP to "hunter2-example\nlogin: alice\nnote\n", OTHER to "pw\n")
            tap.remove()
            runBlocking { fixture.settings.update { it.copy(activeProfile = "personal") }.throwIfError() }
            if (isAgain) changeOnce(target)
            val login = typed?.let { TypedLogin(target, "bob", it.toCharArray()) }
            model = runBlocking { NewLogin.begin(fixture.filling, target, "Shop", isChange, login) }
            runPhoneTest(phone) {
                setContent {
                    phone.Screen {
                        NewLoginScreen(
                            model, "Shop", isFilling, hasUsernameField = true, hasOldPasswordField = isChange,
                        ) { discarded++ }
                    }
                }
                block()
            }
            model.close()
        } finally {
            fixture.close()
        }
    }

    /** Another change of [SHOP] for [target], before the one that shows. */
    private fun changeOnce(target: FillTarget) = runBlocking {
        val first = NewLogin.begin(fixture.filling, target, "Shop", isChange = true, typed = null)
        first.update(EntryName.parse(SHOP).throwIfError())
        tap.hold(fixture.simulated)
        val _ = first.state.first { it is NewLoginState.Saved }
        first.close()
        tap.remove()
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

    private fun ComposeUiTest.awaitSaved() = await { model.state.value is NewLoginState.Saved }

    private fun field(label: String) = hasSetTextAction() and hasText(label)

    @Test
    fun `a new password shows what it is saved as, and that can be changed`() = test {
        onNodeWithText("New password for new.example").assertIsDisplayed()
        onNodeWithText("The entry is remembered for new.example.").assertExists()
        val password = model.editor.password().concatToString()
        assertTrue(password.isNotEmpty())
        onNodeWithText(password).assertDoesNotExist()
        click("Show")
        onNodeWithText(password).assertExists()
        click("Generate again")
        onNodeWithText(password).assertDoesNotExist()
        val second = model.editor.password().concatToString()
        onNodeWithText(second).assertExists()
        click("Copy")
        assertEquals(second, fixture.clipboard)

        onNode(field("Name")).performTextReplacement("bad//name")
        await { onAllNodesWithText("Save and fill").fetchSemanticsNodes().isNotEmpty() }
        await { model.editor.state.value?.canSave == false }
        onNodeWithText("Save and fill").assertIsNotEnabled()
        onNode(field("Name")).performTextReplacement("personal/new")
        onNode(field("User name")).performTextReplacement("carol")
        await { model.editor.state.value?.canSave == true }
        onNodeWithText("Save and fill").assertIsEnabled()
        click("Save and fill")
        awaitSaved()
        val filled = assertIs<NewLoginState.Saved>(model.state.value).filled
        assertEquals("carol" to second, filled.username to filled.password?.concatToString())
        // It is about to close.
        onNodeWithText("New password for new.example").assertDoesNotExist()
        assertEquals(0, discarded)
        tap.hold(fixture.simulated)
        fixture.rememberPin()
        assertEquals("$second\nlogin: carol\nurl: https://new.example\n", fixture.content("personal/new"))
    }

    @Test
    fun `an update says what it replaces, asks for the key, and can be a new entry instead`() =
        test(target = SITE, typed = "typed") {
            onNodeWithText("Save the login for example.com").assertIsDisplayed()
            // It may be the entry of someone else, so that isn't chosen beforehand.
            onNode(field("Name")).assertExists()
            assertEquals("$SHOP/bob", model.editor.state.value?.draft?.name)
            onNodeWithText("Or replace the password of an entry:").assertExists()
            click(SHOP)
            onNodeWithText(SHOP).assertIsDisplayed()
            onNodeWithText("Only the password of this entry is replaced. Its other lines stay as they are.")
                .assertIsDisplayed()
            onNodeWithText("This password is for the user bob.").assertIsDisplayed()
            onNode(field("Name")).assertDoesNotExist()
            click("Save as another")
            onNode(field("Name")).assertExists()
            click(SHOP)
            click("Update")
            awaitText(HOLD)
            click("Cancel")
            await { onAllNodesWithText("Update").fetchSemanticsNodes().isNotEmpty() }
            assertEquals(0, discarded)
            click("Update")
            awaitText(HOLD)
            onNodeWithText(SHOP).assertIsDisplayed()
            tap.hold(fixture.simulated)
            awaitText(OTHER_USER)
            assertEquals("hunter2-example\nlogin: alice\nnote\n", fixture.content(SHOP))
            onNodeWithText("Update").assertDoesNotExist()
            click("Cancel")
            onNodeWithText(OTHER_USER).assertDoesNotExist()
            assertEquals(0, discarded)
            click("Update")
            awaitText(OTHER_USER)
            click("Update anyway")
            awaitSaved()
            assertEquals("typed\nlogin: alice\nnote\n", fixture.content(SHOP))
        }

    @Test
    fun `the entry of another user can stay as it is, after the question`() = test(target = SITE, typed = "typed") {
        click(SHOP)
        click("Update")
        awaitText(HOLD)
        tap.hold(fixture.simulated)
        awaitText(OTHER_USER)
        click("Save as another")
        onNodeWithText(OTHER_USER).assertDoesNotExist()
        onNode(field("User name")).assertExists()
        click("Save")
        awaitSaved()
        assertEquals("hunter2-example\nlogin: alice\nnote\n", fixture.content(SHOP))
        assertEquals("typed\nlogin: bob\nurl: https://example.com\n", fixture.content("$SHOP/bob"))
    }

    private fun ComposeUiTest.assertChosen(option: String, other: String) {
        val node = onNodeWithText(option)
        reveal(node)
        node.assertIsDisplayed().assertIsSelected()
        onNodeWithText(other).assertIsNotSelected()
    }

    @Test
    fun `soon after another change, the user can choose which old password is filled in`() {
        test(target = SITE, isChange = true, isAgain = true) {
            onNodeWithText("If the site refused the last change, the old password is still the one from before.")
                .assertExists()
            onNodeWithText(OLD_FILLED_IN).assertDoesNotExist()
            assertChosen(BEFORE, NOW)
            click(NOW)
            assertChosen(NOW, BEFORE)
            click(BEFORE)
            assertChosen(BEFORE, NOW)
            click("Update and fill")
            awaitText(HOLD)
            tap.hold(fixture.simulated)
            awaitSaved()
            val filled = assertIs<NewLoginState.Saved>(model.state.value).filled
            assertEquals("hunter2-example", filled.oldPassword?.concatToString())
        }
        // It isn't kept for the first one.
        test(target = SITE, isChange = true) {
            onNodeWithText(OLD_FILLED_IN).assertExists()
            onNodeWithText(BEFORE).assertDoesNotExist()
        }
    }

    @Test
    fun `an old password that is gone by then is told of, and nothing is changed`() =
        test(target = SITE, isChange = true, isAgain = true) {
            click("Update and fill")
            awaitText(HOLD)
            fixture.forgetReplaced()
            tap.hold(fixture.simulated)
            awaitText(
                "The password from before isn't kept any more, so nothing was changed. It is only in the git history " +
                    "now. Update again to fill in the one that the entry has now.",
            )
            onNodeWithText(OLD_FILLED_IN).assertExists()
            onNodeWithText(BEFORE).assertDoesNotExist()
            onNodeWithText("Update and fill").assertExists()
        }

    @Test
    fun `an entry that is only a guess is asked about before it is changed`() {
        val app = FillTarget.App(AppId("com.example.evil", "c".repeat(64)))
        val question = "Is this the entry for \"Shop\" (com.example.evil)?"
        test(target = app, isChange = true) {
            onNode(field("Name")).assertExists()
            click(SHOP)
            onNodeWithText(question).assertDoesNotExist()
            click("Update and fill")
            awaitText(question)
            onNodeWithText(HOLD).assertDoesNotExist()
            onNodeWithText("Update and fill").assertDoesNotExist()
            click("Cancel")
            onNodeWithText(question).assertDoesNotExist()
            click("Update and fill")
            awaitText(question)
            click("Fill in")
            awaitText(HOLD)
            tap.hold(fixture.simulated)
            awaitSaved()
        }
        test(target = app, typed = "typed") {
            click(SHOP)
            click("Update")
            awaitText(question)
            click("Update anyway")
            awaitText(HOLD)
        }
    }

    @Test
    fun `what was typed isn't replaced by a made password`() = test(typed = "typed") {
        onNodeWithText("Copy").assertExists()
        onNodeWithText("Generate").assertDoesNotExist()
        onNodeWithText("Generate again").assertDoesNotExist()
    }

    @Test
    fun `a password that is in use is only discarded after a question`() {
        val phone = Phone(Phone.LARGE)
        test(phone, typed = "typed") {
            click("Cancel")
            assertEquals(0, discarded)
            onNodeWithText("Discard this login? It isn't saved.").assertIsDisplayed()
            runOnUiThread { phone.back() }
            waitForIdle()
            onNodeWithText("Discard this login? It isn't saved.").assertDoesNotExist()
            assertEquals("typed", model.editor.password().concatToString())
            runOnUiThread { phone.back() }
            waitForIdle()
            click("Discard")
            assertEquals(1, discarded)
        }
        test {
            click("Cancel")
            assertEquals(2, discarded)
        }
        test {
            click("Show")
            click("Cancel")
            onNodeWithText("Discard this password? It isn't saved.").assertIsDisplayed()
            click("Keep it")
            assertEquals(2, discarded)
            // As it was.
            onNodeWithText(model.editor.password().concatToString()).assertExists()
        }
    }

    @Test
    fun `what goes wrong shows in the sheet, which stays`() =
        test(typed = "typed", recipients = listOf(EditFixture.testKey, EditFixture.revokedKey)) {
            click("Save")
            await { (model.state.value as? NewLoginState.Open)?.problem != null }
            assertFalse(fixture.listed.contains("new.example"))
            await { onAllNodes(hasText("Commit a new public key", substring = true)).fetchSemanticsNodes().size == 1 }
            onNodeWithText("Save").assertExists()
            assertEquals("typed", model.editor.password().concatToString())
        }

    @Test
    fun `a page that isn't encrypted is told of before anything is filled in`() =
        test(target = NEW_SITE.copy(isSecure = false)) {
            onNodeWithText("This page isn't encrypted. Others on the network can read what you fill in.").assertExists()
        }

    @Test
    @DisabledOnOs(
        OS.WINDOWS,
        disabledReason = "Fill now often takes too long there, and nobody knows why. Only phones have this screen",
    )
    fun `everything can be reached, on each phone`() {
        for (phone in phones) {
            test(phone(), target = SITE) {
                val new = assertReachable()
                val expected = listOf("Show", "Copy", "Generate again", "Save and fill", "Cancel", SHOP, "Password")
                assertTrue(new.containsAll(expected), "$new")
                click("Show")
                assertReachable()
                click("Cancel")
                assertEquals(listOf("Keep it", "Discard"), assertReachable())
            }
            test(phone(), target = SITE, isChange = true) {
                val update = assertReachable()
                assertTrue(update.containsAll(listOf("Update and fill", "Save as another", "Cancel")), "$update")
                val hint = onNodeWithText("The password that the entry has now is filled in too, as the old one.")
                reveal(hint)
                hint.assertIsDisplayed()
                // An entry that isn't there yet has no old one.
                click("Save as another")
                hint.assertDoesNotExist()
                click(SHOP)
                val held = fixture.changeAndHang(OTHER, "work/renamed")
                click("Update and fill")
                awaitText(HOLD)
                tap.hold(fixture.simulated)
                awaitText("It is saved. Sending your changes to the server. Keep the key there.")
                assertEquals(listOf("Fill now"), assertReachable())
                click("Fill now")
                awaitSaved()
                held.countDown()
            }
            test(phone(), target = SITE, isChange = true, isAgain = true) {
                val again = assertReachable()
                assertTrue(again.containsAll(listOf(BEFORE, NOW, "Update and fill")), "$again")
            }
            test(phone(), target = SITE, typed = "typed") {
                click(SHOP)
                click("Update")
                awaitText(HOLD)
                tap.hold(fixture.simulated)
                awaitText(OTHER_USER)
                val question = assertReachable()
                assertTrue(question.containsAll(listOf("Update anyway", "Save as another", "Cancel")), "$question")
            }
            test(phone(), recipients = listOf(EditFixture.testKey, EditFixture.expiredKey), typed = "typed") {
                click("Save")
                awaitText("Encrypt anyway")
                val question = assertReachable()
                assertTrue(question.containsAll(listOf("Encrypt anyway", "Cancel")), "$question")
                click("Encrypt anyway")
                awaitSaved()
            }
        }
    }

    private companion object {
        const val SHOP = "personal/example.com"
        const val OTHER = "work/other"
        const val OTHER_USER = "This entry is for the user alice, but the password is for bob."
        const val OLD_FILLED_IN = "The password that the entry has now is filled in too, as the old one."
        const val BEFORE = "The one from before"
        const val NOW = "The one that the entry has now"
        const val HOLD = "Hold your YubiKey to the back of the phone, or plug it in."
        val BROWSER = AppId("com.android.chrome", "a".repeat(64))
        val SITE = FillTarget.Website("example.com", isSecure = true, BROWSER)
        val NEW_SITE = SITE.copy(host = "new.example")
    }
}
