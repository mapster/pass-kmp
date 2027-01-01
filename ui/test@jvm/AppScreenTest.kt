package no.rosbach.pass.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.remember
import androidx.compose.ui.Modifier
import androidx.compose.ui.hapticfeedback.HapticFeedbackType.Companion.Confirm
import androidx.compose.ui.hapticfeedback.HapticFeedbackType.Companion.ContextClick
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsFocused
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.compose.ui.test.requestFocus
import androidx.compose.ui.test.v2.runComposeUiTest
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.job
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.app.AppState
import no.rosbach.pass.app.PassApp
import no.rosbach.pass.app.UsageFile
import no.rosbach.pass.app.browse.Browser
import no.rosbach.pass.app.browse.MainModel
import no.rosbach.pass.app.card.PinPrompts
import no.rosbach.pass.app.copy.EntryCopier
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.app.copy.SystemClipboard
import no.rosbach.pass.app.setup.SetupStep
import no.rosbach.pass.app.text.forDisplay
import no.rosbach.pass.cardsim.ManualTap
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.CardSession
import no.rosbach.pass.crypto.PassCrypto
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.git.ssh.CardSshIdentity
import no.rosbach.pass.gitsim.GitTestServer
import no.rosbach.pass.gitsim.RemoteFile
import no.rosbach.pass.gitsim.commitFiles
import no.rosbach.pass.gitsim.file
import no.rosbach.pass.ui.main.EXAMPLE_ABOUT
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The whole app, with a real SSH server and a simulated card. */
@OptIn(ExperimentalTestApi::class)
@Timeout(90)
class AppScreenTest {
    @TempDir
    lateinit var directory: Path

    private val scope = CoroutineScope(Dispatchers.Default)
    private val paths by lazy { AppPaths(directory.resolve("app")) }
    private val simulated = SoftwareOpenPgpCard(testKey)
    private var reader: CardConnector = SimCardConnector(simulated)
    private var server: GitTestServer? = null
    private lateinit var app: PassApp
    private var quits = 0

    /** Waits for what goes on, as the store must not be in use when it closes, nor the directory when it is deleted. */
    @AfterTest
    fun stop() = runBlocking {
        withTimeout(10.seconds) { scope.coroutineContext.job.cancelAndJoin() }
        app.close()
        server?.close() ?: Unit
    }

    /** A server with one entry that [testKey] can read. */
    private fun serve(): GitTestServer {
        val session = CardSession(SimCardConnector(SoftwareOpenPgpCard(testKey)), PinPrompts())
        val identity = runBlocking { CardSshIdentity.read(session) }.throwIfError()
        val crypto = PassCrypto(PublicKeyring.of(testKey.publicRing), setOf(testKey.primaryFingerprint), session)
        val entry = Plaintext("secret\nlogin: me\n".encodeToByteArray())
            .use { crypto.encrypt(it, listOf(testKey.recipient)) }.throwIfError()
        return GitTestServer(directory.resolve("remote.git"), identity.publicKey).also {
            server = it
            val _ = it.repository.commitFiles(
                "main", RemoteFile("personal/shop.gpg", entry.bytes), file(".gpg-id", testKey.recipient + "\n"),
                RemoteFile(".gpg-identities/test.asc", testKey.publicArmored()),
            )
        }
    }

    private val onDesktop: @Composable (@Composable () -> Unit) -> Unit = {
        AppTheme { Box(Modifier.size(720.dp, 480.dp)) { it() } }
    }

    private fun ComposeUiTest.show(window: @Composable (@Composable () -> Unit) -> Unit = onDesktop) {
        app = PassApp(paths, reader, scope)
        val system = object : SystemClipboard {
            override fun put(text: CharArray, secret: Boolean) = Unit.ok()
            override fun clearOwn() = Unit.ok()
        }
        setContent {
            val state = app.state.collectAsState().value
            val hasSettings = state is AppState.SettingUp || state is AppState.Ready
            val clipboard = remember(hasSettings) {
                if (hasSettings) SecretClipboard(system, app.settings.current, scope) else null
            }
            val main = remember(state) {
                (state as? AppState.Ready)?.let { ready ->
                    checkNotNull(clipboard)
                    val copier = EntryCopier(ready.store, app.card, clipboard, UsageFile(paths), scope)
                    val browser = Browser(ready.store, ready.sync, copier, app.card, scope)
                    MainModel(ready.store, ready.sync, browser, copier, app.settings, app.card, clipboard, scope)
                }
            }
            window { AppScreen(state, main, app.card, clipboard, scope, EXAMPLE_ABOUT) { quits++ } }
        }
    }

    private fun ComposeUiTest.await(condition: () -> Boolean) {
        try {
            waitUntil(timeoutMillis = 15_000) { condition() }
        } catch (e: ComposeTimeoutException) {
            throw AssertionError("Still at ${step ?: app.state.value}, prompt ${app.card.prompt.value}", e)
        }
        waitForIdle()
    }

