package no.rosbach.pass.ui.main

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performKeyInput
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.pressKey
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import no.rosbach.pass.app.text.message
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.errors.KeyChanged
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.ui.AppTheme
import no.rosbach.pass.ui.quick.PopupFixture
import org.bouncycastle.openpgp.PGPPublicKeyRing
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.moveTo
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

/** With a real store that has no key for one of its recipients, or one that isn't trusted. */
@OptIn(ExperimentalTestApi::class)
@Timeout(60)
class KeyQuestionTest {
    @TempDir
    lateinit var directory: Path

    private lateinit var fixture: PopupFixture
    private val trusted get() = fixture.settings.current.value.trustedKeys
    private var chosen: Path? = null

    @AfterTest
    fun stop() = fixture.close()

    /** The store is for [recipients], and has the keys in [files]. */
    private fun ComposeUiTest.show(
        vararg files: Pair<String, ByteArray>,
        recipients: List<String> = listOf(SPEC),
        chooseFile: (suspend () -> Path?)? = { chosen },
        discardFile: (suspend (Path) -> Unit)? = null,
    ) {
        fixture = PopupFixture(directory.resolve("app"))
        fixture.start(listOf("personal/mail"))
        fixture.paths.store.resolve(".gpg-id").writeText(recipients.joinToString("\n", postfix = "\n"))
        for ([name, content] in files) addKey(name, content)
        refresh()
        setContent {
            AppTheme {
                Box(Modifier.size(720.dp, 480.dp)) {
                    MainScreen(fixture.main, chooseFile = chooseFile, discardFile = discardFile) {}
                }
            }
        }
        waitForIdle()
    }

    private fun addKey(name: String, content: ByteArray) =
        fixture.paths.store.resolve(".gpg-identities").createDirectories().resolve(name).writeBytes(content)

    private fun refresh() = runBlocking { fixture.store.refresh() }.throwIfError()

    private fun file(content: ByteArray): Path = directory.resolve("chosen.asc").also { it.writeBytes(content) }

    private fun ComposeUiTest.await(condition: () -> Boolean) {
        waitUntil(timeoutMillis = 10_000) { condition() }
        waitForIdle()
    }

    private fun ComposeUiTest.isShown(text: String) =
        onAllNodesWithText(text, substring = true).fetchSemanticsNodes().isNotEmpty()

    private fun ComposeUiTest.click(text: String) = onNodeWithText(text).performScrollTo().performClick()
    private fun ComposeUiTest.press(key: Key) = onRoot().performKeyInput { pressKey(key) }

    private fun ComposeUiTest.assertQuestion(fingerprint: String = alice.recipient) {
        for (text in listOf(UID, fingerprint.chunked(4).joinToString(" "), READABLE)) {
            onNodeWithText(text).performScrollTo().assertIsDisplayed()
        }
    }

    @Test
    fun `a missing key can be imported, and is trusted only after the question`() {
        runComposeUiTest {
            show()
            chosen = file(alice.publicArmored())
            click("Import key…")
            await { isShown(READABLE) }
            assertQuestion()
            assertEquals(emptySet(), trusted)

            click("Trust this key")
            await { fixture.store.keyWarnings.value.isEmpty() && !isShown(READABLE) }
            assertEquals(setOf(alice.recipient), trusted)
            onNodeWithText("Import key…").assertDoesNotExist()
        }
    }

    @Test
    fun `a key that the store has can be trusted, or not`() {
        runComposeUiTest {
            show("a.asc" to alice.publicArmored())
            onNodeWithText("Import key…").assertDoesNotExist()
            click("Trust…")
            assertQuestion()
            click("Cancel")
            assertFalse(isShown(READABLE))
            click("Trust…")
            press(Key.Escape)
            waitForIdle()
            assertFalse(isShown(READABLE))
            assertEquals(emptySet(), trusted)

            click("Trust…")
            click("Trust this key")
            await { trusted == setOf(alice.recipient) && !isShown(READABLE) }
        }
    }

    @Test
    fun `Enter chooses nothing, not even on a button`() {
        runComposeUiTest {
            show("a.asc" to alice.publicArmored())
            click("Trust…")
            press(Key.Enter)
            press(Key.NumPadEnter)
            for (button in listOf("Trust this key", "Cancel")) {
                onNodeWithText(button).performScrollTo().requestFocus()
                press(Key.Enter)
                waitForIdle()
                assertQuestion()
            }
            assertEquals(emptySet(), trusted)
        }
    }

    @Test
    fun `everyone that the key is for is named`() {
        runComposeUiTest {
            show("a.asc" to alice.publicArmored(), recipients = listOf(SPEC, alice.recipient))
            onAllNodesWithText("Trust…")[0].performScrollTo().performClick()
            onNode(hasText(SPEC, substring = true) and hasText(alice.recipient, substring = true)).assertExists()
        }
    }

    @Test
    fun `a key that changed since the question isn't trusted, and that is said`() {
        runComposeUiTest {
            show("a.asc" to alice.publicArmored())
            click("Trust…")
            addKey("a.asc", otherAlice.publicArmored())
            refresh()
            waitForIdle()
            assertQuestion()
            click("Trust this key")
            await { isShown(KeyChanged.message()) }
            assertEquals(emptySet(), trusted)
            onNodeWithText("Trust this key").assertDoesNotExist()

            click("Cancel")
            click("Trust…")
            assertQuestion(otherAlice.recipient)
        }
    }

