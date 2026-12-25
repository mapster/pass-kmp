package no.rosbach.pass.crypto

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardFailure
import no.rosbach.pass.core.errors.CardIoError
import no.rosbach.pass.core.errors.CardStatusError
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.MalformedCardData
import no.rosbach.pass.core.errors.NoMatchingKey
import no.rosbach.pass.core.errors.PinBlocked
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.PinKdfUnsupported
import no.rosbach.pass.core.errors.PinTooLong
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.crypto.card.CardInfo
import no.rosbach.pass.crypto.card.OpenPgpCard
import no.rosbach.pass.crypto.card.PinReference
import no.rosbach.pass.crypto.card.utf8Size
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinProvider
import no.rosbach.pass.crypto.pin.PinPurpose
import no.rosbach.pass.crypto.pin.PinRequest

/**
 * Runs operations on the card, PIN-verified or not. Calls are serialized from PIN request to close, both because there
 * is one card and because a caching [pinProvider] relies on it.
 */
class CardSession(private val connector: CardConnector, private val pinProvider: PinProvider) {
    private val mutex = Mutex()

    /** The card's PIN retry counter as last reported. Null when unknown, as after an accepted PIN, which resets it. */
    @Volatile
    var lastKnownRetriesLeft: Int? = null
        private set

    /**
     * Asks for the PIN, opens the card, verifies the PIN and runs [block] on [Dispatchers.IO]. The PIN comes first so
     * that a phone can prompt before the card is tapped. An empty PIN counts as cancelled.
     *
     * One of the card's keys must be in [acceptKeyIds]: for [PinPurpose.DECRYPT] its decryption key, and for
     * [PinPurpose.AUTHENTICATE] its authentication key. An empty set or the ID 0 (a hidden recipient) accepts any
     * card.
     *
     * With [cachedOnly] the user is never asked: when no PIN is cached at that moment, the result is
     * [PinEntryCancelled]. It still waits for a session that is running, which may be asking for the PIN itself.
     *
     * The provider is told to drop the PIN when the card answers VERIFY with any error, or reports that the PIN is
     * blocked, so a stale cached PIN costs at most one attempt. A PIN that can't be right, because it is too long or
     * the card wants it hashed, is never sent.
     *
     * A PIN that was remembered from another card isn't sent either, see [PinProvider.mayUseFor]. The card is then
     * closed and the user asked once more, while other sessions still wait. With [cachedOnly] the result is
     * [PinEntryCancelled] instead.
     *
     * The errors here are about reaching and unlocking the card. A [block] that can fail returns its own [Outcome],
     * which is passed on as the value.
     *
     * The PIN is zeroed and the card closed however this ends. [block] must not keep the card, or start another
     * session.
     */
    suspend fun <R> withUnlockedCard(
        acceptKeyIds: Set<Long>,
        purpose: PinPurpose,
        cachedOnly: Boolean = false,
        block: (OpenPgpCard, CardInfo) -> R,
    ): Outcome<R, CardFailure> = mutex.withLock {
        repeat(if (cachedOnly) 1 else 2) {
            val pin = pinProvider.requestPin(PinRequest(purpose, lastKnownRetriesLeft, cachedOnly))
                ?: return PinEntryCancelled.err()
            val outcome = pin.use {
                if (pin.chars.isEmpty()) return PinEntryCancelled.err()
                if (pin.chars.utf8Size() > OpenPgpCard.MAX_PIN_BYTES) return PinTooLong.err()
                withContext(Dispatchers.IO) { unlockAndRun(pin, acceptKeyIds, purpose, block) }
            }
            if (outcome != null) return outcome
        }
        PinEntryCancelled.err()
    }

    /**
     * Opens whatever card is present and runs [block] on [Dispatchers.IO], without asking for the PIN. [block] can
     * read what the card tells anyone, and [lock][OpenPgpCard.lock] the card, but can't rely on the PIN being verified.
     * Otherwise like [withUnlockedCard].
     */
    suspend fun <R> withCard(block: (OpenPgpCard, CardInfo) -> R): Outcome<R, CardIoError> = mutex.withLock {
        withContext(Dispatchers.IO) { openAndRun(block) }
    }

    /** Waits until the sessions that were asked for before this are over. Doesn't use the card. */
    suspend fun awaitFree() = mutex.withLock {}

    private fun <R> openAndRun(block: (OpenPgpCard, CardInfo) -> R): Outcome<R, CardIoError> =
        connector.open().ifError { return it.err() }.use { transport ->
            val card = OpenPgpCard(transport)
            card.select().ifError { return it.err() }
            val info = card.info().ifError { return it.err() }
            block(card, info).ok()
        }

    /** Null when [pin] was remembered from another card than the one that is there, which hasn't got it then. */
    private fun <R> unlockAndRun(
        pin: Pin,
        acceptKeyIds: Set<Long>,
        purpose: PinPurpose,
        block: (OpenPgpCard, CardInfo) -> R,
    ): Outcome<R, CardFailure>? = connector.open().ifError { return it.err() }.use { transport ->
        val card = OpenPgpCard(transport)
        card.select().ifError { return it.err() }
        val info = card.info().ifError { return it.err() }
        lastKnownRetriesLeft = info.userPinRetriesLeft

        val cardKeyId = when (purpose) {
            PinPurpose.DECRYPT -> info.decryptionKeyId
            PinPurpose.AUTHENTICATE -> info.authenticationKeyId
        }
        val anyCard = acceptKeyIds.isEmpty() || WILDCARD_KEY_ID in acceptKeyIds
        if (!anyCard && cardKeyId !in acceptKeyIds) {
            return NoMatchingKey(acceptKeyIds.map(::keyIdHex), cardKeyId?.let(::keyIdHex)).err()
        }
        if (info.userPinRetriesLeft == 0) {
            pinProvider.pinRejected()
            return PinBlocked.err()
        }
        if (card.usesPinKdf().ifError { return it.err() }) return PinKdfUnsupported.err()
        if (!pinProvider.mayUseFor(info.serial)) return null

        card.verifyPin(pin, PinReference.USER).ifError { error ->
            when (error) {
                is WrongPin -> rejected(retriesLeft = error.retriesLeft)
                PinBlocked -> rejected(retriesLeft = 0)
                is CardStatusError -> rejected(retriesLeft = null)
                // The card didn't judge the PIN.
                is CardUnavailable, is MalformedCardData, is NoMatchingKey,
                PinEntryCancelled, PinTooLong, PinKdfUnsupported,
                -> Unit
            }
            return error.err()
        }
        lastKnownRetriesLeft = null
        pinProvider.pinAccepted(pin, info.serial)

        block(card, info).ok()
    }

    private fun rejected(retriesLeft: Int?) {
        lastKnownRetriesLeft = retriesLeft
        pinProvider.pinRejected()
    }
}

/** The key ID of a hidden recipient, as written by `gpg --throw-keyids`. */
internal const val WILDCARD_KEY_ID = 0L

private fun keyIdHex(keyId: Long): String = keyId.toHexString(HexFormat.UpperCase)
