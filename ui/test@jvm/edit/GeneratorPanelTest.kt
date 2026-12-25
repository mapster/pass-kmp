package no.rosbach.pass.ui.edit

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.v2.runComposeUiTest
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.core.generator.CharacterClass
import no.rosbach.pass.core.generator.GeneratorOptions
import no.rosbach.pass.ui.AppTheme
import no.rosbach.pass.ui.components.PinGuard
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class GeneratorPanelTest {
    private val generated = mutableListOf<GeneratorOptions>()
    private var phase: QuickPhase = QuickPhase.Searching

    private fun ComposeUiTest.show(saved: GeneratorOptions = GeneratorOptions(), isBusy: Boolean = false) = setContent {
        AppTheme { GeneratorPanel(saved, isBusy, PinGuard { phase }) { generated += it } }
    }

    private fun ComposeUiTest.type(label: String, text: String) =
        onNode(hasSetTextAction() and (hasContentDescription(label) or hasText(label))).performTextReplacement(text)

    private fun ComposeUiTest.assertRefused(why: String) {
        onNodeWithText(why).assertIsDisplayed()
        onNodeWithText("New password").assertIsNotEnabled()
    }

    @Test
    fun `it begins with what was used the last time`() {
        val saved = GeneratorOptions(30, mapOf(CharacterClass.LOWERCASE to 2, CharacterClass.SYMBOLS to 0), "#%")
        runComposeUiTest {
            show(saved)
            onNodeWithText("Lower case").assertIsOn()
            onNodeWithText("Upper case").assertIsOff()
            onNodeWithText("New password").performClick()
            assertEquals(listOf(saved), generated)
        }
    }

    @Test
    fun `each choice counts`() {
        runComposeUiTest {
            show()
            type("Length", "16")
            onNodeWithText("Upper case").performClick()
            type("Digits, at least", "3")
            type("Symbols to choose from", "+-")
            onNodeWithText("New password").performClick()
            val minimums =
                mapOf(CharacterClass.LOWERCASE to 1, CharacterClass.DIGITS to 3, CharacterClass.SYMBOLS to 1)
            assertEquals(listOf(GeneratorOptions(16, minimums, "+-")), generated)

            onNodeWithText("Symbols").performClick()
            onNodeWithText("Symbols to choose from").assertDoesNotExist()
        }
    }

    @Test
    fun `what can't be used says why`() {
        runComposeUiTest {
            show()
            type("Length", "3")
            assertRefused("The length must be from 4 to 128.")
            type("Length", "")
            assertRefused("The length must be from 4 to 128.")
            type("Length", "4")
            type("Digits, at least", "2")
            assertRefused("The minimums add up to more than the length.")
            type("Digits, at least", "")
            assertRefused("Enter a number for each minimum.")
            type("Digits, at least", "1")
            type("Symbols to choose from", "a")
            assertRefused("Only ASCII symbols can be used, and no letters, digits or spaces.")
            for (each in listOf("Lower case", "Upper case", "Digits", "Symbols")) onNodeWithText(each).performClick()
            assertRefused("Choose at least one kind of character.")
        }
    }

    @Test
    fun `it makes nothing while the draft is being saved`() {
        runComposeUiTest {
            show(isBusy = true)
            onNodeWithText("New password").assertIsNotEnabled()
        }
    }

    @Test
    fun `a PIN doesn't get into its fields`() {
        runComposeUiTest {
            show()
            phase = QuickPhase.Working(null)
            for (label in listOf("Length", "Digits, at least", "Symbols to choose from")) type(label, "7391")
            phase = QuickPhase.Searching
            onNodeWithText("New password").performClick()
            assertEquals(listOf(GeneratorOptions()), generated)
        }
    }
}
