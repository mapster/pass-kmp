package no.rosbach.pass.app.fill

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import no.rosbach.pass.app.Settings
import no.rosbach.pass.app.copy.FakeClipboard
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.site.AppId
import no.rosbach.pass.core.site.FillTarget
import no.rosbach.pass.core.throwIfError
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertSame
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource

@OptIn(ExperimentalCoroutinesApi::class)
class JustFilledTest {
    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(StandardTestDispatcher(scheduler))
    private val time = TestTimeSource()
    private var now = Instant.fromEpochSeconds(1_800_000_000)
    private val clock = object : Clock {
        override fun now() = now
    }
    private val justFilled = JustFilled(clock, scope, time)
    private val entry = Entry.new("pw".toCharArray(), "alice", url = null)

    @AfterTest
    fun end() = scope.cancel()

    private fun isWiped(entry: Entry) = entry.password.all { it == '\u0000' }

    @Test
    fun `the same entry for the same target is there once`() {
        justFilled.keep(SITE, NAME, entry)
        assertSame(entry, justFilled.take(SITE, NAME))
        assertNull(justFilled.take(SITE, NAME))
        // It is the caller's now.
        justFilled.clear()
        advance(3.minutes)
        assertFalse(isWiped(entry))
    }

    @Test
    fun `nothing else gets it`() {
        justFilled.keep(SITE, NAME, entry)
        for (other in listOf(
            SITE.copy(host = "login.example.com"), SITE.copy(isSecure = false),
            SITE.copy(browser = AppId("com.example.browser", "b".repeat(64))),
            FillTarget.Claimed(BROWSER, "example.com", isSecure = true), FillTarget.App(BROWSER),
        )) assertNull(justFilled.take(other, NAME), "$other")
        assertNull(justFilled.take(SITE, EntryName.parse("work/example.com").throwIfError()))
        assertSame(entry, justFilled.take(SITE, NAME))
    }

    @Test
    fun `it is wiped after 2 minutes`() {
        justFilled.keep(SITE, NAME, entry)
        advance(119.seconds)
        assertFalse(isWiped(entry))
        advance(2.seconds)
        assertTrue(isWiped(entry))
        assertNull(justFilled.take(SITE, NAME))
    }

    @Test
    fun `it isn't given after 2 minutes, also when the phone has slept`() {
        justFilled.keep(SITE, NAME, entry)
        // Only this has counted on, as the coroutines stood still.
        time += 2.minutes
        assertNull(justFilled.take(SITE, NAME))
        assertTrue(isWiped(entry))
    }

    @Test
    fun `it is wiped when the phone wakes up too late`() {
        justFilled.keep(SITE, NAME, entry)
        justFilled.clearIfDue()
        assertFalse(isWiped(entry))
        time += 2.minutes
        justFilled.clearIfDue()
        assertTrue(isWiped(entry))
    }

    @Test
    fun `it is wiped when it is cleared, replaced, or the app ends`() {
        justFilled.keep(SITE, NAME, entry)
        justFilled.clear()
        assertTrue(isWiped(entry))

        val [second, third] = List(2) { Entry.new("pw".toCharArray(), "alice", url = null) }
        justFilled.keep(SITE, NAME, second)
        justFilled.keep(SITE, NAME, third)
        assertTrue(isWiped(second))
        assertFalse(isWiped(third))
        // The end of the time of the one before isn't that of this one.
        scheduler.runCurrent()
        assertFalse(isWiped(third))

        scope.cancel()
        scheduler.runCurrent()
        assertTrue(isWiped(third))
        val late = Entry.new("pw".toCharArray(), "alice", url = null)
        justFilled.keep(SITE, NAME, late)
        scheduler.runCurrent()
        assertTrue(isWiped(late))
    }

    @Test
    fun `a swipe wipes it, with what was copied`() {
        val system = FakeClipboard()
        val clipboard = SecretClipboard(system, MutableStateFlow(Settings()), scope, clock)
        clipboard.copy("secret".toCharArray(), secret = true).throwIfError()
        justFilled.keep(SITE, NAME, entry)
        clearDecrypted(justFilled, clipboard)
        assertTrue(isWiped(entry))
        assertNull(system.text)
        // Before the settings have been read, there is no clipboard.
        val other = Entry.new("pw".toCharArray(), "alice", url = null)
        justFilled.keep(SITE, NAME, other)
        clearDecrypted(justFilled, null)
        assertTrue(isWiped(other))
    }

    private fun advance(by: Duration) {
        now += by
        time += by
        scheduler.advanceTimeBy(by)
        scheduler.runCurrent()
    }

    private companion object {
        val NAME = EntryName.parse("personal/example.com").throwIfError()
        val BROWSER = AppId("com.android.chrome", "a".repeat(64))
        val SITE = FillTarget.Website("example.com", isSecure = true, BROWSER)
    }
}
