package no.rosbach.pass.crypto

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardStatusError
import no.rosbach.pass.core.errors.DecryptError
import no.rosbach.pass.core.errors.IntegrityCheckFailed
import no.rosbach.pass.core.errors.MalformedMessage
import no.rosbach.pass.core.errors.NotIntegrityProtected
import no.rosbach.pass.core.errors.UnsupportedMessage
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.map
import no.rosbach.pass.core.ok
import no.rosbach.pass.crypto.card.CardInfo
import no.rosbach.pass.crypto.card.OpenPgpCard
import no.rosbach.pass.crypto.pin.PinPurpose
import org.bouncycastle.bcpg.AEADEncDataPacket
import org.bouncycastle.bcpg.SymmetricEncDataPacket
import org.bouncycastle.bcpg.SymmetricEncIntegrityPacket
import org.bouncycastle.openpgp.PGPCompressedData
import org.bouncycastle.openpgp.PGPEncryptedDataList
import org.bouncycastle.openpgp.PGPException
import org.bouncycastle.openpgp.PGPLiteralData
import org.bouncycastle.openpgp.PGPMarker
import org.bouncycastle.openpgp.PGPObjectFactory
import org.bouncycastle.openpgp.PGPPublicKeyEncryptedData
import org.bouncycastle.openpgp.PGPUtil
import org.bouncycastle.openpgp.operator.bc.BcKeyFingerprintCalculator
import java.io.IOException
import java.io.InputStream

/** Decrypts entries with the card behind [session]. Messages are untrusted input. */
class PassDecryptor(private val session: CardSession) {
    /**
     * Decrypts [ciphertext], armored or binary. Whatever can be judged from the packets is checked before asking for
     * the PIN. A message without integrity protection is [NotIntegrityProtected] unless [allowUnprotected]; a failed
     * integrity check is always [IntegrityCheckFailed]. The caller owns the result and closes it when done.
     */
    suspend fun decrypt(ciphertext: Ciphertext, allowUnprotected: Boolean = false): Outcome<Plaintext, DecryptError> {
        val message = parse(ciphertext).ifError { return it.err() }
        val recipients = message.filterIsInstance<PGPPublicKeyEncryptedData>()
        if (recipients.isEmpty()) return UnsupportedMessage("Not encrypted to a public key").err()

        when (val body = message.encryptedData) {
            is SymmetricEncIntegrityPacket ->
                if (body.version != SymmetricEncIntegrityPacket.VERSION_1) {
                    return UnsupportedMessage("SEIPD version ${body.version}").err()
                }
            is SymmetricEncDataPacket -> if (!allowUnprotected) return NotIntegrityProtected.err()
            else -> return UnsupportedMessage("AEAD encrypted data").err()
        }

        return session.withUnlockedCard(recipients.map { it.keyId }.toSet(), PinPurpose.DECRYPT) { card, info ->
            decryptWith(card, info, recipients)
        }
    }

    /** Whether [ciphertext] is integrity protected, by MDC or AEAD, judging by the type of its data packet. */
    fun isIntegrityProtected(ciphertext: Ciphertext): Outcome<Boolean, MalformedMessage> =
        parse(ciphertext).map { message ->
            val body = message.encryptedData
            body is SymmetricEncIntegrityPacket || body is AEADEncDataPacket
        }

    /** Parses up to the encrypted data packet. Armor is read to its end, so a bad checksum is found here. */
    private fun parse(ciphertext: Ciphertext): Outcome<PGPEncryptedDataList, MalformedMessage> =
        try {
            val binary = PGPUtil.getDecoderStream(ciphertext.bytes.inputStream()).use { it.readBytes() }
            val objects = PGPObjectFactory(binary, BcKeyFingerprintCalculator())
            val first = generateSequence { objects.nextObject() }.firstOrNull { it !is PGPMarker }
            (first as? PGPEncryptedDataList)?.ok() ?: MalformedMessage("Not an encrypted message").err()
        } catch (e: IOException) {
            malformed(e).err()
        } catch (e: RuntimeException) {
            // Bouncy Castle throws various unchecked exceptions on malformed packets. Nothing here suspends, so this
            // can't swallow a CancellationException.
            malformed(e).err()
        }

