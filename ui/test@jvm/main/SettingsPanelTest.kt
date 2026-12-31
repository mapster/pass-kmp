package no.rosbach.pass.ui.main

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isToggleable
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import no.rosbach.pass.app.HiddenBy
import no.rosbach.pass.app.Hotkey
import no.rosbach.pass.app.HotkeyAnswer
import no.rosbach.pass.app.HotkeyStatus
import no.rosbach.pass.app.PhoneRules
import no.rosbach.pass.app.SettingsFile
import no.rosbach.pass.app.about.VERSION
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.fill.FillRules
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.AppFileUnusable
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.site.AppId
import no.rosbach.pass.core.site.FillTarget
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.git.ssh.CardSshIdentity
import no.rosbach.pass.ui.AppTheme
import no.rosbach.pass.ui.StartAtLogin
import no.rosbach.pass.ui.components.PinGuard
import no.rosbach.pass.ui.quick.PopupFixture
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

@OptIn(ExperimentalTestApi::class)
@Timeout(60)
class SettingsPanelTest {
    @TempDir
    lateinit var directory: Path

    /** Not null to be on a phone. */
    private var phone: PhoneRules? = null
    private val fixture by lazy { PopupFixture(directory, phone = phone) }
    private val settings get() = fixture.settings.current.value
    private var quits = 0
    private var onLicences: (() -> Unit)? = null

    @AfterTest
    fun stop() = fixture.close()

    private fun ComposeUiTest.show(startAtLogin: StartAtLogin? = null, hotkey: () -> HotkeyStatus? = { null }) {
        fixture.start(listOf("personal/mail"))
        val guard = PinGuard { QuickPhase.Searching }
        setContent {
            AppTheme {
                SettingsPanel(fixture.main, guard, hotkey(), startAtLogin, onHealth = {}, onLicences) { quits++ }
            }
        }
        waitForIdle()
    }

    private fun ComposeUiTest.await(condition: () -> Boolean) {
        waitUntil(timeoutMillis = 10_000) { condition() }
        waitForIdle()
    }

    private fun ComposeUiTest.field(label: String) = onNode(hasContentDescription(label, substring = true))

    @Test
    fun `each number is saved with its button, and not before`() {
        runComposeUiTest {
            show()
            val cases = listOf(
                "Forget the PIN after" to { settings.pinIdleMinutes },
                "Clear the clipboard after" to { settings.clipboardSeconds },
                "Sync by itself after" to { settings.syncAfterMinutes },
                "Warn about a key" to { settings.expiryWarningDays },
            )
            for ([label, saved] in cases) {
                onNodeWithText("Save").assertDoesNotExist()
                val before = saved()
                field(label).performScrollTo().performTextReplacement("33")
                waitForIdle()
                assertEquals(before, saved())
                onNodeWithText("Save").performClick()
                await { saved() == 33 }
            }
            assertEquals(settings, SettingsFile.open(fixture.paths).throwIfError().current.value)
        }
    }

    @Test
    fun `a setting out of range can't be saved`() {
        runComposeUiTest {
            show()
            for (typed in listOf("4", "601", "", "x", "999999")) {
                field("Clear the clipboard after").performTextReplacement(typed)
                field("Clear the clipboard after").performKeyInput { pressKey(Key.Enter) }
                waitUntil { runCatching { onNodeWithText(RANGE).assertIsDisplayed() }.isSuccess }
                assertEquals(45, settings.clipboardSeconds)
            }
            field("Clear the clipboard after").performTextReplacement("10")
            onNodeWithText("Save").performClick()
            await { settings.clipboardSeconds == 10 }
            onNodeWithText(RANGE).assertDoesNotExist()
        }
    }

    @Test
    fun `the public key is copied to stay, and trusted keys are listed`() {
        runComposeUiTest {
            show()
            onNodeWithText("No YubiKey has been chosen for the sync.").performScrollTo().assertIsDisplayed()
            // The store can't be synced, so it couldn't be used.
            onNodeWithText("Use this YubiKey").assertDoesNotExist()

            val connector = SimCardConnector(SoftwareOpenPgpCard(testKey))
            val card = CardAccess(connector, fixture.settings.current, fixture.scope)
            val line = runBlocking { CardSshIdentity.read(card.session) }.throwIfError().toLine()
            val _ = fixture.settings.update {
                it.copy(cardIdentity = line, trustedKeys = setOf("0123456789ABCDEF0123456789ABCDEF01234567"))
            }
            waitForIdle()
            onNodeWithContentDescription("Copy the SSH key").performScrollTo().performClick()
            assertEquals(line, fixture.clipboard)
            assertNull(fixture.main.clipboard.clearsAt.value)
            onNodeWithText("0123 4567 89AB CDEF 0123 4567 89AB CDEF 0123 4567").performScrollTo().assertIsDisplayed()
        }
    }

