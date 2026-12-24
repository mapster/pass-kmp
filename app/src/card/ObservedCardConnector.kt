package no.rosbach.pass.app.card

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.map
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.crypto.card.CardTransport
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Opens cards with [delegate] and tells when one is in use. Connections must come one at a time, as they do from a
 * `CardSession`. [onClosed] is called after each connection is closed, on the thread that closed it.
 */
class ObservedCardConnector(
    private val delegate: CardConnector,
    private val clock: Clock,
    private val onClosed: () -> Unit = {},
) : CardConnector {
    private val since = MutableStateFlow<Instant?>(null)

    /** When the open connection was made, or null when there is none. */
    val busySince: StateFlow<Instant?> = since.asStateFlow()

    override fun open(): Outcome<CardTransport, CardUnavailable> = delegate.open().map { transport ->
        since.value = clock.now()
        ObservedTransport(transport)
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
