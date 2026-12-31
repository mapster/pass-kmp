package no.rosbach.pass.ui.setup

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import no.rosbach.pass.app.Settings
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.copy.SystemClipboard
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.setup.RecipientKey
import no.rosbach.pass.app.setup.SetupStep
import no.rosbach.pass.core.crypto.Fingerprint
import no.rosbach.pass.core.errors.AuthenticationRejected
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason.NO_CARD
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.RecipientNotFound
import no.rosbach.pass.core.errors.UnknownHostKey
import no.rosbach.pass.core.errors.UnsupportedRemote
import no.rosbach.pass.core.ok
import no.rosbach.pass.ui.AppTheme
import no.rosbach.pass.ui.Phone
import no.rosbach.pass.ui.assertReachable
import no.rosbach.pass.ui.components.CountedStops
import no.rosbach.pass.ui.components.PinOverlay
import no.rosbach.pass.ui.runPhoneTest
import no.rosbach.pass.ui.semantics
import no.rosbach.pass.ui.typeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Each step by itself. For the real setup, see `AppScreenTest`. */
@OptIn(ExperimentalTestApi::class)
class SetupScreenTest {
    private val scope = CoroutineScope(Dispatchers.Default)
    private val calls = mutableListOf<String>()
    private val actions = object : SetupActions {
        override fun readCard() { calls += "readCard" }
        override fun clone(url: String) { calls += "clone $url" }
        override fun trustHost() { calls += "trustHost" }
        override fun rejectHost() { calls += "rejectHost" }
        override fun trustKeys() { calls += "trustKeys" }
        override fun startOver() { calls += "startOver" }
    }
    private var copied: String? = null
    private val clipboard = SecretClipboard(
        object : SystemClipboard {
            override fun put(text: CharArray, secret: Boolean) = Unit.ok().also { copied = text.concatToString() }
            override fun clearOwn() = Unit.ok()
        },
        MutableStateFlow(Settings()), scope,
    )
    private var step by mutableStateOf<SetupStep>(SetupStep.Card(busy = false, error = null))
    private var isRunning by mutableStateOf(false)

    @AfterTest
    fun stop() = scope.cancel()

    private fun ComposeUiTest.show(first: SetupStep) {
        step = first
        setContent {
            val phases = MutableStateFlow<QuickPhase>(QuickPhase.Searching)
            AppTheme {
                PinOverlay(phases, { phases.value }, CountedStops()) {
                    SetupStepView(step, actions, isRunning, null, clipboard, it)
                }
            }
        }
        waitForIdle()
    }

    private fun ComposeUiTest.click(text: String) = onNodeWithText(text).performClick()
    private fun ComposeUiTest.pressEnter() = onRoot().performKeyInput { pressKey(Key.Enter) }

    // Choosing the card.

    @Test
    fun `the card step reads the card`() {
        runComposeUiTest {
            show(SetupStep.Card(busy = false, error = null))
            onNodeWithText("Connect your YubiKey").assertIsDisplayed()
            click("Use this YubiKey")
            assertEquals(listOf("readCard"), calls)
        }
    }

    @Test
    fun `a missing card is an error until it is tried again`() {
        runComposeUiTest {
            val step1 = SetupStep.Card(busy = false, error = CardUnavailable(NO_CARD))
            show(step1)
            onNodeWithText("Insert or tap your YubiKey.").assertIsDisplayed()

            step = step1.copy(busy = true)
            waitForIdle()
            onNodeWithText("Insert or tap your YubiKey.").assertDoesNotExist()
            onNodeWithText("Use this YubiKey").assertIsNotEnabled()
            onNodeWithText("Working…").assertIsDisplayed()
        }
    }

    // The repository.

    private val remote = SetupStep.Remote("ssh-rsa AAAAexample openpgp:0123", busy = false, error = null)

    @Test
    fun `cancelling the wait for the card is no error`() {
        runComposeUiTest {
            show(SetupStep.Card(busy = false, error = PinEntryCancelled))
            onNodeWithText("Use this YubiKey").assertIsDisplayed()
            onNodeWithText("No PIN was entered.").assertDoesNotExist()
        }
    }

