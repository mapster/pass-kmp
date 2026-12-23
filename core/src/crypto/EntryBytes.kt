package no.rosbach.pass.core.crypto

import kotlin.jvm.JvmInline

/**
 * Decrypted entry content. Whoever receives one owns it and closes it when done, which zeroes [bytes]; `use` does both.
 *
 * Wrapping doesn't copy: every `Plaintext` of the same array shares it. `==` compares array identity, not content.
 */
@JvmInline
value class Plaintext(val bytes: ByteArray) : AutoCloseable {
    /** Zeroes [bytes]. */
    override fun close() = bytes.fill(0)

    override fun toString(): String = "Plaintext(${bytes.size} bytes)"
}

/**
 * An encrypted OpenPGP message, as stored in an entry's `.gpg` file. Untrusted: it may be malformed or tampered with.
 * `==` compares array identity, not content.
 */
@JvmInline
value class Ciphertext(val bytes: ByteArray) {
    override fun toString(): String = "Ciphertext(${bytes.size} bytes)"
}
