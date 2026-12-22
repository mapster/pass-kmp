package no.rosbach.pass.crypto.card

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.MalformedCardData
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok

/**
 * Minimal BER-TLV reader for OpenPGP card data objects: one- and two-byte tags, length forms `< 0x80`, `0x81` and
 * `0x82`. Constructed objects (bit 6 of the first tag byte set) are searched recursively.
 */
internal object Tlv {
    /**
     * Depth-first search for [tag] in [data]. Returns the value of the first match, or `null` when the tag is
     * absent. Data that is truncated or uses an unsupported length form is [MalformedCardData].
     */
    fun find(data: ByteArray, tag: Int): Outcome<ByteArray?, MalformedCardData> {
        var i = 0
        while (i < data.size) {
            val first = data[i].toInt() and 0xFF
            val constructed = first and 0x20 != 0
            val currentTag: Int
            if (first and 0x1F == 0x1F) {
                if (i + 1 >= data.size) return MalformedCardData("TLV tag truncated").err()
                currentTag = (first shl 8) or (data[i + 1].toInt() and 0xFF)
                i += 2
            } else {
                currentTag = first
                i += 1
            }

            if (i >= data.size) return MalformedCardData("TLV length missing").err()
            val lengthByte = data[i].toInt() and 0xFF
            val lengthBytes = when {
                lengthByte < 0x80 -> 1
                lengthByte == 0x81 -> 2
                lengthByte == 0x82 -> 3
                else -> return MalformedCardData("Unsupported TLV length form 0x${hexByte(lengthByte)}").err()
            }
            if (i + lengthBytes > data.size) return MalformedCardData("TLV length truncated").err()
            val length = when (lengthBytes) {
                1 -> lengthByte
                2 -> data[i + 1].toInt() and 0xFF
                else -> ((data[i + 1].toInt() and 0xFF) shl 8) or (data[i + 2].toInt() and 0xFF)
            }
            i += lengthBytes

            if (length > data.size - i) return MalformedCardData("TLV value truncated").err()
            val value = data.copyOfRange(i, i + length)
            if (currentTag == tag) return value.ok()
            if (constructed) {
                val nested = find(value, tag).ifError { return it.err() }
                if (nested != null) return nested.ok()
            }
            i += length
        }
        return null.ok()
    }
}

internal fun hexByte(value: Int): String = (value and 0xFF).toString(16).padStart(2, '0').uppercase()