    @Test
    fun `the remote step clones the address, with the button or Enter`() {
        runComposeUiTest {
            show(remote)
            onNodeWithText("Get your passwords").assertIsDisplayed()
            for (typed in listOf("host:a", "")) {
                onNode(hasSetTextAction()).requestFocus()
                typeText(typed)
                if (typed.isEmpty()) pressEnter() else click("Clone")
            }
            assertEquals(listOf("clone host:a", "clone host:a"), calls)
            // What is typed next may be the PIN.
            typeText("739164")
            waitForIdle()
            assertTrue("739164" !in semantics())
        }
    }

    @Test
    fun `the public key can be copied, and is kept on the clipboard`() {
        runComposeUiTest {
            show(remote)
            onNodeWithText(remote.publicKey).assertIsDisplayed()
            val _ = clipboard.copy("secret".toCharArray(), secret = true)
            click("Copy")
            assertEquals(remote.publicKey, copied)
            assertNull(clipboard.clearsAt.value)
            onNodeWithText("Copied.").assertIsDisplayed()
        }
    }

    @Test
    fun `another YubiKey can be used`() {
        runComposeUiTest {
            show(remote)
            click("Use another YubiKey")
            assertEquals(listOf("readCard"), calls)
        }
    }

    @Test
    fun `while it clones nothing can be typed or pressed`() {
        runComposeUiTest {
            show(remote.copy(busy = true))
            onNodeWithText("Clone").assertIsNotEnabled()
            onNodeWithText("Use another YubiKey").assertIsNotEnabled()
            onNode(isFocused()).fetchSemanticsNode()
            pressEnter()
            assertEquals(emptyList(), calls)
        }
    }

    @Test
    fun `it says why the clone failed, but not that the PIN was cancelled`() {
        runComposeUiTest {
            show(remote.copy(error = AuthenticationRejected("example.com")))
            onNodeWithText("example.com doesn't accept the SSH key on this YubiKey.", substring = true)
                .assertIsDisplayed()
            step = remote.copy(error = PinEntryCancelled)
            waitForIdle()
            onNodeWithText("No PIN was entered.").assertDoesNotExist()
        }
    }

    @Test
    fun `after a bad address the user can go on typing it`() {
        runComposeUiTest {
            show(remote)
            onNode(hasSetTextAction()).requestFocus()
            typeText("x")
            // The second time, the step is the same as after the first.
            for (press in listOf({ pressEnter() }, { pressEnter() }, { click("Clone") }, { click("Clone") })) {
                val _ = press()
                step = remote.copy(error = UnsupportedRemote("This is not an SSH URL."))
                waitForIdle()
                onNode(hasSetTextAction()).assertIsFocused()
            }
            typeText("y")
            waitForIdle()
            val field = onNode(hasSetTextAction()).fetchSemanticsNode()
            assertEquals("xy", field.config[SemanticsProperties.EditableText].text)
            assertEquals(List(4) { "clone x" }, calls)
        }
    }

    // The host.

    private val hostKey = SetupStep.HostKey(UnknownHostKey("example.com", 2222, "AAAA", "SHA256:" + "aB3".repeat(14)))

    @Test
    fun `the host key step shows the fingerprint and both choices, and Enter chooses neither`() {
        runComposeUiTest {
            show(remote)
            onNodeWithText("Clone").requestFocus()
            step = hostKey
            waitForIdle()
            onNodeWithText("example.com (port 2222) isn't known yet.", substring = true).assertIsDisplayed()
            onNodeWithText(hostKey.key.fingerprint).assertIsDisplayed()
            pressEnter()
            for (choice in listOf("Trust", "Don't trust")) {
                onNodeWithText(choice).assertIsDisplayed().assertIsEnabled()
                onNodeWithText(choice).requestFocus()
                pressEnter()
            }
            assertEquals(emptyList(), calls)

            onRoot().performKeyInput { pressKey(Key.Spacebar) }
            click("Trust")
            assertEquals(listOf("rejectHost", "trustHost"), calls)
        }
    }

    // The keys.

    private val fingerprint = Fingerprint("0123456789ABCDEF0123456789ABCDEF01234567")
    private val keys = SetupStep.TrustKeys(
        listOf(
            RecipientKey("0x01", fingerprint, "pass-kmp test <test@example.invalid>", onThisCard = true),
            RecipientKey("other@exam\u202Eple.invalid", null, null, onThisCard = false),
        ),
        canStartOver = true, error = null,
    )

