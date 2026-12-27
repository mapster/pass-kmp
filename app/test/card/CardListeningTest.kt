package no.rosbach.pass.app.card

import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason.NOT_OPENPGP
import no.rosbach.pass.core.errors.CardUnavailableReason.NO_CARD
import kotlin.test.Test
import kotlin.test.assertEquals

class CardListeningTest {
    private val log = mutableListOf<String>()

    private inner class Screen(val name: String) : CardListening {
        override fun start() {
            log += "+$name"
        }

        override fun stop() {
            log += "-$name"
        }
    }

    private val front = FrontScreen()
    private val main = Screen("main")
    private val fill = Screen("fill")

    private fun logged(): List<String> = log.toList().also { log.clear() }

    @Test
    fun `the screen in front listens`() {
        front.came(main)
        front.left(main)
        front.came(main)
        assertEquals(listOf("+main", "-main", "+main"), logged())
    }

    @Test
    fun `another screen takes over, whichever of the two is told first`() {
        front.came(main)
        front.left(main)
        front.came(fill)
        assertEquals(listOf("+main", "-main", "+fill"), logged())
        front.left(fill)
        front.came(main)
        assertEquals(listOf("-fill", "+main"), logged())

        front.came(fill)
        assertEquals(listOf("-main", "+fill"), logged())
        assertEquals(listOf(false, true), listOf(main, fill).map(front::isInFront))
        front.left(main)
        assertEquals(emptyList(), logged(), "the one in front goes on")
        front.left(fill)
        assertEquals(listOf("-fill"), logged())
    }

    @Test
    fun `a screen that is still there goes on when the one over it goes`() {
        front.came(main)
        front.came(fill)
        front.left(fill)
        assertEquals(listOf("+main", "-main", "+fill", "-fill", "+main"), logged())
    }

    @Test
    fun `hearing the same twice changes nothing`() {
        front.left(main)
        front.came(main)
        front.came(main)
        front.left(main)
        front.left(main)
        assertEquals(listOf("+main", "-main"), logged())
    }

    // USB.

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

        // One that nothing else gives.
        override fun connect(key: String) = CardUnavailable(NOT_OPENPGP).err()
    }

    private val port = Port()
    private val keys = PluggedKeys(slot, port, asked)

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
        PluggedKeys(slot, port, asked).look()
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
}
