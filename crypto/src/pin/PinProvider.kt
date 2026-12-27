package no.rosbach.pass.crypto.pin

import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes

/** What the PIN will be used for. On the OpenPGP card both purposes verify PW1 in mode 0x82. */
enum class PinPurpose { DECRYPT, AUTHENTICATE }

/**
 * A request for the user PIN. [lastKnownRetriesLeft] is the card's PW1 retry counter, when known.
 *
 * With [cachedOnly] the user must not be asked: only a PIN that is already cached will do, and without one the answer
 * is `null`. It is for work in the background, which nobody expects a prompt from. Such a request doesn't count as use
 * of the PIN, so it never keeps an idle one cached for longer.
 */
data class PinRequest(val purpose: PinPurpose, val lastKnownRetriesLeft: Int?, val cachedOnly: Boolean = false)

/** Source of the user PIN, typically a UI prompt. */
interface PinProvider {
    /**
     * Returns the PIN, or `null` when the user cancelled, or would have to be asked in spite of
     * [PinRequest.cachedOnly]. The caller owns the result and closes it when done.
     */
    suspend fun requestPin(request: PinRequest): Pin?

    /**
     * Called when the card is known, before the PIN from the latest [requestPin] is sent to it. False when that was
     * remembered from another card. It isn't sent then, is forgotten, and must be asked for again.
     *
     * [serial] is the one that the card reports. A PIN that the user has just given may be used for any card.
     */
    fun mayUseFor(serial: String): Boolean = true

    /**
     * Whether the PIN from the latest [requestPin] was remembered from earlier, and not just given by the user. So it
     * is one that may have been sent already.
     */
    fun isRemembered(): Boolean = false

    /** Called only after the card with [serial] accepted [pin] (status word 9000). The caller still owns [pin]. */
    fun pinAccepted(pin: Pin, serial: String) {}

    /**
     * Called when the PIN must not be used again: the card rejected it, answered it with another error, or reports
     * that the PIN is blocked.
     */
    fun pinRejected() {}
}

/** How long [CachingPinProvider] keeps an accepted PIN. */
sealed interface PinCachePolicy {
    /** Cache until the user hasn't used the PIN for [idle]. Requests that are `cachedOnly` don't count. */
    data class IdleTimeout(val idle: Duration) : PinCachePolicy

    /** Cache until [CachingPinProvider.clear] or a rejection. */
    data object UntilCleared : PinCachePolicy

    /** Cache nothing. */
    data object Never : PinCachePolicy

    companion object {
        val DESKTOP_DEFAULT = IdleTimeout(15.minutes)
        val ANDROID_DEFAULT = UntilCleared
    }
}
