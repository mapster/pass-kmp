package no.rosbach.pass.crypto.card

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.CardUnavailable

/** A card response: the data field and the status word `SW1SW2`. */
class ResponseApdu(val data: ByteArray, val sw: Int)

/** A connection to a smart card that exchanges raw APDUs. Closing it releases the card. */
interface CardTransport : AutoCloseable {
    /**
     * Sends one command APDU and returns the card's response, whatever its status word. Losing the card mid-exchange
     * returns [CardUnavailable] with `REMOVED`.
     */
    fun transmit(apdu: ByteArray): Outcome<ResponseApdu, CardUnavailable>

    /**
     * Makes [close] also reset the card, which then forgets that a PIN was verified. Other programs that share the card
     * have to start over with it.
     */
    fun resetOnClose()
}

/** Opens a [CardTransport] to the connected card. */
fun interface CardConnector {
    fun open(): Outcome<CardTransport, CardUnavailable>
}