    @Test
    fun `the settings say what this is, and where it is from`() {
        runComposeUiTest {
            show()
            for (text in listOf("pass-kmp $VERSION", "Copyright 2026 Alexander Hoem Rosbach", "Apache License 2.0")) {
                onNodeWithText(text).performScrollTo().assertIsDisplayed()
            }
            onNodeWithContentDescription("Copy the address").performScrollTo().performClick()
            await { fixture.clipboard == "https://github.com/mapster/pass-kmp" }
        }
    }

    @Test
    fun `the licences are only offered where there is a list of them`() {
        runComposeUiTest {
            show()
            onNodeWithText("Licences").assertDoesNotExist()
        }
        var opened = 0
        onLicences = { opened++ }
        runComposeUiTest {
            show()
            onNodeWithText("Licences").performScrollTo().performClick()
            assertEquals(1, opened)
        }
    }

    @Test
    fun `the PIN can be forgotten, and the app quit`() {
        runComposeUiTest {
            show()
            onNodeWithText("Forget PIN").performScrollTo().assertIsNotEnabled()
            fixture.unlock()
            waitForIdle()
            onNodeWithText("Forget PIN").performClick()
            await { !fixture.main.pinCached.value }

            onNodeWithText("Quit").performClick()
            assertEquals(1, quits)
        }
    }

    @Test
    fun `a hotkey is saved with its button, also when there is none or the default`() {
        runComposeUiTest {
            show { HotkeyStatus(DEFAULT, DEFAULT, HotkeyAnswer.DONE) }
            onNodeWithText("ctrl+alt+p").performScrollTo().assertIsDisplayed()
            onNodeWithText(BINDING).assertDoesNotExist()
            for ([typed, saved] in listOf("Meta + Space" to "meta+space", "" to "", "alt+ctrl+p" to null)) {
                field(HOTKEY).performTextReplacement(typed)
                onNodeWithText("Save").performScrollTo().performClick()
                await { settings.popupHotkey == saved }
                onNodeWithText("Save").assertDoesNotExist()
            }
        }
    }

    @Test
    fun `what isn't a hotkey isn't saved, and stays in the field`() {
        runComposeUiTest {
            show { HotkeyStatus(DEFAULT, DEFAULT, HotkeyAnswer.DONE) }
            field(HOTKEY).performScrollTo().performTextReplacement("shift+p")
            field(HOTKEY).performKeyInput { pressKey(Key.Enter) }
            onNodeWithText("That isn't a hotkey.", substring = true).performScrollTo().assertIsDisplayed()
            onNodeWithText("shift+p").assertIsDisplayed()
            assertNull(settings.popupHotkey)
        }
    }

    @Test
    fun `a hotkey that is taken is shown as an error in the settings`() {
        runComposeUiTest {
            var status by mutableStateOf(HotkeyStatus(DEFAULT, DEFAULT, HotkeyAnswer.REFUSED))
            show { status }
            onNodeWithText("ctrl+alt+p doesn't work", substring = true).performScrollTo().assertIsDisplayed()

            field(HOTKEY).performTextReplacement("ctrl+f1")
            onNodeWithText("Save").performScrollTo().performClick()
            await { settings.popupHotkey == "ctrl+f1" }
            onNodeWithText("doesn't work", substring = true).assertDoesNotExist()
            status = HotkeyStatus(DEFAULT, Hotkey.parse("ctrl+f1"), HotkeyAnswer.REFUSED)
            waitForIdle()
            onNodeWithText("ctrl+f1 doesn't work", substring = true).performScrollTo().assertIsDisplayed()
        }
    }

    @Test
    fun `a system that hasn't answered yet isn't told about as a hotkey that is taken`() {
        runComposeUiTest {
            var status by mutableStateOf(HotkeyStatus(DEFAULT, DEFAULT, HotkeyAnswer.WAITING))
            show { status }
            onNodeWithText("ctrl+alt+p doesn't work yet, as the system hasn't answered.").performScrollTo()
                .assertIsDisplayed()
            onNodeWithText("Another program", substring = true).assertDoesNotExist()

            field(HOTKEY).performTextReplacement("")
            onNodeWithText("Save").performScrollTo().performClick()
            await { settings.popupHotkey == "" }
            onNodeWithText("answered", substring = true).assertDoesNotExist()
            status = HotkeyStatus(DEFAULT, null, HotkeyAnswer.WAITING)
            waitForIdle()
            onNodeWithText("The system hasn't answered yet.", substring = true).performScrollTo().assertIsDisplayed()

            status = HotkeyStatus(DEFAULT, null, HotkeyAnswer.DONE)
            waitForIdle()
            onNodeWithText("answered", substring = true).assertDoesNotExist()
        }
    }

