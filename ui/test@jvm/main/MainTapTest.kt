package no.rosbach.pass.ui.main

import androidx.compose.ui.test.ComposeUiTest
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import kotlinx.coroutines.launch
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.cardsim.ManualTap
import no.rosbach.pass.core.errors.PinBlocked
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.ui.Phone
import no.rosbach.pass.ui.edit.EditFixture
import no.rosbach.pass.ui.runPhoneTest
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What stops the request for the key, the reading of it, and the PIN pad over the main screen, and what stays. */
@OptIn(ExperimentalTestApi::class)
@Timeout(120)
class MainTapTest {
    @TempDir
    lateinit var directory: Path

    private var fixtures = 0
    private lateinit var tap: ManualTap
    private lateinit var fixture: EditFixture
    private lateinit var phone: Phone
    private val main get() = fixture.main
    private var reading: CountDownLatch? = null

    /** The commands that the card was given, and those that it has answered. */
    private val begun = AtomicInteger()
    private val ended = AtomicInteger()

    /** On the screen of [phone], with the key away from it. */
    private fun test(block: ComposeUiTest.() -> Unit) {
        tap = ManualTap()
        fixture = EditFixture(directory.resolve("${fixtures++}"), phone = tap)
        phone = Phone(Phone.LARGE)
        try {
            fixture.start(SHOP to "hunter2-example\nlogin: me\n")
            tap.remove()
            runPhoneTest(phone) {
                setContent { phone.Screen { MainScreen(main) {} } }
                await { main.browser.state.value.hits.size == 1 }
                block()
            }
        } finally {
            reading?.countDown()
            fixture.close()
        }
    }

    @AfterTest
    fun stop() {
        reading?.countDown()
    }

    private fun ComposeUiTest.await(condition: () -> Boolean) {
        waitUntil(timeoutMillis = 10_000) { condition() }
        waitForIdle()
    }

    private fun ComposeUiTest.shows(text: String) = onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty()
    private fun ComposeUiTest.awaitText(text: String) = await { shows(text) }
    private fun ComposeUiTest.awaitGone(text: String) = await { !shows(text) }

    /** That these are on the screen, maybe under the request for the key, which hides them from screen readers. */
    private fun ComposeUiTest.assertUnder(vararg texts: String) {
        for (text in texts) onNodeWithText(text, useUnmergedTree = true).assertExists()
    }

    private fun ComposeUiTest.click(text: String) {
        onNodeWithText(text).performClick()
        waitForIdle()
    }

    /** Holds the key to the phone, and keeps it at its second command, until [finishReading]. */
    private fun ComposeUiTest.holdAndRead() {
        val held = CountDownLatch(1)
        reading = held
        begun.set(0)
        ended.set(0)
        tap.beforeCommand = { begun.incrementAndGet() }
        tap.afterCommand = {
            // With the first one, the app finds out that it is an OpenPGP card.
            if (ended.get() > 0) held.await()
            ended.incrementAndGet()
        }
        tap.hold(fixture.simulated)
        awaitText(KEEP)
    }

    /** What had begun is carried out to its end, and nothing else is asked for. */
    private fun ComposeUiTest.finishReading() {
        checkNotNull(reading).countDown()
        awaitGone(KEEP)
        await { fixture.card.busySince.value == null }
        assertEquals(begun.get(), ended.get())
        assertTrue(fixture.simulated.closed)
        mainClock.advanceTimeBy(500)
        waitForIdle()
        assertTrue(!shows(HOLD) && !shows(KEEP))
        tap.beforeCommand = {}
        tap.afterCommand = {}
        tap.remove()
    }

    private val ways = mapOf<String, ComposeUiTest.() -> Unit>(
        "Cancel" to { click("Cancel") },
        "back" to { phone.back(); waitForIdle() },
    )

    /**
     * Starts something with [start] and stops it, with each of the [ways], while the key is asked for and while it is
     * read. Then [stays] checks that what is under it is as before.
     */
    private fun ComposeUiTest.stopInBothSteps(start: ComposeUiTest.() -> Unit, stays: ComposeUiTest.() -> Unit) {
        for ([_, stop] in ways) {
            start()
            awaitText(HOLD)
            stop()
            awaitGone(HOLD)
            await { !main.isSyncing.value }
            stays()

            start()
            awaitText(HOLD)
            holdAndRead()
            stop()
            stays()
            // It can't be stopped any more than that, so there is nothing to press, and back leaves nothing.
            onNodeWithText("Cancel").assertDoesNotExist()
            onNodeWithText(KEEP).assertIsDisplayed()
            phone.back()
            waitForIdle()
            stays()
            finishReading()
            await { !main.isSyncing.value }
            stays()
        }
    }

    @Test
    fun `a sync is stopped, and its screen stays`() = test {
        click("Details")
        stopInBothSteps({ click("Sync now") }) {
            assertUnder("← Back", "Sync now")
            assertNull(checkNotNull(main.syncState).value.lastSynced)
            assertNull(main.syncError.value)
        }
        // And it works afterwards.
        click("Sync now")
        awaitText(HOLD)
        tap.hold(fixture.simulated)
        awaitText("Synced just now")
    }

