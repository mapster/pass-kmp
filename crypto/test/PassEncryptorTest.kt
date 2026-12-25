package no.rosbach.pass.crypto

import no.rosbach.pass.cardsim.TestKey
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.crypto.SubkeyState
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.RecipientExpired
import no.rosbach.pass.core.errors.RecipientNotFound
import no.rosbach.pass.core.errors.RecipientRevoked
import no.rosbach.pass.core.errors.RecipientUntrusted
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.keys.KeyInspector
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.crypto.keys.TEST_KEY_BITS
import no.rosbach.pass.crypto.keys.withoutIssuer
import org.bouncycastle.bcpg.BCPGInputStream
import org.bouncycastle.bcpg.HashAlgorithmTags
import org.bouncycastle.bcpg.PublicKeyEncSessionPacket
import org.bouncycastle.bcpg.SymmetricEncIntegrityPacket
import org.bouncycastle.bcpg.SymmetricKeyAlgorithmTags
import org.bouncycastle.bcpg.sig.KeyFlags
import org.bouncycastle.openpgp.PGPEncryptedDataList
import org.bouncycastle.openpgp.PGPLiteralData
import org.bouncycastle.openpgp.PGPObjectFactory
import org.bouncycastle.openpgp.PGPPublicKey
import org.bouncycastle.openpgp.PGPPublicKeyEncryptedData
import org.bouncycastle.openpgp.PGPPublicKeyRing
import org.bouncycastle.openpgp.PGPSignature
import org.bouncycastle.openpgp.PGPSignatureGenerator
import org.bouncycastle.openpgp.PGPSignatureSubpacketGenerator
import org.bouncycastle.openpgp.operator.bc.BcKeyFingerprintCalculator
import org.bouncycastle.openpgp.operator.bc.BcPGPContentSignerBuilder
import org.bouncycastle.openpgp.operator.bc.BcPublicKeyDataDecryptorFactory
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

class PassEncryptorTest {
    private val now = Instant.parse("2026-01-01T12:00:00Z")
    private val created = now - 100.days
    private val fixedClock = object : Clock {
        override fun now() = now
    }
    private val plaintext = Plaintext("example-password\nlogin: test\n".encodeToByteArray())

    /** [expiresIn] is relative to [now]; null means never. */
    private fun key(
        expiresIn: Duration? = 200.days,
        revoked: Boolean = false,
        primaryExpiresIn: Duration? = null,
    ): TestKey = TestKeys.rsa(
        bits = TEST_KEY_BITS,
        keyCreated = created,
        encryptionExpiresAfter = expiresIn?.plus(100.days),
        revokeEncryption = revoked,
        primaryExpiresAfter = primaryExpiresIn?.plus(100.days),
    )

    private val TestKey.encryptionHexId get() = encryptionKeyId.toHexString(HexFormat.UpperCase)

    private fun encryptor(vararg keys: TestKey) =
        PassEncryptor(keyringOf(*keys), keys.map { it.primaryFingerprint }.toSet(), fixedClock)

    private fun keyringOf(vararg keys: TestKey) = PublicKeyring.of(*keys.map { it.publicRing }.toTypedArray())

    private fun TestKey.encryptToSelf(vararg acceptedExpired: String) =
        encryptor(this).encrypt(plaintext, listOf(recipient), acceptedExpired.toSet())

    private fun encryptedData(message: Ciphertext): List<PGPPublicKeyEncryptedData> {
        val objects = PGPObjectFactory(message.bytes, BcKeyFingerprintCalculator())
        val list = assertIs<PGPEncryptedDataList>(objects.nextObject())
        return list.asSequence().map { assertIs<PGPPublicKeyEncryptedData>(it) }.toList()
    }

    private fun recipientKeyIds(message: Ciphertext): List<Long> = encryptedData(message).map { it.keyIdentifier.keyId }

    @Test
    fun `the output is binary`() {
        val message = key().encryptToSelf().throwIfError()

        assertTrue(message.bytes[0] < 0, "bit 7 of the first byte must be set")
    }

    @Test
    fun `there is one session key packet per recipient, for its encryption subkey`() {
        val alice = key()
        val bob = key()

        val message = encryptor(alice, bob)
            .encrypt(plaintext, listOf(alice.recipient, bob.recipient))
            .throwIfError()

        assertEquals(listOf(alice.encryptionKeyId, bob.encryptionKeyId), recipientKeyIds(message))
    }

