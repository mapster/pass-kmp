package no.rosbach.pass.card

import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason.REMOVED
import no.rosbach.pass.core.throwIfError
import java.io.IOException
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class YubiKeyTransportTest {
    private val log = mutableListOf<String>()
    private val sent = mutableListOf<ByteArray>()
    private var answer: () -> ByteArray = { byteArrayOf(0x90.toByte(), 0) }
    private var closing: () -> Unit = {}

    private val transport = YubiKeyTransport(
        object : YubiKeyLink {
            override fun exchange(command: ByteArray): ByteArray {
                sent += command.copyOf()
                return answer()
            }

            override fun close() {
                log += "close"
                closing()
            }

            override fun reset() {
                log += "reset"
            }
        },
    )

    @Test
    fun `a command is sent once, byte by byte, and its answer is given as it is`() {
        // Chained, with more to get: that is for OpenPgpCard to follow.
        val command = ByteArray(300) { it.toByte() }.also { it[0] = 0x10 }
        val raw = ByteArray(258) { it.toByte() }.also { it[256] = 0x61; it[257] = 0xFF.toByte() }
        answer = { raw }
        val response = transport.transmit(command).throwIfError()
        assertContentEquals(command, sent.single())
        assertContentEquals(ByteArray(256) { it.toByte() }, response.data)
        assertEquals(0x61FF, response.sw)
        assertContentEquals(ByteArray(258), raw, "it can hold a key, so the copy is wiped")
    }

    @Test
    fun `an error status is an answer`() {
        answer = { byteArrayOf(0x69, 0x82.toByte()) }
        val response = transport.transmit(byteArrayOf(0)).throwIfError()
        assertEquals(0x6982, response.sw)
        assertEquals(0, response.data.size)
    }

    @Test
    fun `a failure means that the key is gone, and nothing is sent again`() {
        // Android gives the last one for a tag that it has seen the last of.
        val failures = listOf({ throw IOException() }, { byteArrayOf(0x90.toByte()) }, { throw SecurityException() })
        for (failure in failures) {
            sent.clear()
            answer = failure
            assertEquals(CardUnavailable(REMOVED).err(), transport.transmit(byteArrayOf(0)))
            assertEquals(1, sent.size)
        }
    }

    @Test
    fun `it is closed once, and only reset when that is wanted`() {
        transport.close()
        transport.close()
        assertEquals(listOf("close"), log)
    }

    @Test
    fun `it is reset once, after it is closed, also when that fails`() {
        closing = { throw IOException() }
        transport.resetOnClose()
        assertEquals(emptyList(), log)
        transport.close()
        transport.close()
        assertEquals(listOf("close", "reset"), log)
    }
}
