package no.rosbach.pass.core.crypto

import kotlin.jvm.JvmInline

/** An OpenPGP key fingerprint, as uppercase [hex] without spaces or `0x`, so that equal fingerprints are `==`. */
@JvmInline
value class Fingerprint(val hex: String) {
    init {
        require(HEX.matches(hex)) { "A fingerprint must be uppercase hex without spaces or 0x" }
    }

    override fun toString(): String = hex

    companion object {
        // Any length, since it depends on the key version and keys come from untrusted files.
        private val HEX = Regex("(?:[0-9A-F]{2})+")

        fun of(bytes: ByteArray): Fingerprint = Fingerprint(bytes.toHexString(HexFormat.UpperCase))
    }
}
