package no.rosbach.pass.crypto

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.Fingerprint
import no.rosbach.pass.core.crypto.Plaintext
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
 * [trustedPrimaryFingerprints] are accepted, since key files are untrusted.
 */
class PassEncryptor(
    private val keyring: PublicKeyring,
    private val trustedPrimaryFingerprints: Set<Fingerprint>,
    private val clock: Clock = Clock.System,
) {
    /**
     * Encrypts [plaintext] to every one of [recipients] (`.gpg-id` specs, at least one), as binary OpenPGP. The first
     * recipient that can't be used decides the error. An expired subkey is only used when its ID
     * is in [acceptedExpired], and a revoked one never.
     */
    fun encrypt(
        plaintext: Plaintext,
        recipients: List<String>,
        acceptedExpired: Set<String> = emptySet(),
    ): Outcome<Ciphertext, EncryptError> {
        require(recipients.isNotEmpty()) { "At least one recipient is required" }
        val now = clock.now()
        val keys = recipients.map { spec -> encryptionKey(spec, now, acceptedExpired).ifError { return it.err() } }
        return encryptTo(keys, plaintext, now).ok()
    }

    private fun encryptionKey(
        spec: String,
        now: Instant,
        acceptedExpired: Set<String>,
    ): Outcome<PGPPublicKey, EncryptError> {
        val ring = keyring.resolve(spec) ?: return RecipientNotFound(spec).err()
        val fingerprint = Fingerprint.of(ring.publicKey.fingerprint)
        if (fingerprint !in trustedPrimaryFingerprints) return RecipientUntrusted(spec, fingerprint).err()

        // A key with nothing to encrypt to is as good as absent.
        val best = KeyInspector.bestSubkey(ring, SubkeyUsage.ENCRYPTION, now) ?: return RecipientNotFound(spec).err()
        if (best.revoked) return RecipientRevoked(spec, best.keyId).err()

        val expiry = best.expiresAt
        if (expiry != null && best.isExpired(now) && best.keyId !in acceptedExpired) {
            return RecipientExpired(spec, best.keyId, expiry).err()
        }
        return best.key.ok()
    }

    private fun encryptTo(keys: List<PGPPublicKey>, plaintext: Plaintext, now: Instant): Ciphertext {
        val content = plaintext.bytes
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
                .open(encrypted, PGPLiteralData.BINARY, "", content.size.toLong(), Date(now.toEpochMilliseconds()))
                .use { it.write(content) }
        }
        return Ciphertext(message.toByteArray())
    }

    private companion object {
        const val BUFFER_SIZE = 4096
    }
}
