package no.rosbach.pass.crypto.pin

import kotlin.time.Clock
import kotlin.time.Instant
import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Caches an accepted PIN according to [policy], asking [delegate] only on a miss. A [PinRequest.cachedOnly] request
 * that misses is answered with `null` instead, whether the PIN was never there, was cleared or has just expired.
 *
 * The cache holds its own copy of the PIN; every hit returns a fresh copy, and the cached copy is zeroed on
 * [clear], on [pinRejected], when [policy] becomes [PinCachePolicy.Never], and on expiry. Expiry is checked lazily:
 * an expired PIN stays in memory until the next [isCached], [requestPin] or [clear], or until [policy] is set, so
 * callers that want it gone promptly should call [isCached] or [clear] on a schedule. A new [policy] is only for a PIN
 * whose time isn't over by the old one, so a longer limit never brings back one that has expired.
 *
 * [PinCachePolicy.IdleTimeout] expires when either the monotonic [timeSource] or the wall-clock [clock] has advanced
 * by at least the idle duration since the last store or hit. The wall clock covers time the computer spent
 * suspended, which the JVM's monotonic clock excludes. Only the user's own use counts: a [PinRequest.cachedOnly]
 * request, and the [pinAccepted] after it, leave the idle time running.
 *
 * [onExpired] is called once for each PIN that expired, when that is noticed, and never for one that was cleared or
 * rejected. It runs on the thread that noticed, possibly within a card session, so it must not wait for one.
 *
 * A PIN from [delegate] is cached only once [pinAccepted] reports that the card accepted it, and only if neither
 * [clear] nor [pinRejected] has run since the latest [requestPin]. Nor is a cached PIN cached again if it expired while
 * it was in use. Because [pinAccepted] carries no request identity, overlapping card sessions must be serialized by
 * the caller. [clear], [isCached] and [policy] may be used from any thread at any time.
 *
 * A cached PIN is only for the card that accepted it, which is known by its serial: [mayUseFor] wipes it when another
 * card is there. A card without a serial, which reports only zeros, can't be told from others, so its PIN isn't cached.
 *
 * There is one slot, shared by both [PinPurpose]s, since on the OpenPGP card both verify PW1 in mode 0x82.
 */
class CachingPinProvider(
    private val delegate: PinProvider,
    policy: PinCachePolicy,
    private val timeSource: TimeSource = TimeSource.Monotonic,
    private val clock: Clock = Clock.System,
    private val onExpired: () -> Unit = {},
) : PinProvider {
    private class Slot(val pin: Pin, val serial: String, var mark: TimeMark, var at: Instant)

    private val lock = Any()

    // All fields below are guarded by [lock].
    private var slot: Slot? = null
    private var generation = 0L

    /** The [generation] of the latest request, or null when that was `cachedOnly`, and so never fills the cache. */
    private var requestedGeneration: Long? = null

    /** The card that accepted the PIN which answered the latest request, or null when that wasn't a cached one. */
    private var requestedSerial: String? = null
    private var expiryToReport = false

    var policy: PinCachePolicy = policy
        get() = synchronized(lock) { field }
        set(value) {
            lockedReportingExpiry {
                // By the old one, which held until now.
                val _ = liveSlotLocked()
                field = value
                if (value == PinCachePolicy.Never) clearLocked()
            }
        }

    /** `true` when a request would be answered from the cache right now. */
    val isCached: Boolean
        get() = lockedReportingExpiry { liveSlotLocked() != null }

    /** The cached PIN itself, not a copy, for tests that check zeroing. */
    internal val cachedPinForTest: Pin?
        get() = synchronized(lock) { slot?.pin }

    override suspend fun requestPin(request: PinRequest): Pin? {
        val cached = lockedReportingExpiry {
            val hit = liveSlotLocked()
            // After the lookup, since finding an expired PIN starts a new generation.
            requestedGeneration = generation.takeUnless { request.cachedOnly }
            requestedSerial = hit?.serial
            if (hit != null && !request.cachedOnly) {
                hit.mark = timeSource.markNow()
                hit.at = clock.now()
            }
            hit?.pin?.copy()
        }
        if (cached != null || request.cachedOnly) return cached
        return delegate.requestPin(request)
    }

    override fun mayUseFor(serial: String): Boolean {
        synchronized(lock) {
            val acceptedBy = requestedSerial
            if (acceptedBy != null) {
                if (acceptedBy == serial) return true
                clearLocked()
                return false
            }
        }
        return delegate.mayUseFor(serial)
    }

    override fun isRemembered(): Boolean =
        synchronized(lock) { requestedSerial != null } || delegate.isRemembered()

    override fun pinAccepted(pin: Pin, serial: String) {
        lockedReportingExpiry {
            // Drops a PIN that expired while it was in use, which keeps it from being cached again.
            val previous = liveSlotLocked()
            if (policy != PinCachePolicy.Never && requestedGeneration == generation && isSerial(serial)) {
                slot = Slot(pin.copy(), serial, timeSource.markNow(), clock.now())
                previous?.pin?.close()
            }
        }
        delegate.pinAccepted(pin, serial)
    }

    private fun isSerial(serial: String) = serial.any { it != '0' && !it.isWhitespace() }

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
        slot?.pin?.close()
        slot = null
    }

    /** Runs [block] with [lock] held, and then, without it, calls [onExpired] if [block] dropped an expired PIN. */
    private inline fun <T> lockedReportingExpiry(block: () -> T): T {
        var expired = false
        val result = synchronized(lock) {
            block().also {
                expired = expiryToReport
                expiryToReport = false
            }
        }
        if (expired) onExpired()
        return result
    }

    /** The slot if it is still valid under [policy]; drops an expired one. Call it in [lockedReportingExpiry]. */
    private fun liveSlotLocked(): Slot? {
        val s = slot ?: return null
        val expired = when (val p = policy) {
            is PinCachePolicy.IdleTimeout ->
                s.mark.elapsedNow() >= p.idle || clock.now() - s.at >= p.idle
            PinCachePolicy.UntilCleared -> false
            PinCachePolicy.Never -> true
        }
        if (expired) {
            clearLocked()
            expiryToReport = true
            return null
        }
        return s
    }
}
