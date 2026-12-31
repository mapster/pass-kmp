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

        override fun pinAccepted(pin: Pin, serial: String) {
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

    private var expired = 0

    private fun provider(policy: PinCachePolicy) = CachingPinProvider(delegate, policy, time, clock) { expired++ }

    /** Requests a PIN, checks it and reports it accepted, as a card session would after a 9000. */
    private fun CachingPinProvider.unlock() {
        val pin = assertNotNull(request(this))
        assertContentEquals("123456".toCharArray(), pin.chars)
        pinAccepted(pin, SERIAL)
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
        p.pinAccepted(original, SERIAL)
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
        p.pinAccepted(pin, SERIAL)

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

    @Test
    fun `a PIN that only background use has touched expires on time`() {
        val p = provider(PinCachePolicy.IdleTimeout(15.minutes))
        p.unlock()

        repeat(2) {
            time += 7.minutes
            val pin = assertNotNull(runSync { p.requestPin(request.copy(cachedOnly = true)) })
            p.pinAccepted(pin, SERIAL)
        }
        assertTrue(p.isCached)

        time += 1.minutes
        assertFalse(p.isCached)
        assertEquals(1, delegate.requests)
    }

    @Test
    fun `the user's own use still restarts the idle time after background use`() {
        val p = provider(PinCachePolicy.IdleTimeout(15.minutes))
        p.unlock()
        time += 14.minutes
        p.pinAccepted(assertNotNull(runSync { p.requestPin(request.copy(cachedOnly = true)) }), SERIAL)

        p.unlock()

        time += 14.minutes
        assertTrue(p.isCached)
        assertEquals(1, delegate.requests)
    }

    @Test
    fun `a PIN that expires while it is in use isn't cached again`() {
        for (cachedOnly in listOf(false, true)) {
            for (noticed in listOf(false, true)) {
                val p = provider(PinCachePolicy.IdleTimeout(15.minutes))
                p.unlock()
                val before = expired
                val pin = assertNotNull(runSync { p.requestPin(request.copy(cachedOnly = cachedOnly)) })

                clock.now += 1.hours // the computer was suspended
                if (noticed) assertFalse(p.isCached)
                p.pinAccepted(pin, SERIAL)

                assertFalse(p.isCached, "cachedOnly=$cachedOnly, noticed=$noticed")
                assertEquals(1, expired - before)
            }
        }
    }

    @Test
    fun `expiry is reported once, whoever notices it`() {
        val notice = listOf<(CachingPinProvider) -> Unit>(
            { assertFalse(it.isCached) },
            { assertNotNull(request(it)) },
            { p -> assertNull(runSync { p.requestPin(request.copy(cachedOnly = true)) }) },
        )
        for ([i, look] in notice.withIndex()) {
            val p = provider(PinCachePolicy.IdleTimeout(15.minutes))
            p.unlock()
            assertTrue(p.isCached)
            assertEquals(i, expired)

            time += 15.minutes
            look(p)
            assertFalse(p.isCached)
            assertEquals(i + 1, expired)
        }
    }

    @Test
    fun `a new PIN is cached when the request noticed that the old one had expired`() {
        val p = provider(PinCachePolicy.IdleTimeout(15.minutes))
        p.unlock()
        time += 15.minutes

        p.unlock()

        assertTrue(p.isCached)
        assertEquals(2, delegate.requests)
    }

    @Test
    fun `clearing and rejection aren't expiry`() {
        val p = provider(PinCachePolicy.IdleTimeout(15.minutes))
        assertFalse(p.isCached)
        p.unlock()
        p.clear()
        p.unlock()
        p.pinRejected()
        time += 15.minutes

        assertFalse(p.isCached)
        assertEquals(0, expired)
    }

    @Test
    fun `a cached PIN may be used for the card that accepted it, and is kept`() {
        val p = provider(PinCachePolicy.UntilCleared)
        p.unlock()

        assertNotNull(request(p))

        assertTrue(p.mayUseFor(SERIAL))
        assertTrue(p.isCached)
    }

    @Test
    fun `a cached PIN may not be used for another card, and is wiped`() {
        // An empty serial, or one of zeros, says nothing about which card it is.
        for (serial in listOf("0000BEEF", "", " ", "00000000")) {
            for (cachedOnly in listOf(false, true)) {
                val p = provider(PinCachePolicy.UntilCleared)
                p.unlock()
                val internal = assertNotNull(p.cachedPinForTest)
                assertNotNull(runSync { p.requestPin(request.copy(cachedOnly = cachedOnly)) })

                assertFalse(p.mayUseFor(serial))

                assertFalse(p.isCached)
                assertTrue(internal.chars.all { it == '\u0000' })
            }
        }
        assertEquals(0, expired)
        assertEquals(0, delegate.rejected)
    }

    @Test
    fun `a PIN that was cleared or expired while in use still may not be used for another card`() {
        for (drop in listOf<(CachingPinProvider) -> Unit>({ it.clear() }, { time += 15.minutes })) {
            val p = provider(PinCachePolicy.IdleTimeout(15.minutes))
            p.unlock()
            assertNotNull(request(p))
            drop(p)

            assertFalse(p.mayUseFor("0000BEEF"))
            assertFalse(p.isCached)
        }
    }

    @Test
    fun `a PIN from the delegate may be used for any card, also right after a cached one`() {
        val p = provider(PinCachePolicy.UntilCleared)
        assertNotNull(request(p))
        assertTrue(p.mayUseFor("0000BEEF"))
        p.unlock()
        assertNotNull(request(p))
        assertFalse(p.mayUseFor("0000BEEF"))

        assertNotNull(request(p))

        assertTrue(p.mayUseFor("0000BEEF"))
    }

    @Test
    fun `a PIN that a card without a serial accepted isn't cached`() {
        val serials = listOf("", " ", "00000000")
        for (serial in serials) {
            val p = provider(PinCachePolicy.UntilCleared)

            p.pinAccepted(assertNotNull(request(p)), serial)

            assertFalse(p.isCached)
        }
        assertEquals(serials.size, delegate.accepted)
    }

    @Test
    fun `a new policy doesn't bring back a PIN whose time was over by the old one`() {
        val next = listOf(PinCachePolicy.UntilCleared, PinCachePolicy.IdleTimeout(60.minutes), PinCachePolicy.Never)
        for (policy in next) for (pass in listOf<() -> Unit>({ time += 15.minutes }, { clock.now += 15.minutes })) {
            expired = 0
            val p = provider(PinCachePolicy.IdleTimeout(15.minutes))
            p.unlock()
            pass()
            p.policy = policy
            assertEquals(1, expired, "$policy")
            assertNull(p.cachedPinForTest)
            assertFalse(p.isCached)
        }
    }

    @Test
    fun `a longer policy keeps a PIN whose time isn't over`() {
        val p = provider(PinCachePolicy.IdleTimeout(15.minutes))
        p.unlock()
        time += 14.minutes
        p.policy = PinCachePolicy.UntilCleared
        time += 60.minutes
        assertTrue(p.isCached)
        assertEquals(0, expired)
    }

    private fun <T> runSync(block: suspend () -> T): T {
        var result: Result<T>? = null
        block.startCoroutine(Continuation(EmptyCoroutineContext) { result = it })
        return checkNotNull(result) { "block suspended; the fake delegate never suspends" }.getOrThrow()
    }

    private companion object {
        const val SERIAL = "0000ABCD"
    }
}
