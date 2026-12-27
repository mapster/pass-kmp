package no.rosbach.pass.app.card

import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.core.errors.CardUnavailableReason.NOT_ANSWERING
import no.rosbach.pass.core.errors.CardUnavailableReason.NOT_OPENPGP
import no.rosbach.pass.core.errors.CardUnavailableReason.NO_CARD
import no.rosbach.pass.core.errors.CardUnavailableReason.REMOVED
import no.rosbach.pass.core.errors.CardUnavailableReason.SHORT_COMMANDS_ONLY
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.card.CardTransport
import no.rosbach.pass.crypto.card.ResponseApdu
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@OptIn(ExperimentalCoroutinesApi::class)
class CardSlotTest {
    private val slot = CardSlot()

    /** Answers with its [name], unless [problem] says why it can't be connected to. */
    private class Key(val name: String, var problem: CardUnavailableReason? = null) {
        var connects = 0
        var closes = 0

        /** From then on, commands say that it is gone. */
        var isLost = false

        fun connect(): Outcome<CardTransport, CardUnavailable> {
            connects++
            problem?.let { return CardUnavailable(it).err() }
            return object : CardTransport {
                override fun transmit(apdu: ByteArray): Outcome<ResponseApdu, CardUnavailable> =
                    if (isLost) CardUnavailable(REMOVED).err()
                    else ResponseApdu(name.encodeToByteArray(), 0x9000).ok()

                override fun resetOnClose() = Unit

                override fun close() {
                    closes++
                }
            }.ok()
        }
    }

    private fun CardSlot.arrived(id: Any, key: Key) = arrived(id, key::connect)

    /** The name of the key that is opened now, or why none is. */
    private fun opened(): Any = when (val opened = slot.open()) {
        is Outcome.Err -> opened.error.reason
        is Outcome.Ok -> opened.value.use { it.transmit(byteArrayOf(0)).throwIfError().data.decodeToString() }
    }

    /** Whether [CardSlot.await] returns without anything else happening. */
    private suspend fun TestScope.isReady(): Boolean {
        val waiting = launch(start = CoroutineStart.UNDISPATCHED) { slot.await() }
        runCurrent()
        return waiting.isCompleted.also { waiting.cancel() }
    }

    @Test
    fun `it is its own tap`() = assertEquals(slot, slot.tap)

    @Test
    fun `await returns at once when a card is there`() = runTest {
        assertFalse(isReady())
        assertEquals(NO_CARD, opened())
        slot.arrived("nfc", Key("a"))
        assertTrue(isReady())
        assertEquals("a", opened())
        assertTrue(isReady(), "it stays")
    }

    @Test
    fun `await returns when a card comes, on another thread`() = runTest {
        val waiting = async(start = CoroutineStart.UNDISPATCHED) { slot.await() }
        withContext(Dispatchers.Default) { slot.arrived("nfc", Key("a")) }
        waiting.await()
        assertEquals("a", opened())
    }

    @Test
    fun `a card that was gone when it was opened isn't tried twice`() = runTest {
        val gone = Key("a", REMOVED)
        slot.arrived("nfc", gone)
        assertTrue(isReady())
        // Nobody has used it, so it wasn't held too briefly for that.
        assertEquals(NO_CARD, opened())
        assertFalse(isReady())
        assertEquals(NO_CARD, opened())
        assertEquals(1, gone.connects)

        slot.arrived("nfc", Key("again"))
        assertTrue(isReady())
        assertEquals("again", opened())
    }

    @Test
    fun `a card that is lost while it is used isn't tried again`() = runTest {
        val key = Key("a")
        slot.arrived("nfc", key)
        val transport = slot.open().throwIfError()
        val _ = transport.transmit(byteArrayOf(0)).throwIfError()
        assertTrue(isReady())
        key.isLost = true
        assertEquals(CardUnavailable(REMOVED).err(), transport.transmit(byteArrayOf(0)))
        assertFalse(isReady())
        transport.close()
        assertEquals(1, key.closes)
    }

    @Test
    fun `losing a card doesn't take away the one that came after it`() = runTest {
        val first = Key("first")
        slot.arrived("nfc", first)
        val transport = slot.open().throwIfError()
        slot.arrived("nfc", Key("second"))
        first.isLost = true
        assertEquals(CardUnavailable(REMOVED).err(), transport.transmit(byteArrayOf(0)))
        assertEquals("second", opened())
    }

    @Test
    fun `USB stays when an NFC card comes and goes`() = runTest {
        slot.arrived("usb", Key("usb"))
        slot.arrived("nfc", Key("nfc"))
        assertEquals("nfc", opened())
        slot.removed("nfc")
        assertTrue(isReady())
        assertEquals("usb", opened())
    }

    @Test
    fun `the newest card is used`() = runTest {
        slot.arrived("usb", Key("usb"))
        slot.arrived("nfc", Key("nfc"))
        assertEquals("nfc", opened())
        slot.arrived("usb", Key("usb again"))
        assertEquals("usb again", opened())
        slot.removed("usb")
        assertEquals("nfc", opened(), "only the last one with an id counts")
    }

    @Test
    fun `when the newest can't be used, an older one is`() = runTest {
        for (problem in CardUnavailableReason.entries) {
            slot.arrived("usb", Key("usb"))
            slot.arrived("nfc", Key("nfc", problem))
            assertEquals("usb", opened(), problem.name)
        }
    }

    @Test
    fun `a card that is there but can't be used stays, and says why`() = runTest {
        for (problem in listOf(SHORT_COMMANDS_ONLY, NOT_OPENPGP, NOT_ANSWERING)) {
            slot.arrived("nfc", Key("nfc", problem))
            assertEquals(problem, opened())
            assertTrue(isReady())
            assertEquals(problem, opened())
        }
    }

    @Test
    fun `a card that doesn't answer isn't tried, and that is told until it goes or comes again`() = runTest {
        val silent = CardUnavailable(NOT_ANSWERING)
        assertNull(slot.trouble.value)
        for (end in listOf<() -> Unit>({ slot.removed("usb") }, { slot.arrived("usb", Key("usb")) })) {
            slot.arrived("usb", Key("usb"))
            slot.notAnswering("usb")
            assertFalse(isReady())
            assertEquals(silent, slot.trouble.value)
            slot.arrived("nfc", Key("nfc"))
            assertEquals("nfc", opened())
            slot.removed("nfc")
            assertEquals(silent, slot.trouble.value)
            end()
            assertNull(slot.trouble.value)
        }
    }

    @Test
    fun `a command goes to the card as it is, once`() {
        val sent = mutableListOf<ByteArray>()
        slot.arrived("nfc") {
            object : CardTransport {
                override fun transmit(apdu: ByteArray): Outcome<ResponseApdu, CardUnavailable> {
                    sent += apdu
                    return ResponseApdu(byteArrayOf(1), 0x6110).ok()
                }

                override fun resetOnClose() = Unit
                override fun close() = Unit
            }.ok()
        }
        val command = byteArrayOf(0, 0x20, 0, 0x82.toByte(), 1, 0x31)
        val answer = slot.open().throwIfError().transmit(command).throwIfError()
        assertEquals(0x6110, answer.sw)
        assertContentEquals(command, sent.single())
    }
}
