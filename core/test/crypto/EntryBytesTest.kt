package no.rosbach.pass.core.crypto

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class EntryBytesTest {
    @Test
    fun `closing a Plaintext zeroes the wrapped array itself`() {
        val bytes = "example-password".encodeToByteArray()
        Plaintext(bytes).close()
        assertContentEquals(ByteArray(bytes.size), bytes)
    }

    @Test
    fun `use zeroes a Plaintext when the block throws`() {
        val bytes = "example-password".encodeToByteArray()
        assertFailsWith<IllegalStateException> { Plaintext(bytes).use { error("failed") } }
        assertContentEquals(ByteArray(bytes.size), bytes)
    }

    @Test
    fun `toString shows only the size`() {
        assertEquals("Plaintext(3 bytes)", Plaintext(byteArrayOf(1, 2, 3)).toString())
        assertEquals("Ciphertext(2 bytes)", Ciphertext(byteArrayOf(1, 2)).toString())
    }
}
