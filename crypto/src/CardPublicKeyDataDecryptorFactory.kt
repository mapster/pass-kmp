package no.rosbach.pass.crypto

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.DecryptError
import no.rosbach.pass.core.errors.MalformedMessage
import no.rosbach.pass.core.errors.UnsupportedMessage
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import no.rosbach.pass.crypto.card.CardInfo
import no.rosbach.pass.crypto.card.OpenPgpCard
import org.bouncycastle.bcpg.AEADEncDataPacket
import org.bouncycastle.bcpg.PublicKeyAlgorithmTags
import org.bouncycastle.bcpg.SymmetricEncIntegrityPacket
import org.bouncycastle.bcpg.SymmetricKeyAlgorithmTags
import org.bouncycastle.crypto.engines.AESEngine
import org.bouncycastle.openpgp.PGPException
import org.bouncycastle.openpgp.PGPSessionKey
import org.bouncycastle.openpgp.operator.AbstractPublicKeyDataDecryptorFactory
import org.bouncycastle.openpgp.operator.PGPDataDecryptor
import org.bouncycastle.openpgp.operator.bc.BcUtil
import java.io.IOException
import java.io.InputStream

/**
 * Lets Bouncy Castle decrypt a message whose session key is recovered by the RSA key on [card], which must be
 * PIN-verified. Supports AES in the packets `SED` and `SEIPD v1`.
 *
 * Bouncy Castle's interface can only fail with exceptions, so an error that has its own type is kept in [failure] and
 * a [PGPException] stands in for it. Use one instance per message. [close] zeroes the session key and the decrypted
 * bytes buffered by the cipher stream.
 */
internal class CardPublicKeyDataDecryptorFactory(
    private val card: OpenPgpCard,
    private val info: CardInfo,
) : AbstractPublicKeyDataDecryptorFactory(), AutoCloseable {
    /** The error behind the last [PGPException] thrown here, unless it was a malformed message. */
    var failure: DecryptError? = null
        private set

    private var sessionData: ByteArray? = null
    private var decrypted: InputStream? = null

    /** Returns `algorithm || session key || checksum`. [secKeyData] holds the MPIs, including their bit lengths. */
    @Suppress("OVERRIDE_DEPRECATION")
    override fun recoverSessionData(keyAlgorithm: Int, secKeyData: Array<ByteArray>, pkeskVersion: Int): ByteArray {
        @Suppress("DEPRECATION") // Old keys may still use the encrypt-only algorithm.
        val isRsa = keyAlgorithm == PublicKeyAlgorithmTags.RSA_GENERAL ||
            keyAlgorithm == PublicKeyAlgorithmTags.RSA_ENCRYPT
        if (!isRsa) {
            fail(UnsupportedMessage("Public key algorithm $keyAlgorithm"))
        }
        val modulusBits = info.decryptionRsaModulusBits ?: fail(UnsupportedMessage("The card's key is not RSA"))
        val cipherDo = rsaCipherDo(secKeyData[0], (modulusBits + 7) / 8).ifError { fail(it) }
        val recovered = card.decipher(cipherDo).ifError { fail(it) }
        sessionData = recovered
        checkSessionData(recovered)
        return recovered
    }

    /**
     * Bouncy Castle trusts the algorithm: for the null cipher it would skip decryption, and with it the integrity
     * check.
     */
    private fun checkSessionData(data: ByteArray) {
        if (data.isEmpty()) fail(MalformedMessage("Empty session key"))
        val algorithm = data[0].toInt() and 0xFF
        val keyBytes = aesKeyBytes(algorithm) ?: fail(UnsupportedMessage("Symmetric algorithm $algorithm"))
        if (data.size != 1 + keyBytes + 2) fail(MalformedMessage("Wrong session key length"))
    }

    override fun createDataDecryptor(
        withIntegrityPacket: Boolean,
        encAlgorithm: Int,
        key: ByteArray,
    ): PGPDataDecryptor {
        if (aesKeyBytes(encAlgorithm) != key.size) fail(UnsupportedMessage("Symmetric algorithm $encAlgorithm"))
        val decryptor = BcUtil.createDataDecryptor(withIntegrityPacket, AESEngine.newInstance(), key)
        key.fill(0)
        return object : PGPDataDecryptor by decryptor {
            override fun getInputStream(encrypted: InputStream): InputStream =
                decryptor.getInputStream(encrypted).also { decrypted = it }
        }
    }

    override fun createDataDecryptor(packet: AEADEncDataPacket, sessionKey: PGPSessionKey): PGPDataDecryptor =
        fail(UnsupportedMessage("AEAD encrypted data"))

    /** Only called for `SEIPD v2`; Bouncy Castle uses the other overload for v1. */
    override fun createDataDecryptor(packet: SymmetricEncIntegrityPacket, sessionKey: PGPSessionKey): PGPDataDecryptor =
        fail(UnsupportedMessage("SEIPD version ${packet.version}"))

    override fun close() {
        sessionData?.fill(0)
        try {
            decrypted?.close()
        } catch (_: IOException) {
            // Everything needed has been read. The stream only wraps memory, so there is nothing to release.
        }
    }

    private fun fail(error: DecryptError): Nothing {
        failure = error
        throw PGPException("Decryption with the card failed")
    }
}

/**
 * The `PSO:DECIPHER` data for RSA: `00`, then the ciphertext in [mpi] without its two-byte bit length, left-padded to
 * [modulusBytes], since an MPI has no leading zeros.
 */
internal fun rsaCipherDo(mpi: ByteArray, modulusBytes: Int): Outcome<ByteArray, MalformedMessage> {
    if (mpi.size < 2) return MalformedMessage("Truncated RSA ciphertext").err()
    val bits = ((mpi[0].toInt() and 0xFF) shl 8) or (mpi[1].toInt() and 0xFF)
    val length = mpi.size - 2
    if ((bits + 7) / 8 != length) return MalformedMessage("Wrong RSA ciphertext length").err()
    if (length > modulusBytes) return MalformedMessage("RSA ciphertext longer than the card's key").err()

    val cipherDo = ByteArray(1 + modulusBytes)
    mpi.copyInto(cipherDo, destinationOffset = cipherDo.size - length, startIndex = 2)
    return cipherDo.ok()
}

private fun aesKeyBytes(algorithm: Int): Int? = when (algorithm) {
    SymmetricKeyAlgorithmTags.AES_128 -> 16
    SymmetricKeyAlgorithmTags.AES_192 -> 24
    SymmetricKeyAlgorithmTags.AES_256 -> 32
    else -> null
}