    @Test
    fun `Linux shows how to bind the key in Sway instead`() {
        runComposeUiTest {
            show()
            onNodeWithText(BINDING).performScrollTo().assertIsDisplayed()
            field(HOTKEY).assertDoesNotExist()
        }
    }

    @Test
    fun `start at login is switched on and off, and shows what the system says`() {
        runComposeUiTest {
            val isOn = MutableStateFlow(false)
            show(StartAtLogin.Switch({ isOn.value }) { on -> Unit.ok().also { isOn.value = on } })
            for (expected in listOf(true, false, true)) {
                if (expected) loginSwitch().performScrollTo().assertIsOff() else loginSwitch().assertIsOn()
                loginSwitch().performClick()
                await { isOn.value == expected }
            }
            loginSwitch().assertIsOn()
            onNodeWithText(LOGIN_LINE).assertDoesNotExist()
        }
    }

    @Test
    fun `start at login stays as it is when it can't be changed, with the reason`() {
        runComposeUiTest {
            show(StartAtLogin.Switch({ false }) { AppFileUnusable("x.desktop", "the app didn't make x.desktop").err() })
            loginSwitch().performScrollTo().performClick()
            waitUntil { onAllNodesWithText("didn't make", substring = true).fetchSemanticsNodes().isNotEmpty() }
            // It isn't always about a file, nor about one of the app's.
            onNodeWithText("Start at login wasn't changed. The app didn't make x.desktop.").assertExists()
            loginSwitch().assertIsOff()
        }
    }

    @Test
    fun `start at login says when it can't be told, and can still be turned on`() {
        runComposeUiTest {
            val isOn = MutableStateFlow<Boolean?>(null)
            show(StartAtLogin.Switch({ isOn.value }) { on -> Unit.ok().also { isOn.value = on } })
            onNodeWithText("can't tell", substring = true).performScrollTo().assertIsDisplayed()
            loginSwitch().performClick()
            await { isOn.value == true }
            loginSwitch().assertIsOn()
            onNodeWithText("can't tell", substring = true).assertDoesNotExist()
        }
    }

    @Test
    fun `start at login is a line for the config under Sway`() {
        runComposeUiTest {
            show(StartAtLogin.InSwayConfig)
            onNodeWithText(LOGIN_LINE).performScrollTo().assertIsDisplayed()
            onNodeWithText("Start at login").assertIsDisplayed()
            onAllNodes(isToggleable()).assertCountEquals(0)
        }
    }

    @Test
    fun `there is nothing about start at login where the app can't do it`() {
        runComposeUiTest {
            show()
            onNodeWithText("Start at login").assertDoesNotExist()
        }
    }

    @Test
    fun `on a phone, the PIN is remembered until it is forgotten, unless the user wants a time`() {
        phone = PhoneRules(MutableStateFlow(true))
        runComposeUiTest {
            show()
            field("Forget the PIN after").assertDoesNotExist()
            onNodeWithText(ALLOW).assertDoesNotExist()
            pinSwitch().performScrollTo().assertIsOn().performClick()
            await { settings.pinUntilForgotten == false }
            pinSwitch().assertIsOff()
            field("Forget the PIN after").performScrollTo().assertIsDisplayed()
            onNodeWithText(ALLOW).assertDoesNotExist()

            pinSwitch().performScrollTo().performClick()
            await { settings.pinUntilForgotten == true }
            field("Forget the PIN after").assertDoesNotExist()
        }
    }

    @Test
    fun `on a phone, there is nothing about the popup`() {
        phone = PhoneRules(MutableStateFlow(true))
        runComposeUiTest {
            show()
            onNodeWithText("Trusted keys").assertExists()
            onNodeWithText("Popup").assertDoesNotExist()
            onNodeWithText("Sway", substring = true).assertDoesNotExist()
        }
    }

    @Test
    fun `on a phone without notifications, the settings say what that means for the PIN`() {
        var asked = 0
        val canShowPin = MutableStateFlow(false)
        phone = PhoneRules(canShowPin) { by ->
            assertEquals(HiddenBy.NOTIFICATIONS, by)
            asked++
        }
        runComposeUiTest {
            show()
            onNodeWithText(ALLOW).performScrollTo().assertIsDisplayed()
            field("Forget the PIN after").performScrollTo().assertIsDisplayed()
            onNodeWithText("Allow notifications").performScrollTo().performClick()
            assertEquals(1, asked)

            canShowPin.value = true
            waitForIdle()
            onNodeWithText(ALLOW).assertDoesNotExist()
            field("Forget the PIN after").assertDoesNotExist()
        }
    }

