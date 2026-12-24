package no.rosbach.pass.ui

import androidx.compose.material3.Text
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.v2.runComposeUiTest
import kotlin.test.Test

@OptIn(ExperimentalTestApi::class)
class AppThemeTest {
    @Test
    fun `the theme shows its content`() {
        runComposeUiTest {
            setContent { AppTheme { Text("hello") } }
            onNodeWithText("hello").assertIsDisplayed()
        }
    }
}