    /**
     * Uses the session key packet for the card's key. Without one, any hidden recipient may be the card's key, so each
     * is tried until one decrypts; the last error is returned when none does.
     */
    private fun decryptWith(
        card: OpenPgpCard,
        info: CardInfo,
        recipients: List<PGPPublicKeyEncryptedData>,
    ): Outcome<Plaintext, DecryptError> {
        val candidates = recipients.filter { it.keyId == info.decryptionKeyId }
            .ifEmpty { recipients.filter { it.keyId == WILDCARD_KEY_ID } }
        var result = decryptBody(card, info, candidates.first())
        for (candidate in candidates.drop(1)) {
            val error = (result as? Outcome.Err)?.error ?: break
            val maybeAnotherKey = error is CardStatusError || error is MalformedMessage || error is UnsupportedMessage
            if (!maybeAnotherKey) break
            result = decryptBody(card, info, candidate)
        }
        val packets = result.ifError { return it.err() }
        try {
            return readContent(packets)
        } finally {
            packets.fill(0)
        }
    }

    /**
     * Decrypts the whole body, and returns it only if it passes the integrity check. The packets inside are not parsed
     * until then, so tampering can't reach the parser or show up as another error.
     */
    private fun decryptBody(
        card: OpenPgpCard,
        info: CardInfo,
        recipient: PGPPublicKeyEncryptedData,
    ): Outcome<ByteArray, DecryptError> =
        CardPublicKeyDataDecryptorFactory(card, info).use { factory ->
            SecretBuffer().use { buffer ->
                try {
                    buffer.readFrom(recipient.getDataStream(factory))
                    if (recipient.isIntegrityProtected && !recipient.verify()) {
                        IntegrityCheckFailed.err()
                    } else {
                        buffer.toByteArray().ok()
                    }
                } catch (e: PGPException) {
                    (factory.failure ?: malformed(e)).err()
                } catch (e: IOException) {
                    // Decryption itself can't fail, so this is about the framing of the encrypted packet.
                    malformed(e).err()
                }
            }
        }

    /** Reads the literal data in the decrypted [packets]. Errors must not reveal content, so they have no message. */
    private fun readContent(packets: ByteArray): Outcome<Plaintext, DecryptError> =
        try {
            var content = firstPacket(packets.inputStream())
            if (content is PGPCompressedData) content = firstPacket(content.dataStream)
            when (content) {
                is PGPLiteralData -> SecretBuffer().use { buffer ->
                    buffer.readFrom(content.inputStream)
                    Plaintext(buffer.toByteArray()).ok()
                }
                null -> MalformedMessage("No content").err()
                else -> UnsupportedMessage("Content is ${content::class.java.simpleName}").err()
            }
        } catch (e: IOException) {
            malformedContent(e).err()
        } catch (e: PGPException) {
            malformedContent(e).err()
        } catch (e: RuntimeException) {
            // As in [parse]: unchecked exceptions on malformed packets.
            malformedContent(e).err()
        }

    private fun firstPacket(input: InputStream): Any? {
        val objects = PGPObjectFactory(input, BcKeyFingerprintCalculator())
        return generateSequence { objects.nextObject() }.firstOrNull { it !is PGPMarker }
    }

    private val PGPPublicKeyEncryptedData.keyId: Long get() = keyIdentifier.keyId

    private fun malformed(e: Exception) = MalformedMessage("${e::class.java.simpleName}: ${e.message}")

    private fun malformedContent(e: Exception) = MalformedMessage("Unreadable content: ${e::class.java.simpleName}")
}

/** A growing buffer for decrypted bytes that zeroes every array it used, on growth and on [close]. */
internal class SecretBuffer(initialCapacity: Int = 4096) : AutoCloseable {
    private var bytes = ByteArray(initialCapacity)
    private var size = 0

    internal val backingArrayForTest: ByteArray get() = bytes

    /**
     * Appends all of [input]. Reads single bytes, because Bouncy Castle's stream for integrity-protected data copies
     * larger reads through a buffer that can't be zeroed.
     */
    fun readFrom(input: InputStream) {
        while (true) {
            val byte = input.read()
            if (byte < 0) return
            if (size == bytes.size) {
                val old = bytes
                bytes = old.copyOf(maxOf(size * 2, 16))
                old.fill(0)
            }
            bytes[size++] = byte.toByte()
        }
    }

    fun toByteArray(): ByteArray = bytes.copyOf(size)

    override fun close() = bytes.fill(0)
}
