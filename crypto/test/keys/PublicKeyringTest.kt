package no.rosbach.pass.crypto.keys

import no.rosbach.pass.cardsim.TestKey
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Fingerprint
import no.rosbach.pass.core.crypto.SubkeyState
import no.rosbach.pass.core.errors.MalformedMessage
import no.rosbach.pass.core.throwIfError
import org.bouncycastle.bcpg.HashAlgorithmTags
import org.bouncycastle.openpgp.PGPPublicKey
import org.bouncycastle.openpgp.PGPPublicKeyRing
import org.bouncycastle.openpgp.PGPSignature
import org.bouncycastle.openpgp.PGPSignatureGenerator
import org.bouncycastle.openpgp.operator.bc.BcPGPContentSignerBuilder
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.ExperimentalPathApi
import kotlin.io.path.deleteRecursively
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

class PublicKeyringTest {
    private val directory: Path = Files.createTempDirectory("pass-kmp-keyring")

    @OptIn(ExperimentalPathApi::class)
    @AfterTest
    fun cleanUp() = directory.deleteRecursively()

    private fun file(name: String, content: ByteArray): Path =
        directory.resolve(name).also { it.writeBytes(content) }

    private fun PublicKeyring.fingerprintOf(spec: String): Fingerprint? =
        resolve(spec)?.publicKey?.fingerprint?.let(Fingerprint::of)

    @Test
    fun `loads armored and binary files`() {
        val keyring = PublicKeyring.load(
            listOf(file("a.asc", alice.publicArmored()), file("b.gpg", bob.publicRing.encoded)),
        )

        assertEquals(emptyList(), keyring.warnings)
        assertEquals(alice.primaryFingerprint, keyring.fingerprintOf(alice.recipient))
        assertEquals(bob.primaryFingerprint, keyring.fingerprintOf(bob.recipient))
    }

    @Test
    fun `loads several keys from one binary file`() {
        val keyring = PublicKeyring.load(listOf(file("all.gpg", alice.publicRing.encoded + bob.publicRing.encoded)))

        assertNotNull(keyring.resolve(alice.recipient))
        assertNotNull(keyring.resolve(bob.recipient))
    }

    @Test
    fun `loads several armored blocks from one file`() {
        val content = alice.publicArmored() + "\n".encodeToByteArray() + bob.publicArmored() + "\n".encodeToByteArray()
        val keyring = PublicKeyring.load(listOf(file("all.asc", content)))

        assertEquals(emptyList(), keyring.warnings)
        assertNotNull(keyring.resolve(alice.recipient))
        assertNotNull(keyring.resolve(bob.recipient))
    }

    @Test
    fun `resolves a fingerprint with spaces or a prefix`() {
        val keyring = PublicKeyring.of(bob.publicRing, alice.publicRing)
        val spaced = alice.recipient.chunked(4).joinToString(" ")

        assertEquals(alice.primaryFingerprint, keyring.fingerprintOf(spaced))
        assertEquals(alice.primaryFingerprint, keyring.fingerprintOf("0x" + alice.recipient.lowercase()))
    }

    @Test
    fun `resolves a long key ID with and without prefix`() {
        val keyring = PublicKeyring.of(bob.publicRing, alice.publicRing)
        val longId = alice.recipient.takeLast(16)

        assertEquals(alice.primaryFingerprint, keyring.fingerprintOf("0x$longId"))
        assertEquals(alice.primaryFingerprint, keyring.fingerprintOf(longId))
    }

    @Test
    fun `resolves a subkey ID to its ring`() {
        val keyring = PublicKeyring.of(bob.publicRing, alice.publicRing)

        assertEquals(alice.primaryFingerprint, keyring.fingerprintOf(alice.encryptionKeyId.toHexString()))
    }

