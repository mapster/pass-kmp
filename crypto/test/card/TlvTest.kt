package no.rosbach.pass.crypto.card

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.MalformedCardData
import no.rosbach.pass.core.throwIfError
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertIs
import kotlin.test.assertNull

class TlvTest {
    @Test
    fun `finds C5 nested in 6E and 73`() {
        val c5 = ByteArray(60) { it.toByte() }
        val inner = bytes(0xC0, 0x01, 0x7F) + bytes(0xC5, 60) + c5
        val outer = bytes(0x5F, 0x52, 0x02, 0x00, 0x01) + bytes(0x73, inner.size) + inner
        val blob = bytes(0x6E, outer.size) + outer

        assertContentEquals(c5, Tlv.find(blob, 0xC5).throwIfError())
        assertContentEquals(bytes(0x00, 0x01), Tlv.find(blob, 0x5F52).throwIfError())
    }

    @Test
    fun `absent tag is null`() {
        assertNull(Tlv.find(bytes(0x6E, 0x03, 0xC0, 0x01, 0x00), 0xC5).throwIfError())
    }

    @Test
    fun `handles 0x81 length`() {
        val value = ByteArray(0x90) { 0x42 }
        val blob = bytes(0xC5, 0x81, 0x90) + value
        assertContentEquals(value, Tlv.find(blob, 0xC5).throwIfError())
    }

    @Test
    fun `handles 0x82 length`() {
        val value = ByteArray(0x0123) { 0x24 }
        val inner = bytes(0xC5, 0x82, 0x01, 0x23) + value
        val blob = bytes(0x6E, 0x82, inner.size shr 8, inner.size and 0xFF) + inner
        assertContentEquals(value, Tlv.find(blob, 0xC5).throwIfError())
    }

    @Test
    fun `truncated value is MalformedCardData`() {
        val result = Tlv.find(bytes(0x6E, 0x05, 0xC5, 0x10, 0x00), 0xC5)
        assertIs<MalformedCardData>(assertIs<Outcome.Err<*>>(result).error)
    }

    @Test
    fun `truncated length is MalformedCardData`() {
        assertIs<Outcome.Err<*>>(Tlv.find(bytes(0xC5, 0x82, 0x01), 0xC5))
        assertIs<Outcome.Err<*>>(Tlv.find(bytes(0xC5), 0xC5))
        assertIs<Outcome.Err<*>>(Tlv.find(bytes(0x5F), 0xC5))
    }

    @Test
    fun `unsupported length form is MalformedCardData`() {
        assertIs<Outcome.Err<*>>(Tlv.find(bytes(0xC5, 0x83, 0x00, 0x00, 0x01, 0x00), 0xC5))
    }
}