    @Test
    fun `a file that can't be used says why until that is read, and nothing is kept`() {
        runComposeUiTest {
            show()
            chosen = file(alice.secretArmored())
            click("Import key…")
            await { isShown("It has a secret key") }
            assertFalse(isShown(READABLE))
            onNodeWithText("Dismiss").performClick()
            assertFalse(isShown("It has a secret key"))

            chosen = null
            click("Import key…")
            waitForIdle()
            assertFalse(isShown("No key was imported"))
            onNodeWithText("Import key…").assertIsDisplayed()
        }
    }

    @Test
    fun `a wrong key that was imported can be followed by another`() {
        runComposeUiTest {
            show()
            chosen = file(otherAlice.publicArmored())
            click("Import key…")
            await { isShown(READABLE) }
            click("Cancel")
            onNodeWithText("Trust…").assertExists()
            // The next is newer, also where the clock of the files is slow.
            fixture.paths.keys.listDirectoryEntries().single().toFile().setLastModified(1_000_000_000_000)
            chosen = file(alice.publicArmored())
            click("Import another key…")
            await { isShown(READABLE) }
            assertQuestion()
        }
    }

    private fun hideStore() {
        val _ = fixture.paths.store.moveTo(directory.resolve("aside"))
    }

    @Test
    fun `an import that can't read the store afterwards says that it was done, until that is read`() {
        runComposeUiTest {
            show()
            chosen = file(alice.publicArmored())
            hideStore()
            click("Import key…")
            await { isShown("The key was imported, but") }
            assertFalse(isShown("No key was imported"))
            assertFalse(isShown(READABLE))
            assertEquals(1, fixture.paths.keys.listDirectoryEntries().size)
            onNodeWithText("Dismiss").performClick()
            assertFalse(isShown("The key was imported, but"))
        }
    }

    @Test
    fun `a yes that can't read the store afterwards says that the key is trusted, and ends the question`() {
        runComposeUiTest {
            show("a.asc" to alice.publicArmored())
            click("Trust…")
            // Runs while the settings are saved, so between the two times that the store is read.
            val hiding = fixture.scope.launch(Dispatchers.Unconfined) {
                fixture.settings.current.first { alice.recipient in it.trustedKeys }
                hideStore()
            }
            click("Trust this key")
            await { hiding.isCompleted && isShown("The key is trusted now, but") }
            assertFalse(isShown(READABLE))
            assertEquals(setOf(alice.recipient), trusted)
        }
    }

    @Test
    fun `a copy of a file is discarded once it has been read, and only told by its name`() {
        runComposeUiTest {
            val discarded = mutableListOf<Path>()
            show(discardFile = { file -> discarded.add(file) })
            chosen = file(alice.secretArmored())
            click("Import key…")
            await { isShown("chosen.asc can't be used") }
            assertFalse(isShown("$directory"))
            assertEquals(listOf(chosen), discarded.toList())

            chosen = file(alice.publicArmored())
            click("Import key…")
            await { isShown(READABLE) }
            assertEquals(2, discarded.size)

            // Choosing none leaves nothing to discard.
            click("Cancel")
            chosen = null
            click("Import another key…")
            waitForIdle()
            assertEquals(2, discarded.size)
        }
    }

    @Test
    fun `a question about another key than the one in the file says so`() {
        runComposeUiTest {
            val bare = PGPPublicKeyRing(listOf(otherAlice.publicRing.publicKey))
            show("a.gpg" to bare.encoded)
            chosen = file(alice.publicArmored())
            click("Import key…")
            await { isShown(READABLE) }
            assertQuestion(otherAlice.recipient)
            onNodeWithText("Your file's key was imported, but it isn't used", substring = true).assertIsDisplayed()
        }
    }

    @Test
    fun `only one file is chosen at a time`() {
        runComposeUiTest {
            val choosing = CompletableDeferred<Path?>()
            show(chooseFile = { choosing.await() })
            click("Import key…")
            onNodeWithText("Import key…").assertIsNotEnabled()
            choosing.complete(null)
            waitForIdle()
            onNodeWithText("Import key…").assertIsEnabled()
        }
    }

    @Test
    fun `without a way to choose files there is no import`() {
        runComposeUiTest {
            show(chooseFile = null)
            assertEquals(true, isShown("The store has no key"))
            onNodeWithText("Import key…").assertDoesNotExist()
        }
    }

    @Test
    fun `a broken file of the app's own is told about`() {
        runComposeUiTest {
            show()
            fixture.paths.keys.createDirectories().resolve("${alice.recipient}.asc").writeText("nothing here")
            refresh()
            waitForIdle()
            onNodeWithText("${alice.recipient}.asc", substring = true).performScrollTo().assertIsDisplayed()
        }
    }

    private companion object {
        const val SPEC = "alice@example.invalid"
        const val UID = "pass-kmp test <alice@example.invalid>"
        const val READABLE = "New passwords will be readable by whoever has this key."
        val alice = TestKeys.rsa(bits = 1024, uid = UID)
        val otherAlice = TestKeys.rsa(bits = 1024, uid = UID)
    }
}
