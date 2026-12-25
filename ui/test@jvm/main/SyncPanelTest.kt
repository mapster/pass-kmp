package no.rosbach.pass.ui.main

import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason.NO_CARD
import no.rosbach.pass.core.errors.FilesChangedOutside
import no.rosbach.pass.core.errors.HostKeyChanged
import no.rosbach.pass.core.errors.NoMatchingKey
import no.rosbach.pass.core.errors.NotAClone
import no.rosbach.pass.core.errors.OpenError
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.RemoteUnreachable
import no.rosbach.pass.core.errors.SyncError
import no.rosbach.pass.core.errors.UnknownHostKey
import no.rosbach.pass.core.errors.UseCardError
import no.rosbach.pass.core.sync.ConflictVersion
import no.rosbach.pass.core.sync.ConflictedFile
import no.rosbach.pass.core.sync.SyncState
import no.rosbach.pass.ui.AppTheme
import no.rosbach.pass.ui.semantics
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes

@OptIn(ExperimentalTestApi::class)
class SyncPanelTest {
    private val calls = mutableListOf<String>()
    private val actions = object : SyncActions {
        override fun syncNow() { calls += "syncNow" }
        override fun trustHost(key: UnknownHostKey) { calls += "trustHost ${key.host}" }
        override fun useConnectedCard() { calls += "useConnectedCard" }
        override fun choose() { calls += "choose" }
        override fun askToPutBack() { calls += "askToPutBack" }
    }
    private val now = Clock.System.now()
    private val synced = SyncState(running = false, unpushed = 0, now - 3.minutes, lastError = null, emptyList())

    private fun ComposeUiTest.show(
        sync: SyncState? = synced,
        problem: OpenError? = null,
        error: UseCardError? = null,
        isSyncing: Boolean = false,
    ) = setContent { AppTheme { SyncPanel(sync, problem, error, isSyncing, null, actions) } }

    private fun ComposeUiTest.showFailed(error: SyncError) = show(synced.copy(lastError = error))

    @Test
    fun `it says when it was synced and what isn't pushed, and syncs now`() {
        runComposeUiTest {
            show(synced.copy(unpushed = 2))
            onNodeWithText("Synced 3 min ago").assertIsDisplayed()
            onNodeWithText("2 commits not pushed yet").assertIsDisplayed()
            onNodeWithText("Sync now").performClick()
            assertEquals(listOf("syncNow"), calls)
        }
    }

    @Test
    fun `during a sync there is no other, and no old error`() {
        runComposeUiTest {
            show(synced.copy(lastError = RemoteUnreachable("example.com")), isSyncing = true)
            onNodeWithText("Syncing…").assertIsDisplayed()
            onNodeWithText("Sync now").assertIsNotEnabled()
            onNodeWithText("example.com", substring = true).assertDoesNotExist()
        }
    }

    @Test
    fun `an unknown host can be trusted, but not with Enter`() {
        runComposeUiTest {
            val key = UnknownHostKey("example.com", 22, "AAAA", "SHA256:" + "aB3".repeat(14))
            showFailed(key)
            onNodeWithText(key.fingerprint).assertIsDisplayed()
            onNodeWithText("Trust").requestFocus()
            onRoot().performKeyInput { pressKey(Key.Enter) }
            assertEquals(emptyList(), calls)
            onNodeWithText("Trust").performClick()
            assertEquals(listOf("trustHost example.com"), calls)
        }
    }

    @Test
    fun `another YubiKey can be used, also after that failed once`() {
        runComposeUiTest {
            show(synced.copy(lastError = NoMatchingKey(listOf("01"), "02")), error = CardUnavailable(NO_CARD))
            onNodeWithText("This YubiKey has the key 02. Use one with 01.").assertIsDisplayed()
            onNodeWithText("Insert or tap your YubiKey.").assertIsDisplayed()
            onNodeWithText("Use this YubiKey").performScrollTo().performClick()
            assertEquals(listOf("useConnectedCard"), calls)
        }
    }

    @Test
    fun `a changed host key has a message and nothing to press`() {
        runComposeUiTest {
            showFailed(HostKeyChanged("example.com", 22, "SHA256:x"))
            onNodeWithText("Someone may be intercepting the connection.", substring = true).assertIsDisplayed()
            onNodeWithText("Trust").assertDoesNotExist()
            onNodeWithText("Use this YubiKey").assertDoesNotExist()
        }
    }

    @Test
    fun `cancelling the PIN is no error`() {
        runComposeUiTest {
            showFailed(PinEntryCancelled)
            onNodeWithText("Synced 3 min ago").assertIsDisplayed()
            assertTrue("PIN" !in semantics())
        }
    }

    @Test
    fun `with conflicts, the user can choose which to keep`() {
        runComposeUiTest {
            val version = ConflictVersion("1", now)
            show(synced.copy(conflicts = listOf("a/b.gpg", "c.gpg").map { ConflictedFile(it, version, version) }))
            onNodeWithText("Sync stopped: 2 conflicts").assertIsDisplayed()
            onNodeWithText("The same entries were changed on two devices.").assertIsDisplayed()
            onNodeWithText("Choose which to keep").performClick()
            assertEquals(listOf("choose"), calls)
        }
    }

    @Test
    fun `files that were changed outside the app can be put back`() {
        runComposeUiTest {
            showFailed(FilesChangedOutside("/example/store", listOf("personal/example.com.gpg")))
            onNodeWithText("so nothing was synced: personal/example.com.gpg.", substring = true).assertIsDisplayed()
            onNodeWithText("Put the files back").performClick()
            assertEquals(listOf("askToPutBack"), calls)
        }
    }

    @Test
    fun `without a clone it says why, and that passwords can still be read`() {
        runComposeUiTest {
            show(sync = null, problem = NotAClone("there is no .git"))
            onNodeWithText("The store can't be synced. There is no .git.").assertIsDisplayed()
            onNodeWithText("Passwords can still be read, but entries can't be changed.").assertIsDisplayed()
            onNodeWithText("Sync now").assertDoesNotExist()
        }
    }
}