    @Test
    fun `a subkey ID does not resolve to a ring that merely contains the subkey`() {
        val aliceSubkey = alice.publicRing.getPublicKey(alice.encryptionKeyId)
        val tampered = PGPPublicKeyRing.insertPublicKey(bob.publicRing, aliceSubkey)
        val subkeyId = alice.encryptionKeyId.toHexString()

        assertNull(PublicKeyring.of(tampered).resolve(subkeyId))
        assertEquals(
            alice.primaryFingerprint,
            PublicKeyring.of(tampered, alice.publicRing).fingerprintOf(subkeyId),
        )
    }

    @Test
    fun `resolves an email in a different case`() {
        val keyring = PublicKeyring.of(bob.publicRing, alice.publicRing)

        assertEquals(alice.primaryFingerprint, keyring.fingerprintOf("Test@Example.INVALID"))
        assertEquals(bob.primaryFingerprint, keyring.fingerprintOf("other@example.invalid"))
    }

    @Test
    fun `unknown and unsupported specs resolve to null`() {
        val keyring = PublicKeyring.of(alice.publicRing)
        val specs = listOf(
            "0".repeat(40),
            "0".repeat(16),
            "nobody@example.invalid",
            "est@example.invalid",
            "@",
            "pass-kmp test",
            alice.recipient.takeLast(8),
            "",
        )

        specs.forEach { assertNull(keyring.resolve(it), "spec '$it'") }
    }

    @Test
    fun `an unreadable file adds a warning and loading continues`() {
        val garbage = directory.resolve("garbage.asc").also { it.writeText("not a key") }
        val truncated = file("truncated.gpg", bob.publicRing.encoded.copyOf(100))
        val secret = file("secret.asc", bob.secretArmored())
        val missing = directory.resolve("missing.asc")

        val keyring = PublicKeyring.load(
            listOf(garbage, truncated, secret, missing, file("a.asc", alice.publicArmored())),
        )

        assertContentEquals(
            listOf("garbage.asc", "truncated.gpg", "secret.asc", "missing.asc"),
            keyring.warnings.map { it.substringBefore(": ") },
        )
        assertTrue(keyring.warnings.all { it.substringAfter(": ").isNotBlank() && '\n' !in it }, "${keyring.warnings}")
        assertNotNull(keyring.resolve(alice.recipient))
        assertNull(keyring.resolve(bob.recipient))
    }

    @Test
    fun `an old and a renewed file merge into one ring with the newer expiry`() {
        val renewed = TestKeys.renewed(alice, newEncryptionExpiresAfter = 700.days, signedAt = created + 300.days)
        val old = file("2025.asc", alice.publicArmored())
        val new = file("2026.asc", renewed.publicArmored())

        for (files in listOf(listOf(old, new), listOf(new, old))) {
            val keyring = PublicKeyring.load(files)
            val ring = assertNotNull(keyring.resolve(alice.recipient))
            val subkey = ring.getPublicKey(alice.encryptionKeyId)

            assertEquals(emptyList(), keyring.warnings)
            assertEquals(2, subkey.signatures.asSequence().count())
            assertEquals(
                SubkeyState.Valid(alice.encryptionKeyId.toHexString(HexFormat.UpperCase), created + 700.days),
                KeyInspector.health("alice", ring, now = created + 400.days, warnWithin = 60.days).encryption,
            )
        }
    }

    /** [key] with [uid] added and a signature about it by [certifiedBy]. */
    private fun withUserId(key: TestKey, uid: String, certifiedBy: TestKey, type: Int): PGPPublicKeyRing {
        val old = key.publicRing.publicKey
        val generator = PGPSignatureGenerator(
            BcPGPContentSignerBuilder(old.algorithm, HashAlgorithmTags.SHA256), certifiedBy.secretRing.publicKey,
        )
        generator.init(type, certifiedBy.secretRing.secretKey.extractPrivateKey(null))
        val primary = PGPPublicKey.addCertification(old, uid, generator.generateCertification(uid, old))
        return PGPPublicKeyRing.insertPublicKey(key.publicRing, primary)
    }

