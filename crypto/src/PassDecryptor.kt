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
import org.bouncycastle.bcpg.BCPGInputStream
import org.bouncycastle.bcpg.PacketTags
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

/**
 * Decrypts entries with the card behind [session]. Messages are untrusted input: a small one can expand enormously, so
 * content larger than [maxContentBytes] is [UnsupportedMessage].
 */
class PassDecryptor(
    private val session: CardSession,
    private val maxContentBytes: Int = 16 * 1024 * 1024,
) {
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

        var unused: List<PGPPublicKeyEncryptedData>? = recipients
        return session.withUnlockedCard(recipients.map { it.keyId }.toSet(), PinPurpose.DECRYPT) { card, info ->
            // Reading one uses up its data, so when this runs again, it starts from the message.
            val fresh = unused ?: parse(ciphertext).ifError { return@withUnlockedCard it.err() }
                .filterIsInstance<PGPPublicKeyEncryptedData>()
            unused = null
            decryptWith(card, info, fresh)
        }.ifError { return it.err() }
    }

    /** Whether [ciphertext] is integrity protected, by MDC or AEAD, judging by the type of its data packet. */
    fun isIntegrityProtected(ciphertext: Ciphertext): Outcome<Boolean, MalformedMessage> =
        parse(ciphertext).map { message ->
            val body = message.encryptedData
            body is SymmetricEncIntegrityPacket || body is AEADEncDataPacket
        }

    /**
     * The IDs of the keys that [ciphertext] is encrypted to, with [WILDCARD_KEY_ID] for the hidden ones. Null when
     * something else than a key opens it too, which is a password.
     */
    fun recipientKeyIds(ciphertext: Ciphertext): Outcome<Set<Long>?, MalformedMessage> =
        parse(ciphertext).map { message ->
            val keys = message.filterIsInstance<PGPPublicKeyEncryptedData>()
            if (keys.size == message.size()) keys.mapTo(HashSet()) { it.keyId } else null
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
                    // Needs no limit: this is no larger than the ciphertext. Only what is inside can expand.
                    buffer.readFrom(recipient.getDataStream(factory)).ifError { return it.err() }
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
            var content = firstPacket(packets.inputStream()).ifError { return it.err() }
            if (content is PGPCompressedData) content = firstPacket(content.dataStream).ifError { return it.err() }
            when (content) {
                is PGPLiteralData -> SecretBuffer().use { buffer ->
                    buffer.readFrom(content.inputStream, maxContentBytes).map { Plaintext(buffer.toByteArray()) }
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

    /**
     * The first packet that isn't a marker, or `null` at the end of [input]. Only literal and compressed data are
     * parsed, since they are streams. Bouncy Castle reads other packets into memory, however large they expand.
     */
    private fun firstPacket(input: InputStream): Outcome<Any?, DecryptError> {
        val packets = BCPGInputStream.wrap(input)
        val objects = PGPObjectFactory(packets, BcKeyFingerprintCalculator())
        while (true) {
            when (val tag = packets.nextPacketTag()) {
                PacketTags.MARKER -> check(objects.nextObject() is PGPMarker)
                PacketTags.LITERAL_DATA, PacketTags.COMPRESSED_DATA, END_OF_INPUT -> return objects.nextObject().ok()
                in UNSUPPORTED_CONTENT -> return UnsupportedMessage("Content is packet type $tag").err()
                else -> return MalformedMessage("Unreadable content: packet type $tag").err()
            }
        }
    }

    private val PGPPublicKeyEncryptedData.keyId: Long get() = keyIdentifier.keyId

    private fun malformed(e: Exception) = MalformedMessage("${e::class.java.simpleName}: ${e.message}")

    private fun malformedContent(e: Exception) = MalformedMessage("Unreadable content: ${e::class.java.simpleName}")

    private companion object {
        /** What [BCPGInputStream.nextPacketTag] returns at the end. */
        const val END_OF_INPUT = -1

        /** Packets that can start a valid message, signed or encrypted once more, which `pass` never writes. */
        val UNSUPPORTED_CONTENT = setOf(
            PacketTags.SIGNATURE,
            PacketTags.ONE_PASS_SIGNATURE,
            PacketTags.PUBLIC_KEY_ENC_SESSION,
            PacketTags.SYMMETRIC_KEY_ENC_SESSION,
            PacketTags.SYMMETRIC_KEY_ENC,
            PacketTags.SYM_ENC_INTEGRITY_PRO,
            PacketTags.AEAD_ENC_DATA,
        )
    }
}

/** A growing buffer for decrypted bytes that zeroes every array it used, on growth and on [close]. */
internal class SecretBuffer(initialCapacity: Int = 4096) : AutoCloseable {
    private var bytes = ByteArray(initialCapacity)
    private var size = 0

    internal val backingArrayForTest: ByteArray get() = bytes

    /**
     * Appends all of [input], or stops with an error when the buffer would exceed [limit] bytes. Reads single bytes,
     * because Bouncy Castle's stream for integrity-protected data copies larger reads through a buffer that can't be
     * zeroed.
     */
    fun readFrom(input: InputStream, limit: Int = Int.MAX_VALUE): Outcome<Unit, UnsupportedMessage> {
        while (true) {
            val byte = input.read()
            if (byte < 0) return Unit.ok()
            if (size >= limit) return UnsupportedMessage("Content is larger than the limit").err()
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
