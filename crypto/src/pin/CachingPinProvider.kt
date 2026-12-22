package no.rosbach.pass.crypto.pin

import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Caches an accepted PIN according to [policy], asking [delegate] only on a miss.
 *
 * The cache holds its own copy of the PIN; every hit returns a fresh copy, and the cached copy is zeroed on
 * [clear], on [pinRejected], when [policy] becomes [PinCachePolicy.Never], and on expiry. Expiry is checked lazily:
 * an expired PIN stays in memory until the next [isCached], [requestPin] or [clear], so callers that want it gone
 * promptly should call [isCached] or [clear] on a schedule.
 *
 * [PinCachePolicy.IdleTimeout] expires when either the monotonic [timeSource] or the wall-clock [clock] has advanced
 * by at least the idle duration since the last store or hit. The wall clock covers time the computer spent
 * suspended, which the JVM's monotonic clock excludes.
 *
 * A PIN from [delegate] is cached only once [pinAccepted] reports that the card accepted it, and only if neither
 * [clear] nor [pinRejected] has run since the latest [requestPin]. Because [pinAccepted] carries no request identity,
 * overlapping card sessions must be serialized by the caller. [clear], [isCached] and [policy] may be used from any
 * thread at any time.
 *
 * There is one slot, shared by both [PinPurpose]s, since on the OpenPGP card both verify PW1 in mode 0x82.
 */
class CachingPinProvider(
    private val delegate: PinProvider,
    policy: PinCachePolicy,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val clock: Clock = Clock.System,
) : PinProvider {
    private class Slot(val pin: CharArray, var mark: TimeMark, var at: Instant)

    private val lock = Any()

    // All fields below are guarded by [lock].
    private var slot: Slot? = null
    private var generation = 0L
    private var requestedGeneration: Long? = null

    var policy: PinCachePolicy = policy
        get() = synchronized(lock) { field }
        set(value) {
            synchronized(lock) {
                field = value
                if (value == PinCachePolicy.Never) clearLocked()
            }
        }

    /** `true` when a request would be answered from the cache right now. */
    val isCached: Boolean
        get() = synchronized(lock) { liveSlotLocked() != null }

    /** The cached array itself, for tests that check zeroing. */
    internal val cachedPinForTest: CharArray?
        get() = synchronized(lock) { slot?.pin }

    override suspend fun requestPin(request: PinRequest): CharArray? {
        synchronized(lock) {
            requestedGeneration = generation
            val hit = liveSlotLocked()
            if (hit != null) {
                hit.mark = timeSource.markNow()
                hit.at = clock.now()
                return hit.pin.copyOf()
            }
        }
        return delegate.requestPin(request)
    }

    override fun pinAccepted(pin: CharArray) {
        synchronized(lock) {
            if (policy != PinCachePolicy.Never && requestedGeneration == generation) {
                val previous = slot
                slot = Slot(pin.copyOf(), timeSource.markNow(), clock.now())
                previous?.pin?.fill(ZERO)
            }
        }
        delegate.pinAccepted(pin)
    }

    override fun pinRejected() {
        clear()
        delegate.pinRejected()
    }

    /** Drops the cached PIN, zeroing the cached copy, and keeps an in-flight request from caching its PIN. */
    fun clear() {
        synchronized(lock) { clearLocked() }
    }

    private fun clearLocked() {
        generation++
        dropSlotLocked()
    }

    private fun dropSlotLocked() {
        slot?.pin?.fill(ZERO)
        slot = null
    }

    /** The slot if it is still valid under [policy]; drops an expired one. */
    private fun liveSlotLocked(): Slot? {
        val s = slot ?: return null
        val expired = when (val p = policy) {
            is PinCachePolicy.IdleTimeout ->
                s.mark.elapsedNow() >= p.idle || clock.now() - s.at >= p.idle
            PinCachePolicy.UntilCleared -> false
            PinCachePolicy.Never -> true
        }
        if (expired) {
            dropSlotLocked()
            return null
        }
        return s
    }

    private companion object {
        const val ZERO = '\u0000'
    }
}
