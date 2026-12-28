package no.rosbach.pass.app.card

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import no.rosbach.pass.cardsim.ManualTap
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.CardSession
import no.rosbach.pass.crypto.card.CardConnector
import no.rosbach.pass.crypto.card.CardTransport
import no.rosbach.pass.crypto.card.ResponseApdu
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinProvider
import no.rosbach.pass.crypto.pin.PinRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

class ObservedCardConnectorTest {
    private var now = Instant.fromEpochSeconds(1_800_000_000)
    private val clock = object : Clock {
        override fun now(): Instant = this@ObservedCardConnectorTest.now
    }
    private var closed = 0
    private val transport = object : CardTransport {
        override fun transmit(apdu: ByteArray) = ResponseApdu(apdu, 0x9000).ok()
        override fun resetOnClose() = Unit

        override fun close() {
            closed++
        }
    }

    @Test
    fun `busySince is when the open connection was made`() {
        val connector = ObservedCardConnector({ transport.ok() }, clock)
        assertNull(connector.busySince.value)

        val connection = connector.open().throwIfError()
        val opened = now
        now += 5.seconds
        assertEquals(opened, connector.busySince.value)
        assertEquals(0x9000, connection.transmit(byteArrayOf(1)).throwIfError().sw)

        connection.close()
        assertNull(connector.busySince.value)
        assertEquals(1, closed)
    }

    @Test
    fun `closing a connection again doesn't touch the next one`() {
        var afterClose = 0
        val connector = ObservedCardConnector({ transport.ok() }, clock) { afterClose++ }
        val first = connector.open().throwIfError()
        first.close()
        val second = connector.open().throwIfError()

        first.close()

        assertEquals(now, connector.busySince.value)
        assertEquals(1, closed)
        assertEquals(1, afterClose)
        second.close()
        assertNull(connector.busySince.value)
        assertEquals(2, afterClose)
    }

    @Test
    fun `a card that can't be opened is never busy`() {
        val noCard = CardUnavailable(CardUnavailableReason.NO_CARD).err()
        val connector = ObservedCardConnector(CardConnector { noCard }, clock)

        assertEquals(noCard, connector.open())
        assertNull(connector.busySince.value)
    }

    private val nobody = object : PinProvider {
        override suspend fun requestPin(request: PinRequest): Pin? = null
    }

    @Test
    fun `it tells when what a card was waited for is over, however that ends`() = runBlocking {
        var over = 0
        val phone = ManualTap()
        val connector = ObservedCardConnector(phone, clock, onOver = { over++ })
        val session = CardSession(connector, nobody)
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) {
            val _ = session.withBroughtCard { _, _ -> }
        }
        assertEquals(0, over)
        waiting.cancelAndJoin()
        assertEquals(1, over)

        val broken = object : CardConnector by phone {
            override fun open() = CardUnavailable(CardUnavailableReason.NO_SERVICE).err()
        }
        phone.holdSomethingElse()
        val failing = CardSession(ObservedCardConnector(broken, clock, onOver = { over++ }), nobody)
        assertIs<Outcome.Err<*>>(failing.withBroughtCard { _, _ -> })
        assertEquals(2, over)
    }
}
