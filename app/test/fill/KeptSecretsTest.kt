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
import kotlin.test.assertContentEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TestTimeSource

/** What is kept after a fill, and above all the replaced password. The rest is in [JustFilledTest]. */
@OptIn(ExperimentalCoroutinesApi::class)
class KeptSecretsTest {
    private val scheduler = TestCoroutineScheduler()
    private val scope = CoroutineScope(StandardTestDispatcher(scheduler))
    private val time = TestTimeSource()
    private var now = Instant.fromEpochSeconds(1_800_000_000)
    private val clock = object : Clock {
        override fun now() = now
    }
    private val kept = KeptSecrets(clock, scope, time)
    private val replaced = kept.justReplaced
    private val old = "old".toCharArray()

    @AfterTest
    fun end() = scope.cancel()

    private fun isWiped(password: CharArray) = password.all { it == '\u0000' }

    /** With the entry of a fill beside it. */
    private fun keepBoth(): List<CharArray> {
        val entry = Entry.new("pw".toCharArray(), "alice", url = null)
        val password = "old".toCharArray()
        kept.justFilled.keep(SITE, NAME, entry)
        replaced.keep(SITE, NAME, password)
        assertTrue(replaced.has(SITE, NAME))
        return listOf(entry.password, password)
    }

    @Test
    fun `the replaced password is there for exactly the same target and entry, as a copy`() {
        replaced.keep(SITE, NAME, old)
        val copy = assertNotNull(replaced.copy(SITE, NAME))
        assertContentEquals("old".toCharArray(), copy)
        copy.fill('x')
        // The next change needs it too, and that is the caller's.
        assertContentEquals("old".toCharArray(), replaced.copy(SITE, NAME))
        for (other in listOf(
            SITE.copy(host = "login.example.com"), SITE.copy(isSecure = false),
            SITE.copy(browser = AppId("com.example.browser", "b".repeat(64))),
            FillTarget.Claimed(BROWSER, "example.com", isSecure = true), FillTarget.App(BROWSER),
        )) {
            assertFalse(replaced.has(other, NAME), "$other")
            assertNull(replaced.copy(other, NAME), "$other")
        }
        assertFalse(replaced.has(SITE, OTHER))
        assertNull(replaced.copy(SITE, OTHER))
    }

    @Test
    fun `it is wiped after 10 minutes, which begin anew with another one`() {
        replaced.keep(SITE, NAME, old)
        advance(9.minutes)
        val second = "second".toCharArray()
        replaced.keep(SITE, NAME, second)
        assertTrue(isWiped(old))
        advance(9.minutes)
        assertContentEquals("second".toCharArray(), replaced.copy(SITE, NAME))
        advance(61.seconds)
        assertTrue(isWiped(second))
        assertFalse(replaced.has(SITE, NAME))
    }

    @Test
    fun `that of another entry or site is kept beside it, for its own time`() {
        replaced.keep(SITE, NAME, old)
        advance(6.minutes)
        val other = "other".toCharArray()
        replaced.keep(SITE, OTHER, other)
        assertTrue(replaced.has(SITE, NAME) && replaced.has(SITE, OTHER))
        advance(5.minutes)
        assertTrue(isWiped(old))
        assertContentEquals("other".toCharArray(), replaced.copy(SITE, OTHER))
    }

    @Test
    fun `it isn't given after 10 minutes, also when the phone has slept`() {
        replaced.keep(SITE, NAME, old)
        // Only this has counted on, as the coroutines stood still.
        time += 10.minutes
        assertFalse(replaced.has(SITE, NAME))
        assertNull(replaced.copy(SITE, NAME))
        assertTrue(isWiped(old))
    }

    @Test
    fun `whoever watches hears that it came and went`() {
        val seen = mutableListOf(replaced.changes.value)
        fun assertChanged() {
            assertNotEquals(seen.last(), replaced.changes.value)
            seen += replaced.changes.value
        }
        replaced.keep(SITE, NAME, old)
        assertChanged()
        advance(11.minutes)
        assertChanged()
        replaced.keep(SITE, NAME, "old".toCharArray())
        assertChanged()
        replaced.clear()
        assertChanged()
    }

    @Test
    fun `all is wiped when the phone wakes up too late`() {
        val secrets = keepBoth()
        time += 1.minutes
        kept.clearIfDue()
        assertTrue(secrets.none(::isWiped))
        time += 9.minutes
        kept.clearIfDue()
        assertTrue(secrets.all(::isWiped))
    }

    @Test
    fun `all is wiped when it is cleared, and when the app ends`() {
        val cleared = keepBoth()
        kept.clear()
        assertTrue(cleared.all(::isWiped))

        val atEnd = keepBoth()
        scheduler.runCurrent()
        assertTrue(atEnd.none(::isWiped))
        scope.cancel()
        scheduler.runCurrent()
        assertTrue(atEnd.all(::isWiped))
        val late = "late".toCharArray()
        replaced.keep(SITE, NAME, late)
        scheduler.runCurrent()
        assertTrue(isWiped(late))
    }

    @Test
    fun `a swipe wipes all, with what was copied`() {
        val system = FakeClipboard()
        val clipboard = SecretClipboard(system, MutableStateFlow(Settings()), scope, clock)
        clipboard.copy("secret".toCharArray(), secret = true).throwIfError()
        val secrets = keepBoth()
        clearDecrypted(kept, clipboard)
        assertTrue(secrets.all(::isWiped))
        assertNull(system.text)
        // Before the settings have been read, there is no clipboard.
        val others = keepBoth()
        clearDecrypted(kept, null)
        assertTrue(others.all(::isWiped))
    }

    private fun advance(by: Duration) {
        now += by
        time += by
        scheduler.advanceTimeBy(by)
        scheduler.runCurrent()
    }

    private companion object {
        val NAME = EntryName.parse("personal/example.com").throwIfError()
        val OTHER = EntryName.parse("work/example.com").throwIfError()
        val BROWSER = AppId("com.android.chrome", "a".repeat(64))
        val SITE = FillTarget.Website("example.com", isSecure = true, BROWSER)
    }
}
