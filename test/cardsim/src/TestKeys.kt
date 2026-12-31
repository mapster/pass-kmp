package no.rosbach.pass.cardsim

import no.rosbach.pass.core.crypto.Fingerprint
import org.bouncycastle.bcpg.ArmoredOutputStream
import org.bouncycastle.bcpg.HashAlgorithmTags
import org.bouncycastle.bcpg.PublicKeyAlgorithmTags
import org.bouncycastle.bcpg.PublicKeyPacket
import org.bouncycastle.bcpg.SymmetricKeyAlgorithmTags
import org.bouncycastle.bcpg.sig.Features
import org.bouncycastle.bcpg.sig.KeyFlags
import org.bouncycastle.bcpg.sig.RevocationReasonTags
import org.bouncycastle.crypto.generators.RSAKeyPairGenerator
import org.bouncycastle.crypto.params.RSAKeyGenerationParameters
import org.bouncycastle.openpgp.PGPKeyPair
import org.bouncycastle.openpgp.PGPKeyRingGenerator
import org.bouncycastle.openpgp.PGPPublicKey
import org.bouncycastle.openpgp.PGPPublicKeyRing
import org.bouncycastle.openpgp.PGPSecretKeyRing
import org.bouncycastle.openpgp.PGPSignature
import org.bouncycastle.openpgp.PGPSignatureGenerator
import org.bouncycastle.openpgp.PGPSignatureSubpacketGenerator
import org.bouncycastle.openpgp.PGPSignatureSubpacketVector
import org.bouncycastle.openpgp.PGPUtil
import org.bouncycastle.openpgp.operator.bc.BcKeyFingerprintCalculator
import org.bouncycastle.openpgp.operator.bc.BcPGPContentSignerBuilder
import org.bouncycastle.openpgp.operator.bc.BcPGPDigestCalculatorProvider
import org.bouncycastle.openpgp.operator.bc.BcPGPKeyPair
import java.io.ByteArrayOutputStream
import java.security.SecureRandom
import java.util.Date
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/** A throwaway OpenPGP key without a passphrase. [publicRing] is the public half of [secretRing]. */
class TestKey(val secretRing: PGPSecretKeyRing, val publicRing: PGPPublicKeyRing) {
    val primaryFingerprint: Fingerprint = Fingerprint.of(publicRing.publicKey.fingerprint)

    /** This key as a `.gpg-id` line: its primary fingerprint. */
    val recipient: String get() = primaryFingerprint.hex

    /** Key ID of the first subkey bound with an encryption flag. */
    val encryptionKeyId: Long =
        requireNotNull(subkeyWithFlag(ENCRYPTION_FLAGS)) { "The key has no encryption subkey" }.keyID

    internal val authenticationKey: PGPPublicKey?
        get() = subkeyWithFlag(KeyFlags.AUTHENTICATION)

    fun publicArmored(): ByteArray = armor(publicRing.encoded)

    fun secretArmored(): ByteArray = armor(secretRing.encoded)

    private fun subkeyWithFlag(flags: Int): PGPPublicKey? =
        publicRing.publicKeys.asSequence().filterNot { it.isMasterKey }.firstOrNull { subkey ->
            subkey.getSignaturesOfType(PGPSignature.SUBKEY_BINDING).asSequence()
                .any { (it.hashedSubPackets?.keyFlags ?: 0) and flags != 0 }
        }

    private fun armor(encoded: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        ArmoredOutputStream(out).use { it.write(encoded) }
        return out.toByteArray()
    }

    companion object {
        /** Loads an armored secret key that has no passphrase. */
        fun loadSecret(armored: ByteArray): TestKey {
            val secretRing = PGPUtil.getDecoderStream(armored.inputStream()).use {
                PGPSecretKeyRing(it, BcKeyFingerprintCalculator())
            }
            return TestKey(secretRing, secretRing.toCertificate())
        }
    }
}

/** Generates [TestKey]s. Signatures carry explicit creation times, so a key can be created already expired. */
object TestKeys {
    private val random = SecureRandom()

