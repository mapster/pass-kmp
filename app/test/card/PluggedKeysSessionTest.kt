package no.rosbach.pass.app.card

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.app.Settings
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardFailure
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason.NOT_ANSWERING
import no.rosbach.pass.core.errors.CardUnavailableReason.REMOVED
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.ok
import no.rosbach.pass.crypto.CardWanted
import no.rosbach.pass.crypto.card.CardTransport
import no.rosbach.pass.crypto.card.ResponseApdu
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinPurpose
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** The whole way from a key in the USB port to the session, when an answer is lost and the key stays plugged in. */
class PluggedKeysSessionTest {
    private val card = SoftwareOpenPgpCard(TestKeys.rsa(bits = 1024))

    /** How many more answers to a PIN are lost. The card has got the PIN then. */
    @Volatile
    private var losses = 0

    private val port = object : UsbPort<String> {
        @Volatile
        var attached = listOf("1")
        override fun attached() = attached
        override fun mayUse(key: String) = true
        override fun ask(key: String) = Unit
        override fun connect(key: String): Outcome<CardTransport, CardUnavailable> {
            card.closed = false
            return object : CardTransport by card {
                override fun transmit(apdu: ByteArray): Outcome<ResponseApdu, CardUnavailable> {
                    val answer = card.transmit(apdu)
                    if (!apdu.isVerify() || losses == 0) return answer
                    losses--
                    return CardUnavailable(REMOVED).err()
                }
            }.ok()
        }
    }

    private fun ByteArray.isVerify() = size > 5 && this[1] == 0x20.toByte() && this[2] == 0.toByte()
    private fun pinsSent() = card.transmitted.count { it.isVerify() }

    /** Uses the card with [pin], which is asked for once, while [during] runs. */
    private fun use(pin: String, during: suspend (CardAccess, PluggedKeys<String>) -> Unit = { _, _ -> }) =
        runBlocking {
            withTimeout(20.seconds) {
                val slot = CardSlot()
                val keys = PluggedKeys(slot, port, mutableSetOf(), this)
                keys.look()
                val access = CardAccess(slot, MutableStateFlow(Settings()), CoroutineScope(coroutineContext))
                val answering = launch { access.prompt.first { it != null }!!.submit(Pin(pin.toCharArray())) }
                val result = async<Outcome<String, CardFailure>> {
                    access.session.withUnlockedCard(emptySet(), PinPurpose.DECRYPT) { _, info -> info.serial }
                }
                during(access, keys)
                val outcome = result.await()
                answering.join()
                keys.stop()
                for (job in coroutineContext[kotlinx.coroutines.Job]!!.children) job.cancelAndJoin()
                outcome
            }
        }

    @Test
    fun `a right PIN whose answer was lost works at the next try, without the user`() {
        losses = 1
        assertEquals(card.serial.ok(), use("123456"))
        assertEquals(2, pinsSent())
    }

    @Test
    fun `a wrong PIN whose answer was lost isn't sent again`() {
        losses = 1
        assertEquals(WrongPin(2).err(), use("654321"))
        assertEquals(1, pinsSent())
        assertEquals(2, card.userPinRetriesLeft)
    }

    @Test
    fun `a key that never answers is given up, and used when it is plugged in again`() {
        losses = 4
        val outcome = use("123456") { access, keys ->
            val _ = access.wanted.first { it == CardWanted(CardUnavailable(NOT_ANSWERING)) }
            assertEquals(4, pinsSent())
            delay(1.seconds)
            assertEquals(4, pinsSent())
            port.attached = emptyList()
            keys.look()
            port.attached = listOf("2")
            keys.look()
        }
        assertEquals(card.serial.ok(), outcome)
    }
}