    @Test
    fun `the keys step shows user ID, fingerprint in groups of four, and which one is on the card`() {
        runComposeUiTest {
            show(keys)
            onNodeWithText("pass-kmp test <test@example.invalid>").assertIsDisplayed()
            onNodeWithText("0123 4567 89AB CDEF 0123 4567 89AB CDEF 0123 4567").assertIsDisplayed()
            onNodeWithText("On this YubiKey").assertIsDisplayed()
            onNodeWithText("other@exam\uFFFDple.invalid").assertIsDisplayed()
            onNodeWithText("The store doesn't have this key, so it won't be trusted.").assertIsDisplayed()

            click("Trust these keys")
            click("Start over")
            assertEquals(listOf("trustKeys", "startOver"), calls)
        }
    }

    @Test
    fun `without any key it can only be tried again`() {
        runComposeUiTest {
            val error = RecipientNotFound("other@example.invalid")
            show(SetupStep.TrustKeys(listOf(keys.keys[1]), canStartOver = false, error))
            onNodeWithText("The store has no key for other@example.invalid.", substring = true).assertIsDisplayed()
            onNodeWithText("Start over").assertDoesNotExist()
            onNodeWithText("Trust these keys").assertDoesNotExist()
            click("Try again")
            assertEquals(listOf("trustKeys"), calls)
        }
    }

    @Test
    fun `what goes on can't be started again`() {
        runComposeUiTest {
            show(keys)
            isRunning = true
            waitForIdle()
            onNodeWithText("Trust these keys").assertIsNotEnabled()
            onNodeWithText("Start over").assertIsNotEnabled()
        }
    }

    // On a phone.

    @Test
    fun `every button is within reach on a phone, also with large letters`() {
        val fingerprint = Fingerprint("0123456789ABCDEF0123456789ABCDEF01234567")
        val userId = "pass-kmp test <test@example.invalid>"
        val keys = listOf(
            RecipientKey("test@example.invalid", fingerprint, userId, onThisCard = true),
            RecipientKey("another@example.invalid", fingerprint = null, userId = null, onThisCard = false),
        )
        val steps = listOf(
            SetupStep.Card(busy = false, error = CardUnavailable(NO_CARD)) to listOf("Use this YubiKey"),
            remote to listOf("Copy the SSH key", "Clone"),
            hostKey to listOf("Trust", "Don't trust"),
            SetupStep.TrustKeys(keys, canStartOver = true, error = null) to listOf("Trust these keys"),
        )
        for ([shown, buttons] in steps) for (size in listOf(Phone.SMALL, Phone.LARGE)) for (scale in listOf(1f, 1.5f)) {
            val phone = Phone(size, scale)
            runPhoneTest(phone) {
                val phases = MutableStateFlow<QuickPhase>(QuickPhase.Searching)
                setContent {
                    phone.Screen {
                        PinOverlay(phases, { phases.value }, CountedStops()) {
                            SetupStepView(shown, actions, false, null, clipboard, it)
                        }
                    }
                }
                waitForIdle()
                val found = assertReachable()
                assertTrue(found.containsAll(buttons), "$found")
            }
        }
    }

    @Test
    fun `an address with a password in it isn't saved when Android ends the process`() {
        val phone = Phone()
        step = remote
        runPhoneTest(phone) {
            val phases = MutableStateFlow<QuickPhase>(QuickPhase.Searching)
            setContent {
                phone.Screen {
                    PinOverlay(phases, { phases.value }, CountedStops()) {
                        SetupStepView(step, actions, false, null, clipboard, it)
                    }
                }
            }
            onNode(hasSetTextAction()).performTextReplacement("https://me:secret@example.com/store.git")
            waitForIdle()
            assertTrue("secret" !in phone.saved().toString(), phone.saved().toString())

            onNode(hasSetTextAction()).performTextReplacement("git@example.com:store.git")
            waitForIdle()
            phone.restart(this) {}
            onNode(hasSetTextAction() and hasText("git@example.com:store.git")).assertExists()
        }
    }
}
