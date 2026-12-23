package no.rosbach.pass.core.crypto

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith

class FingerprintTest {
    private val hex = "0123456789ABCDEF0123456789ABCDEF01234567"

    @Test
    fun `a fingerprint from bytes equals the same one from hex`() {
        assertEquals(Fingerprint(hex), Fingerprint.of(hex.hexToByteArray()))
        assertEquals(hex, Fingerprint(hex).toString())
    }

    @Test
    fun `other forms than uppercase hex are rejected, as they would never match`() {
        for (invalid in listOf("", hex.lowercase(), "0x$hex", hex.chunked(4).joinToString(" "), hex.dropLast(1))) {
            assertFailsWith<IllegalArgumentException>(invalid) { Fingerprint(invalid) }
        }
    }
}
