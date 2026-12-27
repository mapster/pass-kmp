package no.rosbach.pass.app.card

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.core.ok
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.crypto.card.CardTap
import no.rosbach.pass.crypto.card.CardTransport
import no.rosbach.pass.crypto.card.ResponseApdu

/**
 * The card that is at the phone now, if any. Follows what comes and goes, on any thread.
 *
 * There can be several, such as a key in the USB port and another that is held to the phone. The one that came last is
 * used, or if that can't be connected to, the one before it.
 *
 * Android doesn't say when an NFC card leaves. So one can be here that is long gone. That is found out when it is
 * opened, and it isn't tried again.
 *
 * What can be connected to is used, whatever it is. So a bank card that is held to the phone hides a YubiKey in the USB
 * port, until it is found to be gone.
 */
class CardSlot : CardConnector, CardTap {
    /** One arrival. The same card is another one when it comes again. */
    private class Arrival(val id: Any, val connect: () -> Outcome<CardTransport, CardUnavailable>)

    /** The last one that came is at the end. */
    private val arrivals = MutableStateFlow<List<Arrival>>(emptyList())

    override val tap: CardTap get() = this

    /**
     * [connect] is called for each [open]. The card stays until [removed], until another one arrives with the same
     * [id], or until a connect or a command says that it is gone.
     */
    fun arrived(id: Any, connect: () -> Outcome<CardTransport, CardUnavailable>) {
        setSilent(id, null)
        val arrival = Arrival(id, connect)
        arrivals.update { all -> all.filter { it.id != id } + arrival }
    }

    /** What has the card open already isn't told. */
    fun removed(id: Any) {
        setSilent(id, null)
        takeOut(id)
    }

    /** For a card that is still there, but that isn't worth trying. It is a [trouble] until [removed] or [arrived]. */
    fun notAnswering(id: Any) = keepOut(id, CardUnavailableReason.NOT_ANSWERING)

    /** As [notAnswering], for one that is going to be tried again, by whoever calls this. */
    fun tryingAgain(id: Any) = keepOut(id, CardUnavailableReason.TRYING_AGAIN)

    private fun keepOut(id: Any, why: CardUnavailableReason) {
        takeOut(id)
        setSilent(id, why)
    }

    private fun takeOut(id: Any) = arrivals.update { all -> all.filter { it.id != id } }

    /** The cards that are [notAnswering] or [tryingAgain]. Also guards that [trouble] follows them. */
    private val silent = mutableMapOf<Any, CardUnavailableReason>()
    private val mutableTrouble = MutableStateFlow<CardUnavailable?>(null)

    override val trouble: StateFlow<CardUnavailable?> = mutableTrouble.asStateFlow()

    /** [why] is null for one that isn't. What the user has to do something about comes first. */
    private fun setSilent(id: Any, why: CardUnavailableReason?) = synchronized(silent) {
        val _ = if (why != null) silent.put(id, why) else silent.remove(id)
        val worst = silent.values.minByOrNull { if (it == CardUnavailableReason.NOT_ANSWERING) 0 else 1 }
        mutableTrouble.value = worst?.let(::CardUnavailable)
    }

    override suspend fun await() {
        val _ = arrivals.first { it.isNotEmpty() }
    }

    /**
     * A card that has gone before anyone used it is `NO_CARD`, and not `REMOVED`: the user may have taken it away long
     * ago, and shouldn't be told to hold it for longer.
     */
    override fun open(): Outcome<CardTransport, CardUnavailable> {
        var failure = CardUnavailable(CardUnavailableReason.NO_CARD)
        for (arrival in arrivals.value.asReversed()) {
            val error = when (val opened = arrival.connect()) {
                is Outcome.Ok -> return Connection(arrival, opened.value).ok()
                is Outcome.Err -> opened.error
            }
            if (error.isGone()) forget(arrival)
            else if (failure.reason == CardUnavailableReason.NO_CARD) failure = error
        }
        return failure.err()
    }

    /** Leaves one alone that came later with the same id. */
    private fun forget(arrival: Arrival) = arrivals.update { it - arrival }

    private inner class Connection(
        private val arrival: Arrival,
        private val transport: CardTransport,
    ) : CardTransport by transport {
        override fun transmit(apdu: ByteArray): Outcome<ResponseApdu, CardUnavailable> =
            transport.transmit(apdu).also { if (it is Outcome.Err && it.error.isGone()) forget(arrival) }
    }
}

/** Whether the card isn't there any more, as far as a connection can tell. */
internal fun CardUnavailable.isGone(): Boolean = when (reason) {
    CardUnavailableReason.REMOVED, CardUnavailableReason.NO_CARD -> true
    CardUnavailableReason.NO_SERVICE,
    CardUnavailableReason.NO_READER,
    CardUnavailableReason.HELD_BY_OTHER_PROCESS,
    CardUnavailableReason.NOT_OPENPGP,
    CardUnavailableReason.NOT_ANSWERING,
    CardUnavailableReason.TRYING_AGAIN,
    CardUnavailableReason.SHORT_COMMANDS_ONLY,
    -> false
}