    @Test
    fun `the use of another key is stopped, and the settings stay`() = test {
        // It is only offered without one.
        fixture.settings.update { it.copy(cardIdentity = null) }.throwIfError()
        click("Settings")
        stopInBothSteps({ onNodeWithText("Use this YubiKey").performScrollTo().performClick() }) {
            assertUnder("← Back", "Trusted keys", "Use this YubiKey")
        }
    }

    @Test
    fun `opening an entry is stopped, and it stays there, locked`() = test {
        onNodeWithText("shop", useUnmergedTree = true).performClick()
        waitForIdle()
        stopInBothSteps({ onNodeWithText("Unlock").performScrollTo().performClick() }) {
            assertUnder("← Back", "Unlock")
            assertNull(main.browser.state.value.entry)
        }
    }

    @Test
    fun `stopping a sync leaves the error under it`() = test {
        val file = fixture.paths.store.resolve("$SHOP.gpg").toFile()
        val content = file.readBytes()
        file.writeText("broken")
        main.browser.select(main.listing.value.names.single())
        main.browser.unlock()
        await { main.browser.state.value.phase is QuickPhase.Failed }
        file.writeBytes(content)
        for ([_, stop] in ways) {
            main.syncNow()
            awaitText(HOLD)
            stop()
            await { !main.isSyncing.value }
            assertTrue(main.browser.state.value.phase is QuickPhase.Failed)

            fixture.forgetPin()
            main.syncNow()
            awaitText("Use the keyboard")
            stop()
            await { !main.isSyncing.value }
            assertTrue(main.browser.state.value.phase is QuickPhase.Failed)
            tap.hold(fixture.simulated)
            fixture.rememberPin()
            tap.remove()
        }
    }

    @Test
    fun `what can't be stopped has no Cancel, and back does nothing`() = test {
        click("Settings")
        // Nobody knows who wants it.
        val using = fixture.scope.launch { val _ = fixture.card.session.withCard(awaitTap = true) { _, _ -> } }
        awaitText(HOLD)
        holdAndRead()
        onNodeWithText("Cancel").assertDoesNotExist()
        repeat(3) {
            assertTrue(phone.canGoBack)
            phone.back()
            waitForIdle()
        }
        finishReading()
        await { using.isCompleted }
        onNodeWithText("← Back").assertIsDisplayed()
    }

    private fun ComposeUiTest.type(pin: String) {
        for (digit in pin) click("$digit")
        click("OK")
    }

    /** How many PINs the card was sent, right or wrong. */
    private val verified get() = fixture.simulated.transmitted.count { it[1] == VERIFY && it.size > 5 }

    @Test
    fun `after a wrong PIN for a sync, the pad comes again, and each attempt is one that was typed`() = test {
        fixture.forgetPin()
        click("Details")
        val before = verified
        click("Sync now")
        awaitText("Use the keyboard")
        type("111111")
        awaitText(HOLD)
        tap.hold(fixture.simulated)
        awaitText("Wrong PIN. 2 attempts left.")
        assertEquals(before + 1, verified)
        assertTrue(main.isSyncing.value)
        type("222222")
        awaitText("Wrong PIN. 1 attempt left before the PIN is blocked.")
        assertEquals(before + 2, verified)
        assertEquals(1, fixture.simulated.userPinRetriesLeft)
        type("123456")
        awaitText("Synced just now")
        assertEquals(before + 3, verified)
        assertEquals(3, fixture.simulated.userPinRetriesLeft)
    }

    @Test
    fun `the wrong PIN that blocks the card ends the sync, and Cancel ends it before that`() = test {
        fixture.forgetPin()
        click("Details")
        click("Sync now")
        awaitText("Use the keyboard")
        tap.hold(fixture.simulated)
        type("111111")
        awaitText("Wrong PIN. 2 attempts left.")
        click("Cancel")
        await { !main.isSyncing.value }
        assertTrue(!shows("Use the keyboard"))
        assertEquals(2, fixture.simulated.userPinRetriesLeft)

        click("Sync now")
        awaitText("Use the keyboard")
        type("222222")
        awaitText("Wrong PIN. 1 attempt left before the PIN is blocked.")
        type("333333")
        await { !main.isSyncing.value }
        assertTrue(!shows("Use the keyboard"))
        assertEquals(0, fixture.simulated.userPinRetriesLeft)
        val error = checkNotNull(main.syncState).value.lastError
        assertTrue(error == PinBlocked || error == WrongPin(0), "$error")
    }

    private companion object {
        const val SHOP = "personal/shop"
        const val HOLD = "Hold your YubiKey to the back of the phone, or plug it in."
        const val KEEP = "Reading the YubiKey. Keep it there."
        const val VERIFY: Byte = 0x20
    }
}
