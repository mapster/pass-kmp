package no.rosbach.pass.ui.components

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Button
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotFocused
import androidx.compose.ui.test.click
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.withKeyDown
import androidx.compose.ui.unit.DpSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import no.rosbach.pass.app.card.PinPrompts
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.crypto.pin.PinPurpose
import no.rosbach.pass.crypto.pin.PinRequest
import no.rosbach.pass.ui.Phone
import no.rosbach.pass.ui.assertReachable
import no.rosbach.pass.ui.runPhoneTest
import no.rosbach.pass.ui.semantics
import no.rosbach.pass.ui.typeText
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** The PIN on the screen of a phone. */
@OptIn(ExperimentalTestApi::class)
@Timeout(60)
class PinPadTest {
    private val answers = CopyOnWriteArrayList<String>()
    private val phases = MutableStateFlow<QuickPhase>(QuickPhase.Searching)
    private var isKeyboardChosen by mutableStateOf(false)
    private val asked = CountedStops()
    private var underneath = 0

    /** The keys that went down and that nothing on the screen has taken. */
    private val seen = mutableListOf<Key>()

    private val prompts = PinPrompts()
    private val scope = CoroutineScope(Dispatchers.Default)

    @AfterTest
    fun stop() = scope.cancel()

    /** As the card does, for the first time or after an [error]. */
    private fun ask(left: Int? = 3, error: WrongPin? = null) = runBlocking {
        prompts.pending.value?.cancel()
        prompts.pending.first { it == null }
        scope.launch {
            prompts.requestPin(PinRequest(PinPurpose.DECRYPT, left))?.use { answers += it.chars.concatToString() }
        }
        phases.value = QuickPhase.Pin(prompts.pending.filterNotNull().first(), error = error)
    }

    private fun ComposeUiTest.assertAnswers(vararg expected: String) {
        waitUntil(timeoutMillis = 10_000) { answers.size >= expected.size }
        assertEquals(expected.toList(), answers.toList())
    }

    private fun test(phone: Phone = Phone(), block: suspend ComposeUiTest.() -> Unit) = runPhoneTest(phone) {
        setContent {
            fun onLeft(event: KeyEvent): Boolean {
                if (event.type == KeyEventType.KeyDown) seen += event.key
                return false
            }
            Box(Modifier.onKeyEvent(::onLeft)) {
                phone.Screen {
                    PinOverlay(
                        phases, { phases.value }, asked, subject = "To test",
                        keyboard = PinKeyboard(isKeyboardChosen) { isKeyboardChosen = it },
                    ) {
                        Button({ underneath++ }, Modifier.fillMaxSize()) { PlainText("What is under it") }
                    }
                }
            }
        }
        waitForIdle()
        block()
    }

    private fun ComposeUiTest.tap(vararg keys: String) {
        waitForIdle()
        for (key in keys) onNodeWithText(key).performScrollTo().performClick()
        waitForIdle()
    }

    private fun ComposeUiTest.assertTyped(text: String) =
        onNodeWithContentDescription(text, useUnmergedTree = true).assertExists()

    @Test
    fun `the pad has the same places in a language that is written from right to left`() {
        val phone = Phone()
        test(phone) {
            ask()
            waitForIdle()
            fun places() = (('0'..'9').map { "$it" } + listOf("Delete", "OK"))
                .associateWith { onNodeWithText(it).fetchSemanticsNode().boundsInRoot }
            val before = places()
            phone.direction = LayoutDirection.Rtl
            waitForIdle()
            assertEquals(before, places())
            assertTrue(before.getValue("1").left < before.getValue("3").left)
        }
    }