    private fun ComposeUiTest.click(text: String) = onNodeWithText(text).performScrollTo().performClick()
    private val step get() = (app.state.value as? AppState.SettingUp)?.setup?.step?.value

    private fun ComposeUiTest.awaitPin() {
        // The field shows a moment after the card has a prompt.
        await { app.card.prompt.value != null && onAllNodes(PASSWORD_FIELD).fetchSemanticsNodes().isNotEmpty() }
        onNode(PASSWORD_FIELD).assertIsFocused()
    }

    private fun ComposeUiTest.address() =
        onNode(hasSetTextAction()).fetchSemanticsNode().config[SemanticsProperties.EditableText].text

    @Test
    fun `setting up, from the YubiKey to the first password and a sync`() {
        val server = serve()
        val url = "ssh://git@127.0.0.1:${server.remote.port}/srv/it's%20a%20store.git"
        runComposeUiTest {
            show()
            await { step is SetupStep.Card }
            click("Use this YubiKey")
            await { step is SetupStep.Remote }

            onNode(hasSetTextAction()).performScrollTo().requestFocus()
            typeText("$url\n")
            await { step is SetupStep.HostKey }
            val key = assertIs<SetupStep.HostKey>(step).key
            onNodeWithText(key.fingerprint).assertIsDisplayed()
            click("Don't trust")
            await { step is SetupStep.Remote }
            assertEquals(url, address())
            click("Clone")
            await { step is SetupStep.HostKey }
            click("Trust")

            // A wrong PIN, and then the right one from habit, before anything asks for it.
            awaitPin()
            onNodeWithText("To log in to your git host").assertIsDisplayed()
            typeText("654321\n")
            await { (step as? SetupStep.Remote)?.error == WrongPin(2) }
            onNodeWithText("Wrong PIN. 2 attempts left.").performScrollTo().assertIsDisplayed()
            typeText("123456\n")
            waitForIdle()
            assertEquals(url, address())
            assertTrue("123456" !in semantics())

            click("Clone")
            awaitPin()
            typeText("123456\n")
            await { step is SetupStep.TrustKeys }
            onNodeWithText(testKey.primaryFingerprint.forDisplay()).assertIsDisplayed()
            onNodeWithText("On this YubiKey").assertIsDisplayed()
            typeText("\n")
            waitForIdle()
            assertIs<SetupStep.TrustKeys>(step)
            click("Trust these keys")

            await { app.state.value is AppState.Ready }
            await { runCatching { onNodeWithText("shop", useUnmergedTree = true).assertExists() }.isSuccess }
            onNodeWithText("shop", useUnmergedTree = true).performClick()
            click("Unlock")
            await { runCatching { onNodeWithText("Show").assertExists() }.isSuccess }
            click("Show")
            onNodeWithText("secret").assertIsDisplayed()

            app.card.clearPin()
            onNodeWithText("Not synced since the app started").assertIsDisplayed()
            click("Sync now")
            awaitPin()
            onNodeWithText("YubiKey PIN to sync").assertIsDisplayed()
            typeText("123456\n")
            await { runCatching { onNodeWithText("Synced just now").assertExists() }.isSuccess }
        }
    }

