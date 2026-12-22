package no.rosbach.pass.crypto.keys

import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.crypto.SubkeyState
import org.bouncycastle.openpgp.PGPPublicKeyRing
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

    private fun PublicKeyring.fingerprintOf(spec: String): String? =
        resolve(spec)?.publicKey?.fingerprint?.toHexString(HexFormat.UpperCase)

    @Test
    fun `loads armored and binary files`() {
        val keyring = PublicKeyring.load(
            listOf(file("a.asc", alice.publicArmored()), file("b.gpg", bob.publicRing.encoded)),
        )

        assertEquals(emptyList(), keyring.warnings)
        assertEquals(alice.primaryFingerprint, keyring.fingerprintOf(alice.primaryFingerprint))
        assertEquals(bob.primaryFingerprint, keyring.fingerprintOf(bob.primaryFingerprint))
    }

    @Test
    fun `loads several keys from one binary file`() {
        val keyring = PublicKeyring.load(listOf(file("all.gpg", alice.publicRing.encoded + bob.publicRing.encoded)))

        assertNotNull(keyring.resolve(alice.primaryFingerprint))
        assertNotNull(keyring.resolve(bob.primaryFingerprint))
    }

    @Test
    fun `loads several armored blocks from one file`() {
        val content = alice.publicArmored() + "\n".encodeToByteArray() + bob.publicArmored() + "\n".encodeToByteArray()
        val keyring = PublicKeyring.load(listOf(file("all.asc", content)))

        assertEquals(emptyList(), keyring.warnings)
        assertNotNull(keyring.resolve(alice.primaryFingerprint))
        assertNotNull(keyring.resolve(bob.primaryFingerprint))
    }

    @Test
    fun `resolves a fingerprint with spaces or a prefix`() {
        val keyring = PublicKeyring.of(bob.publicRing, alice.publicRing)
        val spaced = alice.primaryFingerprint.chunked(4).joinToString(" ")

        assertEquals(alice.primaryFingerprint, keyring.fingerprintOf(spaced))
        assertEquals(alice.primaryFingerprint, keyring.fingerprintOf("0x" + alice.primaryFingerprint.lowercase()))
    }

    @Test
    fun `resolves a long key ID with and without prefix`() {
        val keyring = PublicKeyring.of(bob.publicRing, alice.publicRing)
        val longId = alice.primaryFingerprint.takeLast(16)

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
            alice.primaryFingerprint.takeLast(8),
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
        assertNotNull(keyring.resolve(alice.primaryFingerprint))
        assertNull(keyring.resolve(bob.primaryFingerprint))
    }

    @Test
    fun `an old and a renewed file merge into one ring with the newer expiry`() {
        val renewed = TestKeys.renewed(alice, newEncryptionExpiresAfter = 700.days, signedAt = created + 300.days)
        val old = file("2025.asc", alice.publicArmored())
        val new = file("2026.asc", renewed.publicArmored())

        for (files in listOf(listOf(old, new), listOf(new, old))) {
            val keyring = PublicKeyring.load(files)
            val ring = assertNotNull(keyring.resolve(alice.primaryFingerprint))
            val subkey = ring.getPublicKey(alice.encryptionKeyId)

            assertEquals(emptyList(), keyring.warnings)
            assertEquals(2, subkey.signatures.asSequence().count())
            assertEquals(
                SubkeyState.Valid(alice.encryptionKeyId.toHexString(HexFormat.UpperCase), created + 700.days),
                KeyInspector.health("alice", ring, now = created + 400.days, warnWithin = 60.days).encryption,
            )
        }
    }

    private companion object {
        val created = Instant.parse("2025-01-01T12:00:00Z")
        val alice by lazy { TestKeys.rsa(bits = TEST_KEY_BITS, keyCreated = created) }
        val bob by lazy {
            TestKeys.rsa(bits = TEST_KEY_BITS, uid = "pass-kmp test <other@example.invalid>", keyCreated = created)
        }
    }
}
