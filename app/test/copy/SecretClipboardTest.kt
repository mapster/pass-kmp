package no.rosbach.pass.app.copy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import no.rosbach.pass.app.Settings
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.ClipboardBusy
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.throwIfError
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource

@OptIn(ExperimentalCoroutinesApi::class)
class SecretClipboardTest {
    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(StandardTestDispatcher(scheduler))
    /** How far the clock is from the time that the delays go by. */
    private var clockOffset = Duration.ZERO
    private val clock = object : Clock {
        override fun now(): Instant =
            Instant.fromEpochSeconds(1_800_000_000) + scheduler.currentTime.milliseconds + clockOffset
    }
    private val system = FakeClipboard()
    private val settings = MutableStateFlow(Settings())
    private val clipboard = SecretClipboard(system, settings, scope, clock)

    @AfterTest
    fun stop() = scope.cancel()

    private fun pass(time: Duration) {
        scheduler.advanceTimeBy(time)
        scheduler.runCurrent()
    }

    @IgnorableReturnValue
    private fun copy(text: String, secret: Boolean = true): Int =
        clipboard.copy(text.toCharArray(), secret).throwIfError()

    @Test
    fun `a copy is the current one until there is a newer one or it is cleared`() {
        val first = copy("one")
        assertTrue(clipboard.isCurrent(first))

        val second = copy("two")
        assertFalse(clipboard.isCurrent(first))
        assertTrue(clipboard.isCurrent(second))
        clipboard.clear(first)
        assertEquals("two", system.text)

        clipboard.clear(second)
        assertNull(system.text)
        assertFalse(clipboard.isCurrent(second))
        val third = copy("three")
        clipboard.copyToKeep("key".toCharArray()).throwIfError()
        assertFalse(clipboard.isCurrent(third))
    }

    @Test
    fun `where it takes a hand-over, only the current copy can be handed over`() {
        assertTrue(copy("one") > 0 && clipboard.isHandedOver.value)
        val waiting = SecretClipboard(system, settings, scope, clock, needsHandOver = true)
        fun copy(text: String) = waiting.copy(text.toCharArray(), secret = true).throwIfError()
        val first = copy("one")
        assertFalse(waiting.isHandedOver.value)
        assertTrue(waiting.handedOver(first))
        assertTrue(waiting.isHandedOver.value)

        val second = copy("two")
        assertFalse(waiting.isHandedOver.value)
        assertFalse(waiting.handedOver(first))
        assertFalse(waiting.isHandedOver.value)
        waiting.clearNow()
        assertFalse(waiting.handedOver(second))
    }

    @Test
    fun `is cleared after 45 seconds`() {
        copy("one")
        assertEquals(clock.now() + 45.seconds, clipboard.clearsAt.value)

        pass(44.seconds)
        assertEquals("one", system.text)
        pass(1.seconds)

        assertNull(system.text)
        assertNull(clipboard.clearsAt.value)
    }

    @Test
    fun `a second copy starts the time again`() {
        copy("one")
        pass(30.seconds)
        copy("two")
        assertEquals(clock.now() + 45.seconds, clipboard.clearsAt.value)

        pass(44.seconds)
        assertEquals("two", system.text)
        pass(1.seconds)
        assertNull(system.text)
    }

    @Test
    fun `a login or URL is cleared too`() {
        copy("login", secret = false)
        assertEquals(false, system.secret)

        pass(45.seconds)

        assertNull(system.text)
    }

    @Test
    fun `the time is read from the settings when copying`() {
        settings.value = Settings(clipboardSeconds = 10)
        copy("one")
        settings.value = Settings(clipboardSeconds = 100)

        pass(10.seconds)

        assertNull(system.text)
    }

    @Test
    fun `time that the computer slept counts`() {
        copy("one")
        pass(10.seconds)
        clockOffset = 34.seconds
        pass(999.milliseconds)
        assertEquals("one", system.text)

        clockOffset = 10.minutes
        pass(1.seconds)

        assertNull(system.text)
        assertNull(clipboard.clearsAt.value)
    }

