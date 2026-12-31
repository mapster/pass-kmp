package no.rosbach.pass.cardsim

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.core.ok
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.crypto.card.CardTap
import no.rosbach.pass.crypto.card.CardTransport
import no.rosbach.pass.crypto.card.ResponseApdu
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * A phone that a card is held to with [hold], and taken from with [remove]. Both can be called on any thread, also in
 * the middle of a command: a card that is gone when it should answer has done what it was told, but nobody hears of it.
 */
class ManualTap : CardConnector, CardTap {
    /** One time that something is held to the phone. [card] is null for something that is no OpenPGP card. */
    private class Hold(val card: SoftwareOpenPgpCard?)

    /** Guards the cards, which aren't for several threads. Changes of [held] are made with it. */
    private val lock = Any()
    private val held = MutableStateFlow<Hold?>(null)
    private val awaitCount = AtomicInteger()
    private val openCount = AtomicInteger()

    /** How often a card was waited for, and opened, or at least tried to be. */
    val awaits: Int get() = awaitCount.get()
    val opens: Int get() = openCount.get()

    /** Called with each command, before the card gets it, and once it has carried it out but not yet answered. */
    @Volatile
    var beforeCommand: (ByteArray) -> Unit = {}

    @Volatile
    var afterCommand: (ByteArray) -> Unit = {}

    /** Called when a connection was closed that had a card, before whoever closed it goes on. */
    @Volatile
    var afterClose: () -> Unit = {}

    override val tap: CardTap get() = this

    /** Holds [card] to the phone, in place of what is there. */
    fun hold(card: SoftwareOpenPgpCard) = replace(Hold(card))

    /** Holds something to the phone that is no OpenPGP card. */
    fun holdSomethingElse() = replace(Hold(null))

    /** Takes away what is there. The card forgets that a PIN was verified, as it has no power any more. */
    fun remove() = replace(null)

    private fun replace(next: Hold?) = synchronized(lock) {
        held.value?.card?.close()
        held.value = next
    }

    override suspend fun await() {
        awaitCount.incrementAndGet()
        val _ = held.first { it != null }
    }

    override fun open(): Outcome<CardTransport, CardUnavailable> = synchronized(lock) {
        openCount.incrementAndGet()
        val hold = held.value ?: return CardUnavailable(CardUnavailableReason.NO_CARD).err()
        val card = hold.card ?: return CardUnavailable(CardUnavailableReason.NOT_OPENPGP).err()
        card.closed = false
        Connection(hold, card).ok()
    }

    private inner class Connection(private val hold: Hold, private val card: SoftwareOpenPgpCard) : CardTransport {
        private val closed = AtomicBoolean()

        override fun transmit(apdu: ByteArray): Outcome<ResponseApdu, CardUnavailable> {
            beforeCommand(apdu)
            val response = whileHeld { card.transmit(apdu) }
            afterCommand(apdu)
            return whileHeld { response }
        }

        private fun whileHeld(
            block: () -> Outcome<ResponseApdu, CardUnavailable>,
        ): Outcome<ResponseApdu, CardUnavailable> = synchronized(lock) {
            if (held.value === hold) block() else CardUnavailable(CardUnavailableReason.REMOVED).err()
        }

        override fun resetOnClose() = synchronized(lock) { if (held.value === hold) card.resetOnClose() }

        /** Only the first call does anything, and none once the card was taken away, as it may be back by now. */
        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            val wasHeld = synchronized(lock) { (held.value === hold).also { if (it) card.close() } }
            if (wasHeld) afterClose()
        }
    }
}
