package no.rosbach.pass.app.card

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.withTimeoutOrNull
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason.NOT_ANSWERING
import no.rosbach.pass.core.errors.CardUnavailableReason.NOT_OPENPGP
import no.rosbach.pass.core.errors.CardUnavailableReason.NO_CARD
import no.rosbach.pass.core.errors.CardUnavailableReason.REMOVED
import no.rosbach.pass.core.errors.CardUnavailableReason.TRYING_AGAIN
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.card.CardTransport
import no.rosbach.pass.crypto.card.ResponseApdu
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

@OptIn(ExperimentalCoroutinesApi::class)
class PluggedKeysTest {
    private val log = mutableListOf<String>()
    private val slot = CardSlot()
    private val asked = mutableSetOf<String>()

    private inner class Port : UsbPort<String> {
        var attached = listOf<String>()
        val allowed = mutableSetOf<String>()
        override fun attached() = attached
        override fun mayUse(key: String) = key in allowed

        override fun ask(key: String) {
            log += "ask $key"
        }

        /** By default one that nothing else gives. */
        var connect: () -> Outcome<CardTransport, CardUnavailable> = { CardUnavailable(NOT_OPENPGP).err() }
        override fun connect(key: String) = connect.invoke()
    }

    private fun logged(): List<String> = log.toList().also { log.clear() }

    private val time = TestCoroutineScheduler()
    private val scope = CoroutineScope(UnconfinedTestDispatcher(time))
    private val port = Port()
    private val keys = PluggedKeys(slot, port, asked, scope)

    private fun isInSlot() = when (slot.open()) {
        CardUnavailable(NOT_OPENPGP).err() -> true
        CardUnavailable(NO_CARD).err() -> false
        else -> error("unexpected")
    }

    @Test
    fun `a key that may be used is in the slot until it is pulled out`() {
        port.attached = listOf("1")
        port.allowed += "1"
        keys.look()
        assertEquals(true, isInSlot())
        port.attached = emptyList()
        keys.look()
        assertEquals(false, isInSlot())
        assertEquals(emptyList(), logged())
    }

    @Test
    fun `the user is asked once for each time that a key is plugged in`() {
        port.attached = listOf("1")
        keys.look()
        assertEquals(listOf("ask 1"), logged())
        assertEquals(false, isInSlot())

        // The question takes the screen away. When it is back, the answer may not have come yet.
        keys.stop()
        keys.look()
        assertEquals(emptyList(), logged())
        port.allowed += "1"
        keys.look()
        assertEquals(true, isInSlot())
    }

    @Test
    fun `whoever says no is asked again only when the key is plugged in again`() {
        port.attached = listOf("1")
        keys.look()
        keys.stop()
        // On another screen too.
        PluggedKeys(slot, port, asked, scope).look()
        assertEquals(listOf("ask 1"), logged())
        port.attached = emptyList()
        keys.look()
        port.attached = listOf("1")
        keys.look()
        assertEquals(listOf("ask 1"), logged())
    }

    @Test
    fun `the keys leave the slot with the screen, and come back with it`() {
        port.attached = listOf("1", "2")
        port.allowed += listOf("1", "2")
        keys.look()
        keys.stop()
        assertEquals(false, isInSlot())
        keys.look()
        assertEquals(true, isInSlot())
    }

    // Errors of a key that stays plugged in.

    private var connects = 0
    private var hasError = true

    /** A key that is plugged in, and that has an error with each command for as long as [hasError]. */
    private fun plugIn(name: String = "1") {
        port.attached = listOf(name)
        port.allowed += name
        port.connect = {
            connects++
            object : CardTransport {
                override fun transmit(apdu: ByteArray): Outcome<ResponseApdu, CardUnavailable> =
                    if (hasError) CardUnavailable(REMOVED).err() else ResponseApdu(apdu, 0x9000).ok()

                override fun resetOnClose() = Unit
                override fun close() = Unit
            }.ok()
        }
        keys.look()
    }

    private fun isReady(): Boolean = runBlocking { withTimeoutOrNull(20) { slot.await() } != null }

    private fun use() = slot.open().throwIfError().use { val _ = it.transmit(byteArrayOf(0)) }

    private fun pass(time: Duration) = this.time.run {
        advanceTimeBy(time)
        runCurrent()
    }

    @Test
    fun `a key that had an error and is still plugged in is offered again after a pause`() {
        plugIn()
        use()
        assertFalse(isReady())
        pass(499.milliseconds)
        assertFalse(isReady())
        pass(1.milliseconds)
        assertTrue(isReady())
        assertNull(slot.trouble.value)
        hasError = false
        use()
        assertTrue(isReady())
        assertEquals(2, connects)
    }

    @Test
    fun `a key that can't be connected to is offered again too`() {
        plugIn()
        port.connect = { CardUnavailable(REMOVED).err() }
        assertEquals(CardUnavailable(NO_CARD).err(), slot.open())
        assertFalse(isReady())
        pass(500.milliseconds)
        assertTrue(isReady())
    }

    /** Has it fail until it isn't offered any more, with the pauses that it takes. */
    private fun failForGood() {
        for (pause in listOf(500.milliseconds, 1.seconds, 2.seconds)) {
            use()
            assertEquals(CardUnavailable(TRYING_AGAIN), slot.trouble.value)
            pass(pause - 1.milliseconds)
            assertFalse(isReady())
            pass(1.milliseconds)
            assertTrue(isReady())
            assertNull(slot.trouble.value)
        }
        use()
    }

    @Test
    fun `the pauses grow, and then the user is told to plug it in again`() {
        plugIn()
        failForGood()
        assertEquals(CardUnavailable(NOT_ANSWERING), slot.trouble.value)
        // Also when something else happens at the port.
        keys.look()
        pass(1.hours)
        assertFalse(isReady())
        assertEquals(4, connects)
        assertEquals(CardUnavailable(NOT_ANSWERING), slot.trouble.value)
    }

    @Test
    fun `a key that is plugged in again starts from the beginning`() {
        plugIn("1")
        failForGood()
        port.attached = emptyList()
        keys.look()
        assertNull(slot.trouble.value)
        plugIn("2")
        failForGood()
        assertEquals(CardUnavailable(NOT_ANSWERING), slot.trouble.value)
    }

    @Test
    fun `only failures in a row count`() {
        plugIn()
        repeat(5) {
            hasError = true
            use()
            pass(500.milliseconds)
            hasError = false
            use()
        }
        assertTrue(isReady())
    }

    @Test
    fun `a key that was pulled out isn't offered again, whether or not the phone has told of it`() {
        plugIn()
        use()
        port.attached = emptyList()
        pass(1.hours)
        assertFalse(isReady())

        plugIn("2")
        use()
        port.attached = emptyList()
        keys.look()
        pass(1.hours)
        assertFalse(isReady())
    }

    @Test
    fun `an error from before the screen went doesn't count when it is back, and offers nothing while it is away`() {
        plugIn()
        use()
        val open = run { pass(500.milliseconds); slot.open().throwIfError() }
        keys.stop()
        val _ = open.transmit(byteArrayOf(0))
        open.close()
        pass(1.hours)
        assertFalse(isReady())
        keys.look()
        failForGood()
    }
}
