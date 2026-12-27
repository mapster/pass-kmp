package no.rosbach.pass.app.card

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.err
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.crypto.card.CardTap
import no.rosbach.pass.crypto.card.CardTransport
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Opens cards with [delegate] and tells when one is in use. Connections must come one at a time, as they do from a
 * `CardSession`. [onClosed] is called after each connection is closed, on the thread that closed it. [onTap] is called
 * before each wait for a tap, in the coroutine that waits. When that didn't lead to a connection, as the wait was
 * cancelled or there was no card after all, [onNoCard] is called.
 */
class ObservedCardConnector(
    private val delegate: CardConnector,
    private val clock: Clock,
    private val onTap: suspend () -> Unit = {},
    private val onNoCard: () -> Unit = {},
    private val onClosed: () -> Unit = {},
) : CardConnector {
    private val since = MutableStateFlow<Instant?>(null)

    /** When the open connection was made, or null when there is none. */
    val busySince: StateFlow<Instant?> = since.asStateFlow()

    override val tap: CardTap?
        get() {
            val tap = delegate.tap ?: return null
            return object : CardTap {
                override suspend fun await() {
                    onTap()
                    try {
                        tap.await()
                    } catch (e: CancellationException) {
                        onNoCard()
                        throw e
                    }
                }

                override val trouble get() = tap.trouble
            }
        }

    override fun open(): Outcome<CardTransport, CardUnavailable> {
        val transport = delegate.open().ifError {
            onNoCard()
            return it.err()
        }
        since.value = clock.now()
        return ObservedTransport(transport).ok()
    }

    private inner class ObservedTransport(private val transport: CardTransport) : CardTransport by transport {
        private val closed = AtomicBoolean()

        /** Only the first call does anything, since another connection may be open by the next one. */
        override fun close() {
            if (!closed.compareAndSet(false, true)) return
            try {
                transport.close()
            } finally {
                since.value = null
                onClosed()
            }
        }
    }
}
