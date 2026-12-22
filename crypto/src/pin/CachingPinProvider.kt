package no.rosbach.pass.crypto.pin

import kotlin.time.TimeMark
import kotlin.time.TimeSource

/**
 * Caches an accepted PIN according to [policy], asking [delegate] only on a miss.
 *
 * The cache holds its own copy of the PIN; every hit returns a fresh copy, and the cached copy is zeroed on
 * [clear], on [pinRejected], on expiry and when [policy] becomes [PinCachePolicy.Never]. A PIN from [delegate] is
 * cached only once [pinAccepted] reports that the card accepted it. There is one slot, shared by both
 * [PinPurpose]s, since on the OpenPGP card both verify PW1 in mode 0x82.
 */
class CachingPinProvider(
    private val delegate: PinProvider,
    policy: PinCachePolicy,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) : PinProvider {
    var policy: PinCachePolicy = policy
        set(value) {
            field = value
            if (value == PinCachePolicy.Never) clear()
        }

    private var cached: CharArray? = null
    private var lastUsed: TimeMark? = null

    /** `true` when a request would be answered from the cache right now. */
    val isCached: Boolean
        get() = liveCache() != null

    /** The cached array itself, for tests that check zeroing. */
    internal val cachedPinForTest: CharArray?
        get() = cached

    override suspend fun requestPin(request: PinRequest): CharArray? {
        val hit = liveCache()
        if (hit != null) {
            lastUsed = timeSource.markNow()
            return hit.copyOf()
        }
        return delegate.requestPin(request)
    }

    override fun pinAccepted(pin: CharArray) {
        if (policy != PinCachePolicy.Never) {
            val previous = cached
            cached = pin.copyOf()
            lastUsed = timeSource.markNow()
            previous?.fill(ZERO)
        }
        delegate.pinAccepted(pin)
    }

    override fun pinRejected() {
        clear()
        delegate.pinRejected()
    }

    /** Drops the cached PIN, zeroing the cached copy. */
    fun clear() {
        cached?.fill(ZERO)
        cached = null
        lastUsed = null
    }

    /** The cached PIN if it is still valid under [policy]; clears an expired one. */
    private fun liveCache(): CharArray? {
        val pin = cached ?: return null
        val expired = when (val p = policy) {
            is PinCachePolicy.IdleTimeout -> checkNotNull(lastUsed).elapsedNow() >= p.idle
            PinCachePolicy.UntilCleared -> false
            PinCachePolicy.Never -> true
        }
        if (expired) {
            clear()
            return null
        }
        return pin
    }

    private companion object {
        const val ZERO = '\u0000'
    }
}
