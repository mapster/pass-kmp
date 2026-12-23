package no.rosbach.pass.git.ssh

import no.rosbach.pass.crypto.card.RsaPublicKey
import java.math.BigInteger
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.io.encoding.Base64

/**
 * An SSH public key in the wire format (RFC 4253, section 6.6), as the padded [base64] that OpenSSH writes, so that
 * equal keys are `==`. Only the leading key type is checked, so the rest may still be malformed.
 */
@JvmInline
value class SshPublicKey(val base64: String) {
    init {
        requireNotNull(typeOrNull(base64)) { "Not an SSH public key in base64" }
    }

    val blob: ByteArray get() = Base64.decode(base64)

    /** The key type the blob starts with, such as `ssh-rsa`. */
    val type: String get() = checkNotNull(typeOrNull(base64))

    /** `SHA256:` and the unpadded base64 of the hash, as `ssh-keygen -l` prints it. */
    val fingerprint: String
        get() = "SHA256:" + Base64.encode(MessageDigest.getInstance("SHA-256").digest(blob)).trimEnd('=')

    /** The RSA key inside, or null when this isn't a well-formed `ssh-rsa` key. */
    internal fun toRsaOrNull(): RsaPublicKey? {
        if (type != RSA_TYPE) return null
        val buffer = ByteBuffer.wrap(blob)
        val fields = List(3) { buffer.readField() ?: return null }
        val [exponent, modulus] = fields.drop(1).map { if (it.isEmpty()) BigInteger.ZERO else BigInteger(it) }
        if (exponent.signum() <= 0 || modulus.signum() <= 0) return null
        // Rules out trailing data and other encodings of the same numbers.
        return RsaPublicKey(modulus, exponent).takeIf { rsa(modulus, exponent) == this }
    }

    companion object {
        private const val RSA_TYPE = "ssh-rsa"

        fun rsa(modulus: BigInteger, exponent: BigInteger): SshPublicKey {
            require(modulus.signum() > 0 && exponent.signum() > 0) { "An RSA key has a positive modulus and exponent" }
            // An mpint is big-endian two's complement of minimal length, which is what toByteArray returns.
            val fields = listOf(RSA_TYPE.encodeToByteArray(), exponent.toByteArray(), modulus.toByteArray())
            val buffer = ByteBuffer.allocate(fields.sumOf { Int.SIZE_BYTES + it.size })
            for (field in fields) buffer.putInt(field.size).put(field)
            return SshPublicKey(Base64.encode(buffer.array()))
        }

        /** The key in [base64], or null when the text isn't one. */
        internal fun parse(base64: String): SshPublicKey? =
            if (typeOrNull(base64) == null) null else SshPublicKey(base64)

        private fun typeOrNull(base64: String): String? {
            val blob = try {
                Base64.decode(base64)
            } catch (_: IllegalArgumentException) {
                return null
            }
            return ByteBuffer.wrap(blob).readField()?.decodeToString()?.takeIf { it.isNotEmpty() }
        }

        /** Reads a `string` or `mpint`: a 32-bit length and that many bytes. Null when they aren't all there. */
        private fun ByteBuffer.readField(): ByteArray? {
            if (remaining() < Int.SIZE_BYTES) return null
            val length = getInt()
            if (length !in 0..remaining()) return null
            return ByteArray(length).also { get(it) }
        }
    }
}