    @Test
    fun `on a phone, the setup asks for the key, and back stops that`() {
        val server = serve()
        // As slow as a real one, or it would come and go within one frame.
        val key = ManualTap().apply { afterCommand = { Thread.sleep(20) } }
        reader = key
        val phone = Phone()
        runPhoneTest(phone) {
            show { phone.Screen { it() } }
            await { step is SetupStep.Card }
            assertFalse(phone.canGoBack)
            click("Use this YubiKey")
            awaitText(HOLD)
            phone.back()
            await { (step as? SetupStep.Card)?.busy == false }
            onNodeWithText(HOLD).assertDoesNotExist()
            assertFalse(phone.canGoBack)

            click("Use this YubiKey")
            awaitText(HOLD)
            key.hold(simulated)
            await { step is SetupStep.Remote }
            key.remove()
            val url = "ssh://git@127.0.0.1:${server.remote.port}/srv/it's%20a%20store.git"
            // What is under the request for the key can't be used until that is gone.
            await { onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
            onNode(hasSetTextAction()).performTextReplacement(url)
            click("Clone")
            await { onAllNodesWithText("Trust").fetchSemanticsNodes().isNotEmpty() }
            click("Trust")

            // First the PIN, and then the key, which stays away for now.
            await { app.card.prompt.value != null }
            onNodeWithText("To log in to your git host").assertIsDisplayed()
            phone.back()
            await { (step as? SetupStep.Remote)?.busy == false }
            click("Clone")
            await { app.card.prompt.value != null }
            enterPin()
            awaitText(HOLD)
            onNodeWithText("Cancel").performClick()
            await { (step as? SetupStep.Remote)?.busy == false }

            click("Clone")
            await { app.card.prompt.value != null || app.card.wanted.value != null }
            if (app.card.prompt.value != null) enterPin()
            awaitText(HOLD)
            val felt = phone.vibrations.size
            key.hold(simulated)
            await { step is SetupStep.TrustKeys }
            // For the clone: the key was found, and may go. The requests before that were stopped.
            await { phone.vibrations.size >= felt + 2 }
            assertEquals(listOf(ContextClick, Confirm), phone.vibrations.drop(felt).take(2))
            click("Trust these keys")
            await { app.state.value is AppState.Ready }
            awaitText("Details")
        }
    }

    /** Until the question for the PIN of the clone, on a phone. */
    private fun ComposeUiTest.cloneUntilPin(server: GitTestServer, key: ManualTap, phone: Phone) {
        show { phone.Screen { it() } }
        await { step is SetupStep.Card }
        click("Use this YubiKey")
        awaitText(HOLD)
        key.hold(simulated)
        await { step is SetupStep.Remote }
        key.remove()
        await { onAllNodes(hasSetTextAction()).fetchSemanticsNodes().isNotEmpty() }
        onNode(hasSetTextAction()).performTextReplacement(
            "ssh://git@127.0.0.1:${server.remote.port}/srv/it's%20a%20store.git",
        )
        click("Clone")
        await { step is SetupStep.HostKey }
        click("Trust")
        awaitText("Use the keyboard")
    }

    @Test
    fun `on a phone, a new window can stop what the setup does with the key, in both steps`() {
        val server = serve()
        val key = ManualTap()
        reader = key
        val phone = Phone()
        val ways = listOf<ComposeUiTest.() -> Unit>({ onNodeWithText("Cancel").performClick() }, { phone.back() })
        runPhoneTest(phone) {
            cloneUntilPin(server, key, phone)
            enterPin()
            awaitText(HOLD)
            for (stop in ways) {
                phone.restart(this) {}
                awaitText(HOLD)
                stop()
                await { (step as? SetupStep.Remote)?.busy == false }
                assertFalse(phone.canGoBack)
                val reading = CountDownLatch(1)
                val commands = AtomicInteger()
                // With the first one, the app finds out that it is an OpenPGP card.
                key.afterCommand = { if (commands.incrementAndGet() > 1) reading.await() }
                click("Clone")
                await { app.card.prompt.value != null || app.card.wanted.value != null }
                if (app.card.prompt.value != null) enterPin()
                awaitText(HOLD)
                key.hold(simulated)
                awaitText(KEEP)
                phone.restart(this) {}
                awaitText(KEEP)
                stop()
                waitForIdle()
                onNodeWithText("Cancel").assertDoesNotExist()
                onNodeWithText(KEEP).assertIsDisplayed()
                // It does nothing until the key is free.
                phone.back()
                reading.countDown()
                await { (step as? SetupStep.Remote)?.busy == false }
                assertFalse(Files.exists(paths.store))
                key.afterCommand = {}
                key.remove()
                click("Clone")
                await { app.card.prompt.value != null || app.card.wanted.value != null }
                if (app.card.prompt.value != null) enterPin()
                awaitText(HOLD)
            }
            key.hold(simulated)
            await { step is SetupStep.TrustKeys }
        }
    }

    @Test
    fun `on a phone, a wrong PIN for the clone is asked for again, and the clone goes on`() {
        val server = serve()
        val key = ManualTap()
        reader = key
        val phone = Phone()
        runPhoneTest(phone) {
            cloneUntilPin(server, key, phone)
            enterPin("111111")
            awaitText(HOLD)
            key.hold(simulated)
            awaitText("Wrong PIN. 2 attempts left.")
            onNodeWithText("To log in to your git host").assertIsDisplayed()
            assertEquals(2, simulated.userPinRetriesLeft)
            assertTrue((step as SetupStep.Remote).busy)
            enterPin()
            await { step is SetupStep.TrustKeys }
            assertEquals(3, simulated.userPinRetriesLeft)
            assertEquals(2, simulated.transmitted.count { it[1].toInt() == 0x20 && it.size > 5 })
        }
    }

    private fun ComposeUiTest.awaitText(text: String) =
        await { onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

    private fun ComposeUiTest.enterPin(pin: String = "123456") {
        for (digit in pin) click("$digit")
        click("OK")
    }

    @Test
    fun `an app that can't start says why, and can be quit`() {
        paths.settings.parent.createDirectories()
        paths.settings.writeText("damaged")
        runComposeUiTest {
            show()
            await { app.state.value is AppState.Broken }
            onNodeWithText("The app can't use its file", substring = true).assertIsDisplayed()
            onNodeWithText("Quit").performClick()
            assertEquals(1, quits)
        }
    }

    private companion object {
        const val HOLD = "Hold your YubiKey to the back of the phone, or plug it in."
        const val KEEP = "Reading the YubiKey. Keep it there."
        val testKey = TestKeys.rsa()
        val PASSWORD_FIELD = SemanticsMatcher.keyIsDefined(SemanticsProperties.Password)
    }
}
