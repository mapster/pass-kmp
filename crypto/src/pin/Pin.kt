package no.rosbach.pass.crypto.pin

import kotlin.jvm.JvmInline

/**
 * A card PIN. Whoever owns one closes it when done, which zeroes [chars]; `use` does both.
 *
 * Wrapping doesn't copy: every `Pin` of the same array shares it, so use [copy] to keep one for longer. `==` compares
 * array identity, not content.
 */
@JvmInline
value class Pin(val chars: CharArray) : AutoCloseable {
    /** A copy with its own array, to be closed separately. */
    fun copy(): Pin = Pin(chars.copyOf())

    /** Zeroes [chars]. */
    override fun close() = chars.fill('\u0000')

    /** Reveals nothing, not even the length. */
    override fun toString(): String = "Pin(***)"
}
