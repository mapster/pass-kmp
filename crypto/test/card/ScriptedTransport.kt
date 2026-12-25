package no.rosbach.pass.crypto.card

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.ok
import kotlin.test.assertContentEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/** A [CardTransport] that replays a fixed script of expected-APDU → response pairs and fails on any mismatch. */
class ScriptedTransport : CardTransport {
    private val script = ArrayDeque<Pair<ByteArray, Outcome<ResponseApdu, CardUnavailable>>>()

    fun expect(apdu: ByteArray, response: Outcome<ResponseApdu, CardUnavailable>) {
        script.addLast(apdu to response)
    }

    fun expect(apdu: ByteArray, data: ByteArray, sw: Int) = expect(apdu, ResponseApdu(data, sw).ok())

    fun expect(apdu: ByteArray, sw: Int) = expect(apdu, ByteArray(0), sw)

    override fun transmit(apdu: ByteArray): Outcome<ResponseApdu, CardUnavailable> {
        val [expected, response] = script.removeFirstOrNull() ?: fail("Unexpected APDU ${apdu.hex()}: script exhausted")
        assertContentEquals(expected, apdu, "APDU mismatch: expected ${expected.hex()}, got ${apdu.hex()}")
        return response
    }

    fun assertExhausted() = assertTrue(script.isEmpty(), "${script.size} scripted APDU(s) were never sent")

    /** Whether closing would reset the card. */
    var resetsOnClose = false
        private set

    override fun resetOnClose() {
        resetsOnClose = true
    }

    override fun close() {}
}

fun bytes(vararg values: Int): ByteArray = ByteArray(values.size) { values[it].toByte() }

fun ByteArray.hex(): String = joinToString(" ") { (it.toInt() and 0xFF).toString(16).padStart(2, '0').uppercase() }
