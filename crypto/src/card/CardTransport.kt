package no.rosbach.pass.crypto.card

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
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

    /** How the user brings the card, or null when it is just there or not, as with a reader. */
    val tap: CardTap? get() = null
}

/**
 * A card that is held to the phone, or plugged in, when it is asked for. [await] is called before each
 * [open][CardConnector.open] that the user waits for.
 */
interface CardTap {
    /**
     * Returns when [CardConnector.open] is worth trying (again): at once if a card is there, but not for one that is
     * known to be gone. It is cancelled when nobody wants the card any more.
     */
    suspend fun await()

    /**
     * That what [await] was called for is over, with or without a card: also when nobody wanted it any more after that
     * had returned, so that it was never opened. Before anything else asks for a card.
     */
    fun over() {}

    /**
     * What is wrong with a card that is there, but that [await] doesn't return for. The user is told that while they
     * are waited for. Null when nothing is, as always where that can't be known.
     */
    val trouble: StateFlow<CardUnavailable?> get() = NO_TROUBLE
}

private val NO_TROUBLE: StateFlow<CardUnavailable?> = MutableStateFlow(null)