    @Test
    fun `the data packet is SEIPD v1`() {
        val message = key().encryptToSelf().throwIfError()

        assertTrue(encryptedData(message).single().isIntegrityProtected)
        val packets = BCPGInputStream(message.bytes.inputStream())
        assertIs<PublicKeyEncSessionPacket>(packets.readPacket())
        assertEquals(1, assertIs<SymmetricEncIntegrityPacket>(packets.readPacket()).version)
    }

    @Test
    fun `every recipient can decrypt the uncompressed, unnamed binary literal`() {
        val alice = key()
        val bob = key()
        val message = encryptor(alice, bob)
            .encrypt(plaintext, listOf(alice.recipient, bob.recipient))
            .throwIfError()

        for ([index, recipient] in listOf(alice, bob).withIndex()) {
            val data = encryptedData(message)[index]
            val privateKey = recipient.secretRing.getSecretKey(recipient.encryptionKeyId).extractPrivateKey(null)
            val decryptor = BcPublicKeyDataDecryptorFactory(privateKey)
            assertEquals(SymmetricKeyAlgorithmTags.AES_256, data.getSymmetricAlgorithm(decryptor))

            val content = PGPObjectFactory(data.getDataStream(decryptor), BcKeyFingerprintCalculator())
            val literal = assertIs<PGPLiteralData>(content.nextObject())
            assertEquals(PGPLiteralData.BINARY.code, literal.format)
            assertEquals("", literal.fileName)
            assertContentEquals(plaintext.bytes, literal.inputStream.readBytes())
            assertTrue(data.verify())
        }
    }

    @Test
    fun `a key outside the trusted set is RecipientUntrusted`() {
        val key = key()
        val encryptor = PassEncryptor(keyringOf(key), setOf(key().primaryFingerprint), fixedClock)

        assertEquals(
            RecipientUntrusted("test@example.invalid", key.primaryFingerprint).err(),
            encryptor.encrypt(plaintext, listOf("test@example.invalid"), setOf(key.encryptionHexId)),
        )
    }

    @Test
    fun `an unknown recipient is RecipientNotFound`() {
        assertEquals(
            RecipientNotFound("nobody@example.invalid").err(),
            encryptor(key()).encrypt(plaintext, listOf("nobody@example.invalid")),
        )
    }

    @Test
    fun `a key without an encryption subkey is RecipientNotFound`() {
        val key = key()
        val primaryOnly = PublicKeyring.of(PGPPublicKeyRing(listOf(key.publicRing.publicKey)))

        assertEquals(
            RecipientNotFound(key.recipient).err(),
            PassEncryptor(primaryOnly, setOf(key.primaryFingerprint), fixedClock)
                .encrypt(plaintext, listOf(key.recipient), setOf(key.encryptionHexId)),
        )
    }

    @Test
    fun `the first failing recipient decides the error`() {
        val valid = key()
        val expired = key(expiresIn = (-10).days)
        val recipients = listOf(valid.recipient, expired.recipient, "nobody@example.invalid")

        assertEquals(
            RecipientExpired(expired.recipient, expired.encryptionHexId, now - 10.days).err(),
            encryptor(valid, expired).encrypt(plaintext, recipients),
        )
    }

    @Test
    fun `an expired subkey is RecipientExpired with the expiry`() {
        val key = key(expiresIn = (-10).days)

        assertEquals(
            RecipientExpired(key.recipient, key.encryptionHexId, now - 10.days).err(),
            key.encryptToSelf(),
        )
    }

    @Test
    fun `a subkey expiring exactly now is RecipientExpired`() {
        val key = key(expiresIn = 0.days)

        assertEquals(RecipientExpired(key.recipient, key.encryptionHexId, now).err(), key.encryptToSelf())
    }

    @Test
    fun `an expired primary makes the recipient expired`() {
        val key = key(primaryExpiresIn = (-5).days)

        assertEquals(
            RecipientExpired(key.recipient, key.encryptionHexId, now - 5.days).err(),
            key.encryptToSelf(),
        )
    }

    @Test
    fun `an expired subkey is used when it was accepted`() {
        val key = key(expiresIn = (-10).days)

        val message = key.encryptToSelf(key.encryptionHexId).throwIfError()

        assertEquals(listOf(key.encryptionKeyId), recipientKeyIds(message))
    }