    @Test
    fun `a finger that moves a little still types, and does nothing under the pad`() = test {
        ask()
        waitForIdle()
        for (key in listOf("7", "3")) onNodeWithText(key).performTouchInput {
            down(center)
            moveBy(Offset(2f, 3f))
            advanceEventTime(50)
            moveBy(Offset(-1f, 1f))
            up()
        }
        waitForIdle()
        assertTyped("2 digits typed")
        onRoot().performTouchInput { for (x in 0..4) for (y in 0..8) click(Offset(right * x / 4, bottom * y / 8)) }
        waitForIdle()
        assertEquals(0, underneath)
    }

    @Test
    fun `the digits are in the order of a phone, and OK sends them`() = test {
        ask()
        waitForIdle()
        val order = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "Delete", "0", "OK")
        val places = order.map { onNodeWithText(it).fetchSemanticsNode().positionInRoot }
        assertEquals(places.sortedWith(compareBy({ it.y }, { it.x })), places)
        assertEquals(4, places.map { it.y }.distinct().size)
        assertEquals(3, places.map { it.x }.distinct().size)

        tap("7", "3", "9", "1", "6", "0", "OK")
        assertAnswers("739160")
        assertTyped("No digits typed")
    }

    @Test
    fun `it shows how many digits there are, and none of them`() = test {
        ask()
        waitForIdle()
        assertTyped("No digits typed")
        tap("7")
        assertTyped("1 digit typed")
        tap("3", "9")
        assertTyped("3 digits typed")
        fun known() = semantics().replace(Regex("(@|Lambda)[^,)\\n]*"), "")
        val first = known()
        assertTrue("739" !in first && DOT !in first, first)
        // Everything is the same for other digits, so it doesn't tell which they are.
        tap("Delete", "Delete", "Delete", "2", "5", "8")
        assertEquals(first, known())
    }

    @Test
    fun `Delete takes the last one away, and without any there is nothing to delete or send`() = test {
        ask()
        waitForIdle()
        for (key in listOf("Delete", "OK")) onNodeWithText(key).assertIsNotEnabled()
        tap("7", "3")
        for (key in listOf("Delete", "OK")) onNodeWithText(key).assertIsEnabled()
        tap("Delete", "9", "OK")
        assertAnswers("79")

        tap("1", "Delete")
        assertTyped("No digits typed")
        onNodeWithText("OK").assertIsNotEnabled()
    }

    @Test
    fun `a wrong PIN keeps the pad, empty, with the error and the attempts that are left`() = test {
        ask()
        tap("1", "2")
        ask(left = 2, WrongPin(2))
        waitForIdle()
        onNodeWithText("Wrong PIN", substring = true).assertIsDisplayed()
        onNodeWithText("2 attempts left", substring = true).assertIsDisplayed()
        assertTyped("No digits typed")
        tap("3")
        assertTyped("1 digit typed")
        tap("OK")
        assertTyped("No digits typed")
        assertAnswers("3")
    }

    @Test
    fun `a PIN with letters is typed with the keyboard, and that is remembered`() = test {
        ask()
        tap("1", "2", "Use the keyboard")
        assertTrue(isKeyboardChosen)
        onNodeWithText("OK").assertDoesNotExist()
        onNode(hasSetTextAction() and hasContentDescription("YubiKey PIN")).assertIsDisplayed()
        // What was on the pad isn't sent with it.
        typeText("ab34\n")
        waitForIdle()
        assertAnswers("ab34")

        phases.value = QuickPhase.Searching
        waitForIdle()
        ask()
        waitForIdle()
        onNode(hasSetTextAction()).assertIsDisplayed()
        typeText("cd")
        tap("Use the PIN pad")
        assertTrue(!isKeyboardChosen)
        assertTyped("No digits typed")
        onNode(hasSetTextAction()).assertDoesNotExist()
    }

    @Test
    fun `a real keyboard types on the pad too`() = test {
        ask()
        waitForIdle()
        onRoot().performKeyInput {
            for (key in listOf(Key.Seven, Key.Three, Key.One, Key.Backspace, Key.A, Key.Nine, Key.Enter)) pressKey(key)
        }
        waitForIdle()
        assertAnswers("739")
    }

    /** Whether the pad leaves [key] to the system. */
    private fun ComposeUiTest.isLeft(key: Key): Boolean {
        seen.clear()
        onRoot().performKeyInput { pressKey(key) }
        waitForIdle()
        return key in seen
    }

    @Test
    fun `keys of the system go past the pad, and those that type something don't`() = test {
        ask()
        waitForIdle()
        for (key in listOf(Key.Back, Key.VolumeUp, Key.VolumeDown, Key.VolumeMute, Key.Power, Key.HeadsetHook)) {
            assertTrue(isLeft(key), "$key")
        }
        for (key in listOf(Key.Seven, Key.Backspace, Key.Tab, Key.DirectionDown)) assertTrue(!isLeft(key), "$key")
        // They typed nothing either.
        assertTyped("No digits typed")
        assertEquals(0, underneath)
    }

    @Test
    fun `Tab reaches every button below the pad, in both directions, and Enter presses them`() = test {
        ask()
        waitForIdle()
        fun press(key: Key, isShift: Boolean = false) {
            onRoot().performKeyInput { if (isShift) withKeyDown(Key.ShiftLeft) { pressKey(key) } else pressKey(key) }
            waitForIdle()
        }
        press(Key.Tab)
        onNodeWithText("Use the keyboard").assertIsFocused()
        press(Key.Tab)
        onNodeWithText("Cancel").assertIsFocused()
        press(Key.Tab)
        onNodeWithText("Cancel").assertIsNotFocused()
        press(Key.Seven)
        assertTyped("1 digit typed")
        press(Key.Tab, isShift = true)
        onNodeWithText("Cancel").assertIsFocused()
        press(Key.Tab, isShift = true)
        press(Key.Enter)
        assertTrue(isKeyboardChosen)
        onNode(hasSetTextAction()).assertIsFocused()
        press(Key.Tab)
        onNodeWithText("Use the PIN pad").assertIsFocused()
        press(Key.Tab)
        press(Key.Enter)
        assertEquals(1, asked.stops)
        assertEquals(emptyList(), answers.toList())
        assertEquals(0, underneath)
    }

    @Test
    fun `everything is within reach on small and turned screens, with large letters`() {
        for (size in listOf(Phone.SMALL, Phone.LARGE, Phone.TURNED, Phone.SMALL_TURNED)) {
            for (scale in listOf(1f, 1.5f)) {
                phases.value = QuickPhase.Searching
                test(Phone(size, scale)) {
                    ask(left = 1, WrongPin(1))
                    waitForIdle()
                    val found = assertReachable()
                    assertEquals(14, found.size, "$found")
                }
            }
        }
    }

    @Test
    fun `what is saved for later has nothing of the PIN`() {
        val phone = Phone()
        test(phone) {
            ask()
            tap("7", "3", "9", "1")
            fun saved() = phone.saved().values.joinToString()
            for (part in listOf("7391", "7, 3", "[C")) assertTrue(part !in saved(), saved())
            tap("Use the keyboard")
            typeText("s3cr")
            waitForIdle()
            assertTrue("s3cr" !in saved(), saved())
        }
    }

    @Test
    fun `digits that were typed are wiped when they are taken, deleted or cleared`() {
        val typed = TypedDigits()
        val array = TypedDigits::class.java.getDeclaredField("digits").apply { isAccessible = true }
            .get(typed) as CharArray
        for (digit in "739") typed.type(digit)
        typed.delete()
        assertEquals("73", array.concatToString(0, 2))
        assertEquals('\u0000', array[2])
        typed.take().use { assertContentEquals("73".toCharArray(), it.chars) }
        assertTrue(array.all { it == '\u0000' })
        typed.type('4')
        typed.clear()
        assertTrue(array.all { it == '\u0000' })
        assertEquals(0, typed.count)
        repeat(200) { typed.type('1') }
        assertEquals(127, typed.count)
    }
}
