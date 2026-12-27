package no.rosbach.pass.ui.components

import androidx.compose.foundation.text.input.TextFieldState
import androidx.compose.material3.OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.hapticfeedback.HapticFeedbackType.Companion.Confirm
import androidx.compose.ui.hapticfeedback.HapticFeedbackType.Companion.ContextClick
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlinx.coroutines.flow.MutableStateFlow
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason.REMOVED
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.ui.AppTheme
import no.rosbach.pass.ui.Phone
import no.rosbach.pass.ui.assertReachable
import no.rosbach.pass.ui.runPhoneTest
import org.junit.jupiter.api.Timeout
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Instant

/** What the user is told to do with the key at a phone, and feels. */
@OptIn(ExperimentalTestApi::class)
@Timeout(60)
class TapOverlayTest {
    private val phases = MutableStateFlow<QuickPhase>(QuickPhase.Searching)
    private val cardSince = MutableStateFlow<Instant?>(null)
    private val shop = EntryName.parse("personal/shop").throwIfError()
    private val phone = Phone()
    private val asked = CountedStops()

    private fun test(phone: Phone = this.phone, block: suspend ComposeUiTest.() -> Unit) = runPhoneTest(phone) {
        setContent { phone.Screen { Overlay() } }
        waitForIdle()
        block()
    }

    @Composable
    private fun Overlay() = PinOverlay(phases, { phases.value }, asked, cardSince = cardSince) {
        OutlinedTextField(remember { TextFieldState("What is under it") })
    }

    /** Longer than the time within which a lost card is asked for again. */
    private fun ComposeUiTest.settle() {
        waitForIdle()
        mainClock.advanceTimeBy(500)
        waitForIdle()
    }

    @Test
    fun `it asks for the key, and nothing under it can be used`() = test {
        onNode(hasSetTextAction()).assertExists()
        phases.value = QuickPhase.Tap(shop, lastProblem = null)
        settle()
        onNodeWithText(HOLD).assertIsDisplayed()
        onNodeWithText("personal/shop").assertIsDisplayed()
        onNode(hasSetTextAction()).assertDoesNotExist()
        assertEquals(emptyList(), phone.vibrations)
        assertEquals(listOf("Cancel"), assertReachable())
        onNodeWithText("Cancel").performClick()
        assertEquals(1, asked.stops)
    }

    @Test
    fun `when the key is found, the phone vibrates and says to keep it there, and again when it may go`() = test {
        phases.value = QuickPhase.Tap(shop, lastProblem = null)
        settle()
        cardSince.value = Clock.System.now()
        phases.value = QuickPhase.Working(cardSince.value)
        settle()
        onNodeWithText(HOLD).assertDoesNotExist()
        onNodeWithText(KEEP).assertIsDisplayed()
        onNodeWithText("personal/shop").assertIsDisplayed()
        assertEquals(listOf(ContextClick), phone.vibrations)

        cardSince.value = null
        phases.value = QuickPhase.Searching
        settle()
        onNodeWithText(KEEP).assertDoesNotExist()
        assertEquals(listOf(ContextClick, Confirm), phone.vibrations)
    }

    @Test
    fun `while it can't be stopped, there is no Cancel, and back does nothing`() = test {
        asked.isStoppable = false
        phases.value = QuickPhase.Tap(shop, lastProblem = null)
        settle()
        // Waiting always can be.
        phone.back()
        assertEquals(1, asked.stops)
        cardSince.value = Clock.System.now()
        phases.value = QuickPhase.Working(cardSince.value)
        settle()
        assertEquals(emptyList(), assertReachable())
        assertTrue(phone.canGoBack)
        phone.back()
        assertEquals(1, asked.stops)

        asked.isStoppable = true
        waitForIdle()
        assertEquals(listOf("Cancel"), assertReachable())
        phone.back()
        onNodeWithText("Cancel").performClick()
        assertEquals(3, asked.stops)
    }

    @Test
    fun `when the key goes too soon, it is asked for again, without telling that it may go`() = test {
        phases.value = QuickPhase.Tap(shop, lastProblem = null)
        settle()
        cardSince.value = Clock.System.now()
        phases.value = QuickPhase.Working(cardSince.value)
        settle()
        cardSince.value = null
        waitForIdle()
        phases.value = QuickPhase.Tap(shop, CardUnavailable(REMOVED))
        settle()
        onNodeWithText(AGAIN).assertIsDisplayed()
        assertEquals(listOf(ContextClick), phone.vibrations)
    }

    @Test
    fun `the key stays while anything else in the app uses it`() = test {
        phases.value = QuickPhase.Tap(entry = null, lastProblem = null)
        settle()
        cardSince.value = Clock.System.now()
        // The screen knows nothing of what a sync does.
        phases.value = QuickPhase.Searching
        settle()
        onNodeWithText(KEEP).assertIsDisplayed()
        cardSince.value = null
        settle()
        onNodeWithText(KEEP).assertDoesNotExist()
        assertEquals(listOf(ContextClick, Confirm), phone.vibrations)
    }

    @Test
    fun `nothing covers the screen while a key is used that nobody was asked for`() = test {
        cardSince.value = Clock.System.now()
        settle()
        onNodeWithText(KEEP).assertDoesNotExist()
        onNode(hasSetTextAction()).assertExists()
    }

    @Test
    fun `a computer shows none of this`() = runComposeUiTest {
        setContent { AppTheme { Overlay() } }
        phases.value = QuickPhase.Tap(shop, lastProblem = null)
        settle()
        onNodeWithText(HOLD).assertDoesNotExist()
        onNode(hasSetTextAction()).assertExists()
    }

    private companion object {
        const val HOLD = "Hold your YubiKey to the back of the phone, or plug it in."
        const val KEEP = "Reading the YubiKey. Keep it there."
        const val AGAIN = "The YubiKey was gone too soon. Hold it a little longer."
    }
}
