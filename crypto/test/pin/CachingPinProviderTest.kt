package no.rosbach.pass.crypto.pin

import kotlin.coroutines.Continuation
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.coroutines.startCoroutine
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNotSame
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Instant
import kotlin.time.TestTimeSource

class CachingPinProviderTest {
    private class CountingDelegate(private val pin: String = "123456") : PinProvider {
        var requests = 0
        var accepted = 0
        var rejected = 0

        override suspend fun requestPin(request: PinRequest): Pin? {
            requests++
            return Pin(pin.toCharArray())
        }

        override fun pinAccepted(pin: Pin) {
            accepted++
        }

        override fun pinRejected() {
            rejected++
        }
    }

    private val request = PinRequest(PinPurpose.DECRYPT, lastKnownRetriesLeft = 3)
    private class FakeClock(var now: Instant = Instant.fromEpochSeconds(1_800_000_000)) : Clock {
        override fun now(): Instant = now
    }

    private val time = TestTimeSource()
    private val clock = FakeClock()
    private val delegate = CountingDelegate()

    private fun provider(policy: PinCachePolicy) = CachingPinProvider(delegate, policy, time, clock)

    /** Requests a PIN, checks it and reports it accepted, as a card session would after a 9000. */
    private fun CachingPinProvider.unlock() {
        val pin = assertNotNull(request(this))
        assertContentEquals("123456".toCharArray(), pin.chars)
        pinAccepted(pin)
    }

    private fun request(provider: PinProvider): Pin? = runSync { provider.requestPin(request) }

    @Test
    fun `first request asks the delegate, the second after pinAccepted does not`() {
        val p = provider(PinCachePolicy.UntilCleared)
        p.unlock()
        assertEquals(1, delegate.requests)
        assertEquals(1, delegate.accepted)
        assertContentEquals("123456".toCharArray(), request(p)?.chars)
        assertEquals(1, delegate.requests)
        assertTrue(p.isCached)
    }

    @Test
    fun `idle timeout is refreshed by each hit`() {
        val p = provider(PinCachePolicy.IdleTimeout(15.minutes))
        p.unlock()

        time += 14.minutes
        assertContentEquals("123456".toCharArray(), request(p)?.chars)
        assertEquals(1, delegate.requests)

        time += 14.minutes // +28 min, 14 min after the refreshing hit
        assertContentEquals("123456".toCharArray(), request(p)?.chars)
        assertEquals(1, delegate.requests)

        time += 16.minutes // +44 min, 16 min idle
        assertFalse(p.isCached)
        assertContentEquals("123456".toCharArray(), request(p)?.chars)
        assertEquals(2, delegate.requests)
    }

    @Test
    fun `until cleared survives 30 days, clear forces the delegate`() {
        val p = provider(PinCachePolicy.UntilCleared)
        p.unlock()

        time += 30.days
        assertTrue(p.isCached)
        assertContentEquals("123456".toCharArray(), request(p)?.chars)
        assertEquals(1, delegate.requests)

        p.clear()
        assertFalse(p.isCached)
        assertNotNull(request(p))
        assertEquals(2, delegate.requests)
    }

    @Test
    fun `pinRejected empties the cache and forwards`() {
        val p = provider(PinCachePolicy.UntilCleared)
        p.unlock()

        p.pinRejected()
        assertFalse(p.isCached)
        assertEquals(1, delegate.rejected)
        assertNotNull(request(p))
        assertEquals(2, delegate.requests)
    }

    @Test
    fun `delegate PIN without pinAccepted is not cached`() {
        val p = provider(PinCachePolicy.UntilCleared)
        assertNotNull(request(p))
        assertFalse(p.isCached)
        assertNotNull(request(p))
        assertEquals(2, delegate.requests)
    }

    @Test
    fun `returned arrays are distinct from the cache`() {
        val p = provider(PinCachePolicy.UntilCleared)
        val original = assertNotNull(request(p))
        p.pinAccepted(original)
        original.close()

        val first = assertNotNull(request(p))
        assertNotSame(original.chars, first.chars)
        assertContentEquals("123456".toCharArray(), first.chars)
        first.close()

        val second = assertNotNull(request(p))
        assertNotSame(first.chars, second.chars)
        assertContentEquals("123456".toCharArray(), second.chars)
    }

    @Test
    fun `clear zeroes the internal copy`() {
        val p = provider(PinCachePolicy.UntilCleared)
        p.unlock()
        val internal = assertNotNull(p.cachedPinForTest)

        p.clear()
        assertTrue(internal.chars.all { it == '\u0000' })
        assertEquals(null, p.cachedPinForTest)
    }

    @Test
    fun `expiry zeroes the internal copy`() {
        val p = provider(PinCachePolicy.IdleTimeout(15.minutes))
        p.unlock()
        val internal = assertNotNull(p.cachedPinForTest)

        time += 15.minutes
        assertFalse(p.isCached)
        assertTrue(internal.chars.all { it == '\u0000' })
    }

    @Test
    fun `wall-clock jump expires the idle timeout though monotonic time barely moved`() {
        val p = provider(PinCachePolicy.IdleTimeout(15.minutes))
        p.unlock()

        time += 1.minutes
        clock.now += 1.hours // the computer was suspended
        assertFalse(p.isCached)
        assertNotNull(request(p))
        assertEquals(2, delegate.requests)
    }

    @Test
    fun `clear during an in-flight request wins over its pinAccepted`() {
        val p = provider(PinCachePolicy.UntilCleared)
        val pin = assertNotNull(request(p))
        p.clear() // e.g. screen lock while the card is verifying
        p.pinAccepted(pin)

        assertFalse(p.isCached)
        assertNotNull(request(p))
        assertEquals(2, delegate.requests)
    }

    @Test
    fun `never always asks the delegate`() {
        val p = provider(PinCachePolicy.Never)
        p.unlock()
        assertFalse(p.isCached)
        p.unlock()
        assertEquals(2, delegate.requests)
        assertEquals(2, delegate.accepted)
    }

    @Test
    fun `a cachedOnly request that misses is null without asking the delegate`() {
        for (policy in listOf(PinCachePolicy.UntilCleared, PinCachePolicy.Never)) {
            assertNull(runSync { provider(policy).requestPin(request.copy(cachedOnly = true)) })
        }
        assertEquals(0, delegate.requests)
    }

    @Test
    fun `a cachedOnly request gets the cached PIN until it is cleared`() {
        val p = provider(PinCachePolicy.UntilCleared)
        p.unlock()
        assertContentEquals("123456".toCharArray(), runSync { p.requestPin(request.copy(cachedOnly = true)) }?.chars)

        p.clear()

        assertNull(runSync { p.requestPin(request.copy(cachedOnly = true)) })
        assertEquals(1, delegate.requests)
    }

    @Test
    fun `a cachedOnly request finds an expired PIN gone, without asking the delegate`() {
        val p = provider(PinCachePolicy.IdleTimeout(15.minutes))
        p.unlock()
        val internal = assertNotNull(p.cachedPinForTest)

        time += 15.minutes

        assertNull(runSync { p.requestPin(request.copy(cachedOnly = true)) })
        assertTrue(internal.chars.all { it == '\u0000' })
        assertEquals(1, delegate.requests)
    }

    private fun <T> runSync(block: suspend () -> T): T {
        var result: Result<T>? = null
        block.startCoroutine(Continuation(EmptyCoroutineContext) { result = it })
        return checkNotNull(result) { "block suspended; the fake delegate never suspends" }.getOrThrow()
    }
}
