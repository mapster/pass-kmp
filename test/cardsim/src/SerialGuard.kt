package no.rosbach.pass.cardsim

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.map
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.crypto.card.CardTap
import no.rosbach.pass.crypto.card.CardTransport
import no.rosbach.pass.crypto.card.OpenPgpCard

/**
 * Opens cards with [connector] for the hardware tests, but only the test card, which has this [serial]: 8 hex digits,
 * as `gpg --card-status` prints it. For any other card it calls [refuse], which throws to end the test, so that no PIN
 * or ciphertext is sent to someone's real key. Every connection is checked, since the card may be swapped between two
 * of them.
 */
class SerialGuard(
    private val connector: CardConnector,
    private val serial: String,
    private val refuse: () -> Nothing,
) : CardConnector {
    override val tap: CardTap? get() = connector.tap

    override fun open(): Outcome<CardTransport, CardUnavailable> = connector.open().map { transport ->
        var accepted = false
        try {
            val card = OpenPgpCard(transport)
            card.select().throwIfError()
            if (card.info().throwIfError().serial != serial) refuse()
            accepted = true
            transport
        } finally {
            if (!accepted) transport.close()
        }
    }
}