    @Test
    fun `on a phone with restricted battery use, the settings say that this is missing for the PIN`() {
        var asked: HiddenBy? = null
        phone = PhoneRules(MutableStateFlow(false), MutableStateFlow(HiddenBy.BATTERY)) { asked = it }
        runComposeUiTest {
            show()
            onNodeWithText(ALLOW).assertDoesNotExist()
            onNodeWithText(UNRESTRICT).performScrollTo().assertIsDisplayed()
            field("Forget the PIN after").performScrollTo().assertIsDisplayed()
            onNodeWithText("Open app settings").performScrollTo().performClick()
            assertEquals(HiddenBy.BATTERY, asked)
        }
    }

    @Test
    fun `only on a phone, the clipboard is cleared whatever is there`() {
        runComposeUiTest {
            show()
            onNodeWithText(CLEARS_ALL).assertDoesNotExist()
            onNode(isToggleable()).assertDoesNotExist()
        }
    }

    @Test
    fun `on a phone, the settings say that the clipboard is cleared whatever is there`() {
        phone = PhoneRules(MutableStateFlow(true))
        runComposeUiTest {
            show()
            onNodeWithText(CLEARS_ALL).performScrollTo().assertIsDisplayed()
        }
    }

    @Test
    fun `on a phone, the settings say whether it fills in other apps, and turn that on`() {
        var asked = 0
        val [isOn, hasNewChrome] = List(2) { MutableStateFlow(false) }
        phone = PhoneRules(MutableStateFlow(true), fill = FillRules(isOn, hasNewChrome) { asked++ })
        runComposeUiTest {
            show()
            onNodeWithText("Fill passwords in other apps").performScrollTo().assertIsDisplayed()
            onNodeWithText("This is off.").assertExists()
            onNodeWithText(CHROME).assertDoesNotExist()
            onNodeWithText("Turn on").performScrollTo().performClick()
            assertEquals(1, asked)

            isOn.value = true
            hasNewChrome.value = true
            waitForIdle()
            onNodeWithText("Turn on").assertDoesNotExist()
            onNodeWithText("This is on.", substring = true).performScrollTo().assertIsDisplayed()
            onNodeWithText(CHROME).performScrollTo().assertIsDisplayed()
        }
    }

    @Test
    fun `on a phone, each remembered choice can be forgotten`() {
        val rules = FillRules(MutableStateFlow(true), MutableStateFlow(false)) {}
        phone = PhoneRules(MutableStateFlow(true), fill = rules)
        val app = AppId("com.example.android", "a".repeat(64))
        val [mail, shop] = listOf("personal/mail", "personal/shop").map { EntryName.parse(it).throwIfError() }
        fixture.associations.remember(FillTarget.App(app), shop).throwIfError()
        fixture.associations.remember(FillTarget.Claimed(app, "example.com", isSecure = true), mail).throwIfError()
        runComposeUiTest {
            show()
            await { onAllNodesWithText("Forget").fetchSemanticsNodes().size == 2 }
            val inApp = "Forget personal/shop for com.example.android"
            onNodeWithContentDescription("Forget personal/mail for example.com in com.example.android").assertExists()
            onNodeWithContentDescription(inApp).performScrollTo().performClick()
            await { fixture.associations.of(FillTarget.App(app)).isEmpty() }
            waitForIdle()
            onNodeWithContentDescription(inApp).assertDoesNotExist()
            onAllNodesWithText("Forget").assertCountEquals(1)
        }
    }

    @Test
    fun `on a computer, there is nothing about filling`() {
        runComposeUiTest {
            show()
            onNodeWithText("Fill passwords in other apps").assertDoesNotExist()
        }
    }

    private fun ComposeUiTest.pinSwitch() = onNode(isToggleable() and hasText("Remember the PIN until you forget it"))

    private fun ComposeUiTest.loginSwitch() = onNode(isToggleable() and hasText("Start at login"))

    private companion object {
        const val ALLOW = "Allow notifications to have the PIN remembered until you swipe it away."
        const val UNRESTRICT =
            "Allow background usage of the battery to have the PIN remembered until you swipe it away."
        const val CLEARS_ALL = "In the background, that also clears what you have copied elsewhere since."
        const val CHROME =
            "In Chrome, also choose Settings › Autofill Services › Autofill using another service."
        const val LOGIN_LINE = "exec passkmp --background"
        const val HOTKEY = "Hotkey for the popup"
        const val BINDING = "bindsym \$mod+p exec passkmp --quick"
        val DEFAULT = checkNotNull(Hotkey.parse("ctrl+alt+p"))
        const val RANGE = "Enter a number from 5 to 600."
        val testKey = TestKeys.rsa()
    }
}
