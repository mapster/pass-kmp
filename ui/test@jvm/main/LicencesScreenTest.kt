package no.rosbach.pass.ui.main

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isHeading
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import no.rosbach.pass.app.about.About
import no.rosbach.pass.app.about.Licences
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.ui.AppTheme
import no.rosbach.pass.ui.components.PinGuard
import no.rosbach.pass.ui.edit.EditFixture
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

@OptIn(ExperimentalTestApi::class)
@Timeout(60)
class LicencesScreenTest {
    @TempDir
    lateinit var directory: Path

    private fun ComposeUiTest.show(about: About) {
        val guard = PinGuard { QuickPhase.Searching }
        setContent { AppTheme { Box(Modifier.size(720.dp, 480.dp)) { LicencesScreen(about, guard) } } }
    }

    /** All texts, from the top down. */
    private fun ComposeUiTest.texts(): List<String> = onAllNodes(HAS_TEXT).fetchSemanticsNodes()
        .sortedWith(compareBy({ it.positionInRoot.y }, { it.positionInRoot.x }))
        .flatMap { node -> node.config[SemanticsProperties.Text].map { it.text } }

    @Test
    fun `it lists what the app contains, and then the texts`() {
        runComposeUiTest {
            show(EXAMPLE_ABOUT)
            waitForIdle()
            val [short, long] = EXAMPLE_LICENCES.texts
            val expected = listOf(
                "Licences", "This app contains the work of others:",
                "Example Parser", "Example License 1.0", "© 2001-2026 The Example Authors", "© 1999 Someone Else",
                "Only its reader is in the app.", "https://example.com/parser",
                "Example Widgets", "Long Example License", "© 2020 Example Inc.", "https://example.com/widgets",
            ) + short.name + short.paragraphs + long.name + long.paragraphs
            assertEquals(expected, texts())
            for (heading in listOf("Licences", short.name, long.name)) {
                onNode(isHeading() and hasText(heading)).performScrollTo().assertIsDisplayed()
            }
        }
    }

    @Test
    fun `with Java, it says where its licences are`() {
        val legal = Path.of("/opt/example/legal")
        val sentence = "The licences of Java are in $legal."
        runComposeUiTest {
            show(About({ EXAMPLE_LICENCES }, legal))
            onNodeWithText(sentence).performScrollTo().assertIsDisplayed()
        }
        runComposeUiTest {
            show(EXAMPLE_ABOUT)
            waitForIdle()
            onNodeWithText("The licences of Java", substring = true).assertDoesNotExist()
        }
    }

    @Test
    fun `it can be read to the end without a mouse`() {
        runComposeUiTest {
            show(EXAMPLE_ABOUT)
            waitForIdle()
            onNodeWithText("Licences").assertIsFocused()
            onNodeWithText(LAST_PARAGRAPH).assertIsNotDisplayed()
            var pages = 0
            while (runCatching { onNodeWithText(LAST_PARAGRAPH).assertIsDisplayed() }.isFailure) {
                assertTrue(pages++ < 50, "It doesn't get to the end")
                onRoot().performKeyInput { pressKey(Key.PageDown) }
                waitForIdle()
            }
        }
    }

    @Test
    fun `only the title shows until the list has been read`() {
        val read = CompletableDeferred<Licences>()
        runComposeUiTest {
            show(About(read::await))
            waitForIdle()
            assertEquals(listOf("Licences"), texts())
            val _ = read.complete(EXAMPLE_LICENCES)
            waitForIdle()
            onNodeWithText("Example Parser").assertIsDisplayed()
        }
    }

    @Test
    fun `it opens before all of the long list is laid out`() {
        runComposeUiTest {
            mainClock.autoAdvance = false
            show(EXAMPLE_ABOUT)
            waitUntil {
                mainClock.advanceTimeByFrame()
                "Example Parser" in texts()
            }
            assertTrue(LAST_PARAGRAPH !in texts())
            mainClock.autoAdvance = true
            waitForIdle()
            assertTrue(LAST_PARAGRAPH in texts())
        }
    }

    @Test
    fun `in the wide layout, the PIN is asked for over it, and going back leads to the entries`() {
        val fixture = EditFixture(directory)
        try {
            fixture.start("personal/mail" to "mail\n")
            runComposeUiTest {
                setContent {
                    AppTheme {
                        Box(Modifier.size(720.dp, 480.dp)) { MainScreen(fixture.main, about = EXAMPLE_ABOUT) {} }
                    }
                }
                onNodeWithText("Settings").performClick()
                onNodeWithText("Licences").performScrollTo().performClick()
                waitForIdle()
                onNodeWithText("Example Parser").assertIsDisplayed()

                // The PIN is asked for over it, and leaving that leaves nothing else.
                fixture.forgetPin()
                val _ = fixture.main.syncNow()
                val isAsked = { fixture.main.browser.state.value.phase is QuickPhase.Pin }
                waitUntil(timeoutMillis = 10_000) { isAsked() }
                waitForIdle()
                onNodeWithContentDescription("YubiKey PIN").assertIsFocused()
                onRoot().performKeyInput { pressKey(Key.Escape) }
                waitUntil(timeoutMillis = 10_000) { !isAsked() }
                waitForIdle()
                onNodeWithText("Example Parser").assertIsDisplayed()

                onRoot().performKeyInput { pressKey(Key.Escape) }
                waitForIdle()
                onNodeWithText("Example Parser").assertDoesNotExist()
                onNodeWithContentDescription("Copy the address").assertDoesNotExist()
                onNodeWithText("Choose an entry", substring = true).assertIsDisplayed()
            }
        } finally {
            fixture.close()
        }
    }

    private companion object {
        val HAS_TEXT = SemanticsMatcher.keyIsDefined(SemanticsProperties.Text)
    }
}
