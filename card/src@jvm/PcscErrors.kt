package no.rosbach.pass.card

import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import javax.smartcardio.CardException

/**
 * Translates a PC/SC failure. The JDK's `PCSCException` is internal, so its code is only available as a name in the
 * message of [e] or one of its causes. An unknown code is `NO_CARD`.
 */
internal fun mapPcscFailure(e: CardException): CardUnavailable {
    val messages = generateSequence<Throwable>(e) { it.cause }.mapNotNull { it.message }.toList()
    fun has(vararg codes: String) = messages.any { message -> codes.any { it in message } }
    return CardUnavailable(
        when {
            has("SCARD_E_SHARING_VIOLATION") -> CardUnavailableReason.HELD_BY_OTHER_PROCESS
            has("SCARD_E_NO_SERVICE", "SCARD_E_SERVICE_STOPPED") -> CardUnavailableReason.NO_SERVICE
            has("SCARD_E_NO_READERS_AVAILABLE") -> CardUnavailableReason.NO_READER
            // Unplugging a USB YubiKey removes its reader too.
            has("SCARD_W_REMOVED_CARD", "SCARD_E_NO_SMARTCARD", "SCARD_W_RESET_CARD", "SCARD_E_READER_UNAVAILABLE") ->
                CardUnavailableReason.REMOVED
            else -> CardUnavailableReason.NO_CARD
        },
    )
}
