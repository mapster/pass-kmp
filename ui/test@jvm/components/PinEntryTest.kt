package no.rosbach.pass.ui.components

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsNode
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.test.withKeyDown
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.app.card.PinPrompt
import no.rosbach.pass.app.card.PinPrompts
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinPurpose
import no.rosbach.pass.crypto.pin.PinRequest
import no.rosbach.pass.ui.AppTheme
import no.rosbach.pass.ui.typeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalTestApi::class)
class PinEntryTest {
    private val scope = CoroutineScope(Dispatchers.Default)
    private val prompts = PinPrompts()
    private lateinit var answer: Deferred<Pin?>
    private var shown by mutableStateOf<PinPrompt?>(null)

    @AfterTest
    fun stop() = scope.cancel()

    private fun ComposeUiTest.show(retriesLeft: Int? = null, purpose: PinPurpose = PinPurpose.DECRYPT) {
        ask(retriesLeft, purpose)
        setContent { AppTheme { shown?.let { PinEntry(it) } } }
        waitForIdle()
    }

    private fun ask(retriesLeft: Int? = null, purpose: PinPurpose = PinPurpose.DECRYPT) {
        answer = scope.async(start = CoroutineStart.UNDISPATCHED) {
            prompts.requestPin(PinRequest(purpose, retriesLeft))
        }
        shown = assertNotNull(prompts.pending.value)
    }

    private fun answered(): String? = runBlocking {
        withTimeout(5.seconds) { answer.await() }?.chars?.concatToString()
    }

    private fun ComposeUiTest.pressEnter() = onRoot().performKeyInput { pressKey(Key.Enter) }

    private fun ComposeUiTest.pinField() = onNode(PASSWORD_FIELD)

    /** Everything in the semantics tree, also what is cleared away or merged. */
    private fun ComposeUiTest.semantics(): String = buildString {
        fun add(node: SemanticsNode) {
            node.config.forEach { append(it.key.name).append('=').append(it.value).append('\n') }
            node.children.forEach(::add)
        }
        add(onRoot(useUnmergedTree = true).fetchSemanticsNode())
        add(onRoot().fetchSemanticsNode())
    }

    @Test
    fun `the PIN goes out as typed and the field is empty afterwards`() {
        runComposeUiTest {
            show()
            pinField().assertIsFocused()
            typeText("123")
            assertEquals("•••", shownDots())

            pressEnter()

            assertEquals("123", answered())
            assertEquals("", shownDots())
        }
    }

    private fun ComposeUiTest.shownDots() =
        pinField().fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    @Test
    fun `the field is empty when the prompt goes away, and for the next one`() {
        runComposeUiTest {
            show()
            typeText("12")
            assertNotNull(shown).cancel()
            assertNull(answered())
            ask()
            waitForIdle()

            assertEquals("", shownDots())
            pinField().assertIsFocused()
            typeText("3")
            pressEnter()
            assertEquals("3", answered())
        }
    }

    @Test
    fun `undo doesn't bring the PIN back`() {
        runComposeUiTest {
            show()
            typeText("12")
            pressEnter()
            onRoot().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.Z) } }
            waitForIdle()
            assertEquals("", shownDots())
        }
    }

    @Test
    fun `the PIN can't be read from the semantics tree`() {
        runComposeUiTest {
            show()
            pinField().performTextInput("739164")
            waitForIdle()

            val semantics = semantics()

            assertEquals("••••••", shownDots())
            assertTrue("Password" in semantics)
            assertFalse("739164" in semantics, semantics)
        }
    }

    @Test
    fun `letters are accepted`() {
        runComposeUiTest {
            show()
            pinField().performTextInput("a B-é1")
            pressEnter()
            assertEquals("a B-é1", answered())
        }
    }

    @Test
    fun `Enter does nothing while the field is empty`() {
        runComposeUiTest {
            show()
            pressEnter()
            waitForIdle()
            assertFalse(answer.isCompleted)

            typeText("1")
            pressEnter()
            assertEquals("1", answered())
        }
    }

    @Test
    fun `it shows the attempts left when fewer than 3`() {
        runComposeUiTest {
            show(retriesLeft = 3)
            onNodeWithText("left", substring = true).assertDoesNotExist()
            for ([retries, text] in listOf(
                2 to "2 attempts left.",
                1 to "1 attempt left before the PIN is blocked.",
            )) {
                ask(retriesLeft = retries)
                waitForIdle()
                onNodeWithText(text).assertExists()
            }
        }
    }

    @Test
    fun `it says when the PIN is for a sync`() {
        runComposeUiTest {
            show(purpose = PinPurpose.AUTHENTICATE)
            onNodeWithText("YubiKey PIN to sync").assertExists()
        }
    }

    private companion object {
        val PASSWORD_FIELD = SemanticsMatcher.keyIsDefined(SemanticsProperties.Password)
    }
}
