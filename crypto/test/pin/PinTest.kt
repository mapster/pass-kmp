package no.rosbach.pass.crypto.pin

import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals

class PinTest {
    @Test
    fun `closing zeroes the wrapped array itself, but not a copy`() {
        val chars = "123456".toCharArray()
        val pin = Pin(chars)
        val copy = pin.copy()
        pin.close()
        assertContentEquals(CharArray(6), chars)
        assertContentEquals("123456".toCharArray(), copy.chars)
    }

    @Test
    fun `toString reveals nothing`() = assertEquals("Pin(***)", Pin("123456".toCharArray()).toString())
}
