package no.rosbach.pass.crypto

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.DecryptError
import no.rosbach.pass.core.errors.NoMatchingKey
import no.rosbach.pass.core.errors.PinBlocked
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.onError
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.crypto.card.CardInfo
import no.rosbach.pass.crypto.card.OpenPgpCard
import no.rosbach.pass.crypto.card.PinReference
import no.rosbach.pass.crypto.pin.PinProvider
import no.rosbach.pass.crypto.pin.PinPurpose
import no.rosbach.pass.crypto.pin.PinRequest

/**
 * Runs operations on a PIN-verified card. Calls are serialized from PIN request to close, both because there is one
 * card and because a caching [pinProvider] relies on it.
 */
class CardSession(private val connector: CardConnector, private val pinProvider: PinProvider) {
    private val mutex = Mutex()

    /** The card's PIN retry counter as last reported. Null when unknown, as after an accepted PIN, which resets it. */
    @Volatile
    private var lastKnownRetriesLeft: Int? = null

    /**
     * Asks for the PIN, opens the card, verifies the PIN and runs [block] on [Dispatchers.IO]. The PIN comes first so
     * that a phone can prompt before the card is tapped. The card must hold a decryption key in [acceptKeyIds]; an
     * empty set or the ID 0 (a hidden recipient) accepts any card. An empty PIN counts as cancelled.
     *
     * The PIN is zeroed and the card closed however this ends. [block] must not keep the card, or start another
     * session.
     */
    suspend fun <T> withUnlockedCard(
        acceptKeyIds: Set<Long>,
        purpose: PinPurpose,
        block: (OpenPgpCard, CardInfo) -> Outcome<T, DecryptError>,
    ): Outcome<T, DecryptError> = mutex.withLock {
        val pin = pinProvider.requestPin(PinRequest(purpose, lastKnownRetriesLeft)) ?: return PinEntryCancelled.err()
        try {
            if (pin.isEmpty()) return PinEntryCancelled.err()
            withContext(Dispatchers.IO) { unlockAndRun(pin, acceptKeyIds, block) }
        } finally {
            pin.fill('\u0000')
        }
    }

    private fun <T> unlockAndRun(
        pin: CharArray,
        acceptKeyIds: Set<Long>,
        block: (OpenPgpCard, CardInfo) -> Outcome<T, DecryptError>,
    ): Outcome<T, DecryptError> = connector.open().ifError { return it.err() }.use { transport ->
        val card = OpenPgpCard(transport)
        card.select().ifError { return it.err() }
        val info = card.info().ifError { return it.err() }
        lastKnownRetriesLeft = info.userPinRetriesLeft

        val cardKeyId = info.decryptionKeyId
        val anyCard = acceptKeyIds.isEmpty() || WILDCARD_KEY_ID in acceptKeyIds
        if (!anyCard && cardKeyId !in acceptKeyIds) {
            return NoMatchingKey(acceptKeyIds.map(::keyIdHex), cardKeyId?.let(::keyIdHex)).err()
        }
        if (info.userPinRetriesLeft == 0) return PinBlocked.err()

        card.verifyPin(pin, PinReference.USER)
            .onError { error ->
                if (error is WrongPin) {
                    lastKnownRetriesLeft = error.retriesLeft
                    pinProvider.pinRejected()
                }
            }
            .ifError { return it.err() }
        lastKnownRetriesLeft = null
        pinProvider.pinAccepted(pin)

        block(card, info)
    }
}

/** The key ID of a hidden recipient, as written by `gpg --throw-keyids`. */
internal const val WILDCARD_KEY_ID = 0L

private fun keyIdHex(keyId: Long): String = keyId.toHexString(HexFormat.UpperCase)