    /**
     * An RSA key with a certify-and-sign primary, an encryption subkey and, unless [withAuthenticationSubkey] is
     * false, an authentication subkey that never expires. [encryptionExpiresAfter] and [primaryExpiresAfter] are
     * relative to [keyCreated]; null means never.
     */
    fun rsa(
        bits: Int = 2048,
        uid: String = "pass-kmp test <test@example.invalid>",
        keyCreated: Instant = Clock.System.now() - 1.days,
        encryptionExpiresAfter: Duration? = 365.days,
        revokeEncryption: Boolean = false,
        withAuthenticationSubkey: Boolean = true,
        primaryExpiresAfter: Duration? = null,
    ): TestKey {
        val created = keyCreated.toDate()
        val primary = rsaKeyPair(bits, created)
        val encryption = rsaKeyPair(bits, created)

        val generator = PGPKeyRingGenerator(
            PGPSignature.POSITIVE_CERTIFICATION,
            primary,
            uid,
            BcPGPDigestCalculatorProvider().get(HashAlgorithmTags.SHA1),
            subpackets(created) {
                setKeyFlags(true, KeyFlags.CERTIFY_OTHER or KeyFlags.SIGN_DATA)
                setExpiry(primaryExpiresAfter)
                setPreferredSymmetricAlgorithms(false, intArrayOf(SymmetricKeyAlgorithmTags.AES_256))
                setPreferredHashAlgorithms(false, intArrayOf(HashAlgorithmTags.SHA256))
                setFeature(false, Features.FEATURE_MODIFICATION_DETECTION)
            },
            null,
            signerBuilder(primary.publicKey),
            null,
        )
        generator.addSubKey(encryption, encryptionBinding(created, encryptionExpiresAfter), null)
        if (withAuthenticationSubkey) {
            generator.addSubKey(
                rsaKeyPair(bits, created),
                subpackets(created) { setKeyFlags(true, KeyFlags.AUTHENTICATION) },
                null,
            )
        }

        val secretRing = generator.generateSecretKeyRing()
        val key = TestKey(secretRing, secretRing.toCertificate())
        if (!revokeEncryption) return key
        return key.withEncryptionSignature(
            PGPSignature.SUBKEY_REVOCATION,
            subpackets(created) { setRevocationReason(false, RevocationReasonTags.KEY_RETIRED, "") },
        )
    }

    /**
     * The same keys as [key], with a second binding signature on the encryption subkey, made at [signedAt].
     * [newEncryptionExpiresAfter] is relative to the subkey's creation time, as in [rsa], not to [signedAt].
     */
    fun renewed(key: TestKey, newEncryptionExpiresAfter: Duration, signedAt: Instant): TestKey =
        key.withEncryptionSignature(
            PGPSignature.SUBKEY_BINDING,
            encryptionBinding(signedAt.toDate(), newEncryptionExpiresAfter),
        )

    /** Adds a signature of [type] by the primary key over the encryption subkey. */
    private fun TestKey.withEncryptionSignature(type: Int, hashed: PGPSignatureSubpacketVector): TestKey {
        val primary = secretRing.publicKey
        val generator = PGPSignatureGenerator(signerBuilder(primary), primary)
        generator.init(type, secretRing.secretKey.extractPrivateKey(null))
        generator.setHashedSubpackets(hashed)

        val subkey = publicRing.getPublicKey(encryptionKeyId)
        val signed = PGPPublicKey.addCertification(subkey, generator.generateCertification(primary, subkey))
        val newPublicRing = PGPPublicKeyRing.insertPublicKey(publicRing, signed)
        return TestKey(PGPSecretKeyRing.replacePublicKeys(secretRing, newPublicRing), newPublicRing)
    }

    private fun encryptionBinding(signedAt: Date, expiresAfter: Duration?): PGPSignatureSubpacketVector =
        subpackets(signedAt) {
            setKeyFlags(true, ENCRYPTION_FLAGS)
            setExpiry(expiresAfter)
        }

    private fun PGPSignatureSubpacketGenerator.setExpiry(expiresAfter: Duration?) {
        if (expiresAfter == null) return
        // An expiration time of 0 means "never" in OpenPGP, so a shorter duration can't be expressed.
        require(expiresAfter.inWholeSeconds > 0) { "Expiry must be at least one second" }
        setKeyExpirationTime(true, expiresAfter.inWholeSeconds)
    }

    private fun subpackets(
        signedAt: Date,
        configure: PGPSignatureSubpacketGenerator.() -> Unit,
    ): PGPSignatureSubpacketVector =
        PGPSignatureSubpacketGenerator().apply {
            setSignatureCreationTime(true, signedAt)
            configure()
        }.generate()

    private fun signerBuilder(primary: PGPPublicKey) =
        BcPGPContentSignerBuilder(primary.algorithm, HashAlgorithmTags.SHA256)

    private fun rsaKeyPair(bits: Int, created: Date): PGPKeyPair {
        val generator = RSAKeyPairGenerator()
        generator.init(RSAKeyGenerationParameters(65537.toBigInteger(), random, bits, 100))
        return BcPGPKeyPair(
            PublicKeyPacket.VERSION_4,
            PublicKeyAlgorithmTags.RSA_GENERAL,
            generator.generateKeyPair(),
            created,
        )
    }

    /** OpenPGP timestamps have a resolution of one second. */
    private fun Instant.toDate(): Date = Date(epochSeconds * 1000)
}

private const val ENCRYPTION_FLAGS = KeyFlags.ENCRYPT_COMMS or KeyFlags.ENCRYPT_STORAGE