    @Test
    fun `accepting one expired subkey doesn't accept another`() {
        val [first, second] = List(2) { key(expiresIn = (-10).days) }
        val recipients = listOf(first.recipient, second.recipient)
        val ids = listOf(first.encryptionHexId, second.encryptionHexId)
        fun encrypt(vararg accepted: String) = encryptor(first, second).encrypt(plaintext, recipients, accepted.toSet())

        assertEquals(RecipientExpired(second.recipient, ids[1], now - 10.days).err(), encrypt(ids[0]))
        assertEquals(RecipientExpired(first.recipient, ids[0], now - 10.days).err(), encrypt(ids[1]))
        val message = encrypt(ids[0], ids[1]).throwIfError()
        assertEquals(listOf(first.encryptionKeyId, second.encryptionKeyId), recipientKeyIds(message))
    }

    @Test
    fun `accepting what isn't expired, or isn't a recipient, changes nothing`() {
        val [valid, expired] = key() to key(expiresIn = (-10).days)

        val message = encryptor(valid, expired)
            .encrypt(plaintext, listOf(valid.recipient), setOf(valid.encryptionHexId, expired.encryptionHexId, "other"))

        assertEquals(listOf(valid.encryptionKeyId), recipientKeyIds(message.throwIfError()))
    }

    @Test
    fun `a revoked subkey is RecipientRevoked even when it was accepted`() {
        val key = key(revoked = true)

        assertEquals(
            RecipientRevoked(key.recipient, key.encryptionHexId).err(),
            key.encryptToSelf(key.encryptionHexId),
        )
    }

    @Test
    fun `a newer valid subkey is chosen over an expired one`() {
        val old = key(expiresIn = (-10).days)
        val [key, newKeyId] = old.withSecondEncryptionSubkey(expiresIn = 200.days)

        // The valid one wins, whether or not the expired one was accepted.
        for (accepted in listOf(emptyArray(), arrayOf(old.encryptionHexId))) {
            assertEquals(listOf(newKeyId), recipientKeyIds(key.encryptToSelf(*accepted).throwIfError()))
        }
    }

    @Test
    fun `a newer one-year subkey is chosen over an old one that never expires`() {
        val [key, newerId] = key(expiresIn = null).withSecondEncryptionSubkey(expiresIn = 315.days, age = 50.days)

        assertEquals(listOf(newerId), recipientKeyIds(key.encryptToSelf().throwIfError()))
        assertEquals(SubkeyState.Valid(newerId.toHexString(HexFormat.UpperCase), now + 315.days), encryptionHealth(key))
    }

    @Test
    fun `an older valid subkey is chosen over a newer expired one`() {
        val old = key(expiresIn = 100.days)
        val [key, expiredId] = old.withSecondEncryptionSubkey(expiresIn = (-10).days, age = 50.days)

        for (accepted in listOf(emptyArray(), arrayOf(expiredId.toHexString(HexFormat.UpperCase)))) {
            assertEquals(listOf(old.encryptionKeyId), recipientKeyIds(key.encryptToSelf(*accepted).throwIfError()))
        }
        assertEquals(SubkeyState.Valid(old.encryptionHexId, now + 100.days), encryptionHealth(key))
    }

    @Test
    fun `the newest subkey is chosen when all are expired`() {
        val [key, newerId] = key(expiresIn = (-10).days)
            .withSecondEncryptionSubkey(expiresIn = (-20).days, age = 50.days)

        assertEquals(
            RecipientExpired(key.recipient, newerId.toHexString(HexFormat.UpperCase), now - 20.days).err(),
            key.encryptToSelf(),
        )
        val message = key.encryptToSelf(newerId.toHexString(HexFormat.UpperCase))
        assertEquals(listOf(newerId), recipientKeyIds(message.throwIfError()))
    }

    @Test
    fun `a revoked primary is RecipientRevoked even when it was accepted`() {
        val key = key()
        val revocation = key.primaryRevocation()

        for ([name, signature] in mapOf("with issuer" to revocation, "without issuer" to revocation.withoutIssuer())) {
            val primary = PGPPublicKey.addCertification(key.publicRing.publicKey, signature)
            val revoked = TestKey(key.secretRing, PGPPublicKeyRing.insertPublicKey(key.publicRing, primary))

            for (accepted in listOf(emptyArray(), arrayOf(key.encryptionHexId))) {
                assertEquals(
                    RecipientRevoked(key.recipient, key.encryptionHexId).err(),
                    revoked.encryptToSelf(*accepted),
                    name,
                )
            }
        }
    }