    @Test
    fun `an email only resolves to a key that has certified it itself`() {
        val email = "new@example.invalid"
        val uid = "pass-kmp test <$email>"
        val own = withUserId(alice, uid, alice, PGPSignature.POSITIVE_CERTIFICATION)
        val byOther = withUserId(alice, uid, bob, PGPSignature.POSITIVE_CERTIFICATION)
        assertNotNull(PublicKeyring.of(own).resolve(email))
        assertNull(PublicKeyring.of(byOther).resolve(email))
        // The one that is passed over doesn't hide the one that is right.
        val bobs = withUserId(bob, uid, bob, PGPSignature.POSITIVE_CERTIFICATION)
        assertEquals(bob.primaryFingerprint, PublicKeyring.of(byOther, bobs).fingerprintOf(email))
    }

    @Test
    fun `an email that the key has revoked doesn't resolve`() {
        val revocation = PGPSignature.CERTIFICATION_REVOCATION
        val ring = withUserId(alice, "pass-kmp test <test@example.invalid>", alice, revocation)
        assertNull(PublicKeyring.of(ring).resolve("test@example.invalid"))
    }

    @Test
    fun `resolves all keys with the same email`() {
        val twin = TestKeys.rsa(bits = TEST_KEY_BITS, keyCreated = created)
        val keyring = PublicKeyring.of(alice.publicRing, bob.publicRing, twin.publicRing)

        fun all(spec: String) = keyring.resolveAll(spec).map { Fingerprint.of(it.publicKey.fingerprint) }
        assertEquals(listOf(alice, twin).map { it.primaryFingerprint }, all("test@example.invalid"))
        assertEquals(listOf(twin.primaryFingerprint), all(twin.recipient))
        assertEquals(listOf(bob.primaryFingerprint), all(bob.encryptionKeyId.toHexString()))
        assertEquals(emptyList(), all("nobody@example.invalid"))
    }

    @Test
    fun `a key file is read as a whole, and tells of a secret key`() {
        val both = PublicKeyring.parseFile(alice.publicArmored() + bob.publicArmored()).throwIfError()
        assertEquals(listOf(alice, bob).map { it.primaryFingerprint }, both.keyring.rings.map(::fingerprint))
        assertFalse(both.hasSecretKey)

        for (content in listOf(bob.secretArmored(), bob.secretRing.encoded)) {
            assertTrue(PublicKeyring.parseFile(content).throwIfError().hasSecretKey)
        }
        val mixed = PublicKeyring.parseFile(alice.publicArmored() + bob.secretArmored()).throwIfError()
        assertTrue(mixed.hasSecretKey)
        assertEquals(listOf(alice.primaryFingerprint), mixed.keyring.rings.map(::fingerprint))
    }

    @Test
    fun `a key file that can't all be read is an error`() {
        val damaged = listOf(
            bob.publicRing.encoded.copyOf(100), alice.publicRing.encoded + bob.publicRing.encoded.copyOf(100),
        )
        for (content in damaged) assertIs<Outcome.Err<MalformedMessage>>(PublicKeyring.parseFile(content))
        for (content in listOf(byteArrayOf(), "not a key".encodeToByteArray())) {
            val result = PublicKeyring.parseFile(content)
            assertTrue(result is Outcome.Err || result.throwIfError().keyring.rings.isEmpty())
        }
    }

    private fun fingerprint(ring: PGPPublicKeyRing) = Fingerprint.of(ring.publicKey.fingerprint)

    private companion object {
        val created = Instant.parse("2025-01-01T12:00:00Z")
        val alice by lazy { TestKeys.rsa(bits = TEST_KEY_BITS, keyCreated = created) }
        val bob by lazy {
            TestKeys.rsa(bits = TEST_KEY_BITS, uid = "pass-kmp test <other@example.invalid>", keyCreated = created)
        }
    }
}
