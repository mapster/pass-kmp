package no.rosbach.pass.card

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardStatusError
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.core.errors.MalformedCardData
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.crypto.card.CardTransport
import no.rosbach.pass.crypto.card.OpenPgpCard
import no.rosbach.pass.crypto.card.ResponseApdu
import java.security.NoSuchAlgorithmException
import javax.smartcardio.Card
import javax.smartcardio.CardException
import javax.smartcardio.CardTerminal
import javax.smartcardio.CommandAPDU
import javax.smartcardio.TerminalFactory

/**
 * Connects to the first OpenPGP card in a PC/SC reader. The connection is shared, so other programs that also share
 * the card can keep using it.
 *
 * [factory] is called on each [open]. A [NoSuchAlgorithmException] from it means PC/SC is unavailable (`NO_SERVICE`).
 */
class PcscCardConnector(
    private val factory: () -> TerminalFactory = { pcscFactory() },
) : CardConnector {

    /**
     * When no card can be opened, a failure to reach one (such as `HELD_BY_OTHER_PROCESS`) is returned rather than
     * `NOT_OPENPGP`, since that card may be the right one.
     */
    override fun open(): Outcome<CardTransport, CardUnavailable> {
        val occupied = occupiedTerminals().ifError { return it.err() }
        var failure: CardUnavailable? = null
        for (terminal in occupied) {
            val error = when (val opened = openTerminal(terminal)) {
                is Outcome.Ok -> return opened
                is Outcome.Err -> opened.error
            }
            if (failure == null && error.reason != CardUnavailableReason.NOT_OPENPGP) failure = error
        }
        return (failure ?: CardUnavailable(CardUnavailableReason.NOT_OPENPGP)).err()
    }

    /** The terminals with a card present; never empty. */
    private fun occupiedTerminals(): Outcome<List<CardTerminal>, CardUnavailable> {
        val factory = try {
            factory()
        } catch (_: NoSuchAlgorithmException) {
            return CardUnavailable(CardUnavailableReason.NO_SERVICE).err()
        }
        return try {
            val terminals = factory.terminals().list()
            val occupied = terminals.filter { it.isCardPresent }
            when {
                terminals.isEmpty() -> CardUnavailable(CardUnavailableReason.NO_READER).err()
                occupied.isEmpty() -> CardUnavailable(CardUnavailableReason.NO_CARD).err()
                else -> occupied.ok()
            }
        } catch (e: CardException) {
            mapPcscFailure(e).err()
        }
    }

    /** Connects to the card in [terminal] if it has the OpenPGP application, and releases it otherwise. */
    private fun openTerminal(terminal: CardTerminal): Outcome<CardTransport, CardUnavailable> {
        val card = try {
            terminal.connect("*")
        } catch (e: CardException) {
            return mapPcscFailure(e).err()
        }
        val transport = PcscCardTransport(card)
        OpenPgpCard(transport).select().ifError { error ->
            transport.close()
            return when (error) {
                is CardUnavailable -> error
                is CardStatusError, is MalformedCardData -> CardUnavailable(CardUnavailableReason.NOT_OPENPGP)
            }.err()
        }
        return transport.ok()
    }
}

/**
 * Returns [default] unless it is the JDK's `None` factory, which never has terminals. The JDK picks its default once per
 * process and falls back to `None` when PC/SC can't start, so [create] tries again, in case the service has started.
 *
 * @throws NoSuchAlgorithmException when PC/SC still can't start
 */
internal fun pcscFactory(
    default: TerminalFactory = TerminalFactory.getDefault(),
    create: () -> TerminalFactory = { TerminalFactory.getInstance("PC/SC", null) },
): TerminalFactory = if (default.type == "None") create() else default

private class PcscCardTransport(private val card: Card) : CardTransport {
    override fun transmit(apdu: ByteArray): Outcome<ResponseApdu, CardUnavailable> = try {
        val response = card.basicChannel.transmit(CommandAPDU(apdu))
        ResponseApdu(response.data, response.sw).ok()
    } catch (e: CardException) {
        mapPcscFailure(e).err()
    }

    private var isResetWanted = false

    override fun resetOnClose() {
        isResetWanted = true
    }

    override fun close() {
        try {
            card.disconnect(isResetWanted)
        } catch (_: CardException) {
            // The card or reader is already gone, so there is nothing left to release.
        }
    }
}
