package no.rosbach.pass.ui.components

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.v2.runComposeUiTest
import no.rosbach.pass.ui.AppTheme
import kotlin.test.Test
import kotlin.test.assertEquals

@OptIn(ExperimentalTestApi::class)
class NfcOffNoticeTest {
    @Test
    fun `it says what to do, and opens the settings`() = runComposeUiTest {
        var opened = 0
        setContent { AppTheme { NfcOffNotice { opened++ } } }
        onNodeWithText("NFC is off. Turn it on, or plug the YubiKey in.").assertIsDisplayed()
        onNodeWithText("NFC settings").performClick()
        runOnIdle { assertEquals(1, opened) }
    }
}