    @Test
    fun `a clock that is set back doesn't keep it longer`() {
        copy("one")
        pass(10.seconds)
        clockOffset = -(10.minutes)

        pass(34.seconds)
        assertEquals("one", system.text)
        pass(1.seconds)

        assertNull(system.text)
    }

    @Test
    fun `time that only the running time counts clears it too, though the clock was set back`() {
        val runningTime = TestTimeSource()
        val clipboard = SecretClipboard(system, settings, scope, clock, timeSource = runningTime)
        val _ = clipboard.copy("one".toCharArray(), secret = true).throwIfError()
        clockOffset = -(10.minutes)
        runningTime += 44.seconds
        clipboard.clearIfDue()
        pass(1.seconds)
        assertEquals("one", system.text)

        runningTime += 1.seconds
        pass(1.seconds)

        assertNull(system.text)
        assertNull(clipboard.clearsAt.value)
    }

    @Test
    fun `what is overdue is cleared as soon as someone looks, by either time`() {
        val runningTime = TestTimeSource()
        val clipboard = SecretClipboard(system, settings, scope, clock, timeSource = runningTime)
        clipboard.clearIfDue()
        for (jump in listOf({ clockOffset += 45.seconds }, { runningTime += 45.seconds })) {
            val _ = clipboard.copy("one".toCharArray(), secret = true).throwIfError()
            clipboard.clearIfDue()
            assertEquals("one", system.text)
            jump()
            clipboard.clearIfDue()
            assertNull(system.text)
            assertNull(clipboard.clearsAt.value)
        }
    }

    @Test
    fun `closing the app clears it`() {
        copy("one")
        scope.cancel()

        clipboard.close()

        assertNull(system.text)
        assertNull(clipboard.clearsAt.value)
    }

    @Test
    fun `clearing now ends the wait, and doing it again does nothing`() {
        copy("one")
        clipboard.clearNow()
        assertNull(system.text)
        assertNull(clipboard.clearsAt.value)

        // Not copied through here, so it isn't ours to clear.
        system.put("key".toCharArray(), secret = false).throwIfError()
        clipboard.clearNow()
        pass(60.seconds)

        assertEquals("key", system.text)
    }

    @Test
    fun `text to keep isn't cleared, not even by the timer of an earlier copy`() {
        copy("one")
        pass(30.seconds)
        clipboard.copyToKeep("key".toCharArray()).throwIfError()
        assertNull(clipboard.clearsAt.value)
        assertEquals(false, system.secret)

        pass(10.minutes)
        clipboard.clearNow()

        assertEquals("key", system.text)
    }

    @Test
    fun `when text to keep can't be copied, the earlier copy is cleared at its time`() {
        copy("one")
        system.busy = true
        assertEquals(ClipboardBusy.err(), clipboard.copyToKeep("key".toCharArray()))
        system.busy = false
        pass(45.seconds)
        assertNull(system.text)
    }

    @Test
    fun `a failed copy leaves the earlier one to be cleared at its time`() {
        copy("one")
        pass(30.seconds)
        system.busy = true
        assertEquals(ClipboardBusy.err(), clipboard.copy("two".toCharArray(), secret = true))
        system.busy = false

        pass(14.seconds)
        assertEquals("one", system.text)
        pass(1.seconds)
        assertNull(system.text)
    }

    @Test
    fun `when it can't be cleared it is tried again`() {
        copy("one")
        system.busy = true
        pass(47.seconds)
        assertEquals("one", system.text)

        system.busy = false
        pass(1.seconds)

        assertNull(system.text)
        assertNull(clipboard.clearsAt.value)
    }
}

/** A clipboard that nobody else uses, unless it is [busy]. */
internal class FakeClipboard : SystemClipboard {
    @Volatile
    var text: String? = null
        private set

    /** The arrays that were given to [put], which their owners wipe. */
    val given = mutableListOf<CharArray>()
    var secret: Boolean? = null
        private set
    var busy = false

    override fun put(text: CharArray, secret: Boolean) = answer {
        given += text
        if (!busy) {
            this.text = text.concatToString()
            this.secret = secret
        }
    }

    override fun clearOwn() = answer { if (!busy) text = null }

    private fun answer(block: () -> Unit) = block().let { if (busy) ClipboardBusy.err() else Unit.ok() }
}