    @Test
    fun `a revoked subkey is skipped for an expired one`() {
        val [key, expiredId] = key(revoked = true).withSecondEncryptionSubkey(expiresIn = (-10).days)

        assertEquals(
            RecipientExpired(key.recipient, expiredId.toHexString(HexFormat.UpperCase), now - 10.days).err(),
            key.encryptToSelf(),
        )
        val message = key.encryptToSelf(expiredId.toHexString(HexFormat.UpperCase))
        assertEquals(listOf(expiredId), recipientKeyIds(message.throwIfError()))
    }

    @Test
    fun `key health describes the subkey that is encrypted to for a renewed key`() {
        val key = TestKeys.renewed(key(expiresIn = (-10).days), 300.days, signedAt = now - 20.days)

        assertEquals(SubkeyState.Valid(key.encryptionHexId, now + 200.days), encryptionHealth(key))
        assertEquals(listOf(key.encryptionKeyId), recipientKeyIds(key.encryptToSelf().throwIfError()))
    }

    @Test
    fun `key health describes the subkey that is encrypted to for an expired and a valid subkey`() {
        val [key, validId] = key(expiresIn = (-10).days).withSecondEncryptionSubkey(expiresIn = 200.days)

        assertEquals(SubkeyState.Valid(validId.toHexString(HexFormat.UpperCase), now + 200.days), encryptionHealth(key))
        assertEquals(listOf(validId), recipientKeyIds(key.encryptToSelf().throwIfError()))
    }

    private fun encryptionHealth(key: TestKey): SubkeyState =
        KeyInspector.health(key.recipient, key.publicRing, now, warnWithin = 60.days).encryption

    @Test
    fun `no recipients is a programmer error`() {
        assertFailsWith<IllegalArgumentException> { encryptor(key()).encrypt(plaintext, emptyList()) }
    }

    private fun TestKey.primaryRevocation(): PGPSignature = PGPSignatureGenerator(
        BcPGPContentSignerBuilder(publicRing.publicKey.algorithm, HashAlgorithmTags.SHA256),
        publicRing.publicKey,
    ).apply {
        init(PGPSignature.KEY_REVOCATION, secretRing.secretKey.extractPrivateKey(null))
    }.generateCertification(publicRing.publicKey)

    /** The key with another encryption subkey after its own, created [age] before [now], and the new subkey's ID. */
    private fun TestKey.withSecondEncryptionSubkey(
        expiresIn: Duration?,
        age: Duration = 100.days,
    ): Pair<TestKey, Long> {
        val donor = TestKeys.rsa(bits = TEST_KEY_BITS, keyCreated = now - age)
        val donated = donor.publicRing.getPublicKey(donor.encryptionKeyId)
        val unbound = donated.getSignaturesOfType(PGPSignature.SUBKEY_BINDING).asSequence().toList()
            .fold(donated) { subkey, signature -> PGPPublicKey.removeCertification(subkey, signature) }

        val primary = publicRing.publicKey
        val binding = PGPSignatureGenerator(
            BcPGPContentSignerBuilder(primary.algorithm, HashAlgorithmTags.SHA256),
            primary,
        ).apply {
            init(PGPSignature.SUBKEY_BINDING, secretRing.secretKey.extractPrivateKey(null))
            setHashedSubpackets(
                PGPSignatureSubpacketGenerator().apply {
                    setSignatureCreationTime(true, Date((now - age).toEpochMilliseconds()))
                    setKeyFlags(true, KeyFlags.ENCRYPT_COMMS or KeyFlags.ENCRYPT_STORAGE)
                    if (expiresIn != null) setKeyExpirationTime(true, (expiresIn + age).inWholeSeconds)
                }.generate(),
            )
        }.generateCertification(primary, unbound)

        val ring = PGPPublicKeyRing.insertPublicKey(publicRing, PGPPublicKey.addCertification(unbound, binding))
        return TestKey(secretRing, ring) to unbound.keyID
    }
}
