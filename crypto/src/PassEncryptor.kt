package no.rosbach.pass.crypto

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.EncryptError
import no.rosbach.pass.core.errors.RecipientExpired
import no.rosbach.pass.core.errors.RecipientNotFound
import no.rosbach.pass.core.errors.RecipientRevoked
import no.rosbach.pass.core.errors.RecipientUntrusted
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import no.rosbach.pass.crypto.keys.KeyInspector
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.crypto.keys.SubkeyUsage
import org.bouncycastle.bcpg.SymmetricKeyAlgorithmTags
import org.bouncycastle.openpgp.PGPEncryptedDataGenerator
import org.bouncycastle.openpgp.PGPLiteralData
import org.bouncycastle.openpgp.PGPLiteralDataGenerator
import org.bouncycastle.openpgp.PGPPublicKey
import org.bouncycastle.openpgp.operator.bc.BcPGPDataEncryptorBuilder
import org.bouncycastle.openpgp.operator.bc.BcPublicKeyKeyEncryptionMethodGenerator
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.Date
import kotlin.time.Clock
import kotlin.time.Instant

/**
 * Encrypts entries to the recipients of a store. Only keys whose primary fingerprint is in
 * [trustedPrimaryFingerprints] (uppercase hex without spaces or `0x`) are accepted, since key files are untrusted.
 */
class PassEncryptor(
    private val keyring: PublicKeyring,
    private val trustedPrimaryFingerprints: Set<String>,
    private val clock: Clock = Clock.System,
) {
    /**
     * Encrypts [plaintext] to every one of [recipients] (`.gpg-id` specs, at least one), as binary OpenPGP. The first
     * recipient that can't be used decides the error. [allowExpired] permits expired keys, never revoked ones.
     */
    fun encrypt(
        plaintext: ByteArray,
        recipients: List<String>,
        allowExpired: Boolean,
    ): Outcome<ByteArray, EncryptError> {
        require(recipients.isNotEmpty()) { "At least one recipient is required" }
        val now = clock.now()
        val keys = recipients.map { spec -> encryptionKey(spec, now, allowExpired).ifError { return it.err() } }
        return encryptTo(keys, plaintext, now).ok()
    }

    private fun encryptionKey(spec: String, now: Instant, allowExpired: Boolean): Outcome<PGPPublicKey, EncryptError> {
        val ring = keyring.resolve(spec) ?: return RecipientNotFound(spec).err()
        val fingerprint = ring.publicKey.fingerprint.toHexString(HexFormat.UpperCase)
        if (fingerprint !in trustedPrimaryFingerprints) return RecipientUntrusted(spec, fingerprint).err()

        // A key with nothing to encrypt to is as good as absent.
        val best = KeyInspector.bestSubkey(ring, SubkeyUsage.ENCRYPTION, now) ?: return RecipientNotFound(spec).err()
        if (best.revoked) return RecipientRevoked(spec, best.keyId).err()

        val expiry = best.expiresAt
        if (expiry != null && best.isExpired(now) && !allowExpired) {
            return RecipientExpired(spec, best.keyId, expiry).err()
        }
        return best.key.ok()
    }

    private fun encryptTo(keys: List<PGPPublicKey>, plaintext: ByteArray, now: Instant): ByteArray {
        val random = SecureRandom()
        val encryption = PGPEncryptedDataGenerator(
            BcPGPDataEncryptorBuilder(SymmetricKeyAlgorithmTags.AES_256)
                .setWithIntegrityPacket(true)
                .setSecureRandom(random),
        )
        for (key in keys) {
            encryption.addMethod(BcPublicKeyKeyEncryptionMethodGenerator(key).setSecureRandom(random))
        }

        val message = ByteArrayOutputStream()
        encryption.open(message, ByteArray(BUFFER_SIZE)).use { encrypted ->
            PGPLiteralDataGenerator()
                .open(encrypted, PGPLiteralData.BINARY, "", plaintext.size.toLong(), Date(now.toEpochMilliseconds()))
                .use { it.write(plaintext) }
        }
        return message.toByteArray()
    }

    private companion object {
        const val BUFFER_SIZE = 4096
    }
}
