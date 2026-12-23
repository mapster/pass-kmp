package no.rosbach.pass.crypto.keys

import no.rosbach.pass.cardsim.TestKey
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.crypto.KeyHealth
import no.rosbach.pass.core.crypto.SubkeyState
import org.bouncycastle.bcpg.HashAlgorithmTags
import org.bouncycastle.bcpg.PublicKeyAlgorithmTags
import org.bouncycastle.bcpg.PublicKeyPacket
import org.bouncycastle.bcpg.sig.KeyFlags
import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.openpgp.PGPKeyPair
import org.bouncycastle.openpgp.PGPPublicKey
import org.bouncycastle.openpgp.PGPPublicKeyRing
import org.bouncycastle.openpgp.PGPSignature
import org.bouncycastle.openpgp.PGPSignatureGenerator
import org.bouncycastle.openpgp.PGPSignatureSubpacketGenerator
import org.bouncycastle.openpgp.operator.bc.BcKeyFingerprintCalculator
import org.bouncycastle.openpgp.operator.bc.BcPGPContentSignerBuilder
import org.bouncycastle.openpgp.operator.bc.BcPGPKeyPair
import java.security.SecureRandom
import java.util.Date
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.toKotlinInstant

class KeyInspectorTest {
    private val now = Instant.parse("2026-01-01T12:00:00Z")
    private val created = now - 100.days

    private fun key(
        expiresIn: Duration? = 200.days,
        revoked: Boolean = false,
        withAuthentication: Boolean = false,
        primaryExpiresIn: Duration? = null,
    ): TestKey = TestKeys.rsa(
        bits = TEST_KEY_BITS,
        keyCreated = created,
        encryptionExpiresAfter = expiresIn?.plus(100.days),
        revokeEncryption = revoked,
        withAuthenticationSubkey = withAuthentication,
        primaryExpiresAfter = primaryExpiresIn?.plus(100.days),
    )

    private fun health(ring: PGPPublicKeyRing?, warnWithin: Duration = 60.days): KeyHealth =
        KeyInspector.health("test@example.invalid", ring, now, warnWithin)

    private val TestKey.encryptionHexId get() = encryptionKeyId.toHexString(HexFormat.UpperCase)

    @Test
    fun `expiry outside the window is Valid`() {
        val key = key(expiresIn = 200.days)

        val health = health(key.publicRing)

        assertEquals("test@example.invalid", health.recipient)
        assertEquals(key.primaryFingerprint, health.primaryFingerprint)
        assertEquals(SubkeyState.Valid(key.encryptionHexId, now + 200.days), health.encryption)
    }

    @Test
    fun `a subkey that never expires is Valid without a date`() {
        val key = key(expiresIn = null, withAuthentication = true)

        val health = health(key.publicRing)

        assertEquals(SubkeyState.Valid(key.encryptionHexId, null), health.encryption)
        assertNull(assertIs<SubkeyState.Valid>(health.authentication).expiresAt)
    }

    @Test
    fun `expiry inside the window is ExpiringSoon`() {
        val key = key(expiresIn = 59.days)

        assertEquals(
            SubkeyState.ExpiringSoon(key.encryptionHexId, now + 59.days, daysLeft = 59),
            health(key.publicRing).encryption,
        )
    }

    @Test
    fun `days left are rounded down`() {
        val key = key(expiresIn = 2.days + 23.hours)

        assertEquals(2, assertIs<SubkeyState.ExpiringSoon>(health(key.publicRing).encryption).daysLeft)
    }

    @Test
    fun `a past expiry is Expired`() {
        val key = key(expiresIn = (-10).days)

        assertEquals(SubkeyState.Expired(key.encryptionHexId, now - 10.days), health(key.publicRing).encryption)
    }

    @Test
    fun `expiry exactly now is Expired`() {
        val key = key(expiresIn = 0.days)

        assertEquals(SubkeyState.Expired(key.encryptionHexId, now), health(key.publicRing).encryption)
    }

    @Test
    fun `a revoked subkey is Revoked`() {
        val key = key(revoked = true)

        assertEquals(SubkeyState.Revoked(key.encryptionHexId), health(key.publicRing).encryption)
    }

    @Test
    fun `no authentication subkey is Missing`() {
        assertEquals(SubkeyState.Missing, health(key().publicRing).authentication)
    }

    @Test
    fun `no ring is Missing without a fingerprint`() {
        assertEquals(
            KeyHealth("test@example.invalid", null, SubkeyState.Missing, SubkeyState.Missing),
            health(null),
        )
    }

    @Test
    fun `a primary that expires before the subkey caps its expiry`() {
        val key = key(expiresIn = 200.days, primaryExpiresIn = (-5).days)

        assertEquals(now - 5.days, KeyInspector.primaryExpiresAt(key.publicRing))
        assertEquals(SubkeyState.Expired(key.encryptionHexId, now - 5.days), health(key.publicRing).encryption)
    }

    @Test
    fun `the newest self-certification decides the primary expiry`() {
        val key = key(primaryExpiresIn = (-5).days)
        val renewed = key.publicRing.withCertification(signer = key, signedAt = now - 1.days, expiresAfter = 400.days)

        assertEquals(now + 300.days, KeyInspector.primaryExpiresAt(renewed))
    }

    @Test
    fun `a primary expiry signed by a different key is ignored`() {
        val key = key(primaryExpiresIn = (-5).days)
        val forged = key.publicRing.withCertification(signer = key(), signedAt = now - 1.days, expiresAfter = 400.days)

        assertEquals(now - 5.days, KeyInspector.primaryExpiresAt(forged))
    }

    @Test
    fun `a direct-key signature can set the primary expiry`() {
        val key = key()
        val signature = key.signer(PGPSignature.DIRECT_KEY, created + 1.days) {
            setKeyExpirationTime(true, 150.days.inWholeSeconds)
        }.generateCertification(key.publicRing.publicKey)

        assertEquals(now + 50.days, KeyInspector.primaryExpiresAt(key.publicRing.withPrimarySignature(signature)))
    }

    @Test
    fun `the newest binding decides the expiry even when it shortens it`() {
        val key = TestKeys.renewed(key(expiresIn = 200.days), 110.days, signedAt = now - 1.days)

        assertEquals(now + 10.days, encryptionSubkeys(key.publicRing).single().expiresAt)
    }

    @Test
    fun `the newest binding decides the key flags`() {
        val key = key()
        val subkey = key.publicRing.getPublicKey(key.encryptionKeyId)
        val rebinding = key.signer(PGPSignature.SUBKEY_BINDING, now - 1.days) {
            setKeyFlags(true, KeyFlags.AUTHENTICATION)
        }.generateCertification(key.publicRing.publicKey, subkey)

        val health = health(key.publicRing.withSubkeySignature(subkey, rebinding))

        assertEquals(SubkeyState.Missing, health.encryption)
        assertEquals(SubkeyState.Valid(key.encryptionHexId, null), health.authentication)
    }

    @Test
    fun `a subkey bound by a different primary is ignored`() {
        val victim = key()
        val attacker = key()
        val attackerSubkey = attacker.publicRing.getPublicKey(attacker.encryptionKeyId)

        assertEquals(
            SubkeyState.Missing,
            health(PGPPublicKeyRing(listOf(victim.publicRing.publicKey, attackerSubkey))).encryption,
        )
    }

    @Test
    fun `an added foreign subkey never beats the owner's`() {
        val victim = key(expiresIn = 100.days)
        val attacker = key(expiresIn = null)
        val attackerSubkey = attacker.publicRing.getPublicKey(attacker.encryptionKeyId)
        val tampered = PGPPublicKeyRing.insertPublicKey(victim.publicRing, attackerSubkey)

        assertEquals(listOf(victim.encryptionHexId), encryptionSubkeys(tampered).map { it.keyId })
        assertEquals(SubkeyState.Valid(victim.encryptionHexId, now + 100.days), health(tampered).encryption)
    }

    @Test
    fun `a newer binding by a different key does not extend the expiry`() {
        val key = key(expiresIn = (-10).days)
        val subkey = key.publicRing.getPublicKey(key.encryptionKeyId)
        val forged = key().signer(PGPSignature.SUBKEY_BINDING, now - 1.days, claimedIssuer = key.publicRing.publicKey) {
            setKeyFlags(true, KeyFlags.ENCRYPT_COMMS)
        }.generateCertification(key.publicRing.publicKey, subkey)

        assertEquals(
            SubkeyState.Expired(key.encryptionHexId, now - 10.days),
            health(key.publicRing.withSubkeySignature(subkey, forged)).encryption,
        )
    }

    @Test
    fun `a subkey revocation by a different key is ignored`() {
        val key = key()
        val subkey = key.publicRing.getPublicKey(key.encryptionKeyId)
        val primary = key.publicRing.publicKey
        val forged = key().signer(PGPSignature.SUBKEY_REVOCATION, now - 1.days, claimedIssuer = primary)
            .generateCertification(key.publicRing.publicKey, subkey)

        assertIs<SubkeyState.Valid>(health(key.publicRing.withSubkeySignature(subkey, forged)).encryption)
    }

    @Test
    fun `a revoked primary revokes every subkey`() {
        val key = key(withAuthentication = true)
        val revocation = key.signer(PGPSignature.KEY_REVOCATION, now - 1.days)
            .generateCertification(key.publicRing.publicKey)
        val revoked = key.publicRing.withPrimarySignature(revocation)

        assertFalse(KeyInspector.primaryRevoked(key.publicRing))
        assertTrue(KeyInspector.primaryRevoked(revoked))
        assertIs<SubkeyState.Revoked>(health(revoked).encryption)
        assertIs<SubkeyState.Revoked>(health(revoked).authentication)
    }

    @Test
    fun `a primary revocation by a different key is ignored`() {
        val key = key()
        val forged = key().signer(PGPSignature.KEY_REVOCATION, now - 1.days, claimedIssuer = key.publicRing.publicKey)
            .generateCertification(key.publicRing.publicKey)

        assertFalse(KeyInspector.primaryRevoked(key.publicRing.withPrimarySignature(forged)))
    }

    @Test
    fun `a primary revocation without an issuer counts`() {
        val key = key()
        val revocation = key.signer(PGPSignature.KEY_REVOCATION, now - 1.days)
            .generateCertification(key.publicRing.publicKey).withoutIssuer()
        val revoked = key.publicRing.withPrimarySignature(revocation)

        assertTrue(KeyInspector.primaryRevoked(revoked))
        assertEquals(SubkeyState.Revoked(key.encryptionHexId), health(revoked).encryption)
    }

    @Test
    fun `a subkey revocation without an issuer counts`() {
        val key = key()
        val subkey = key.publicRing.getPublicKey(key.encryptionKeyId)
        val revocation = key.signer(PGPSignature.SUBKEY_REVOCATION, now - 1.days)
            .generateCertification(key.publicRing.publicKey, subkey).withoutIssuer()

        assertEquals(
            SubkeyState.Revoked(key.encryptionHexId),
            health(key.publicRing.withSubkeySignature(subkey, revocation)).encryption,
        )
    }

    @Test
    fun `a subkey binding without an issuer counts`() {
        val key = key(expiresIn = 200.days)
        val subkey = key.publicRing.getPublicKey(key.encryptionKeyId)
        val binding = key.signer(PGPSignature.SUBKEY_BINDING, now - 1.days) {
            setKeyFlags(true, KeyFlags.ENCRYPT_COMMS)
            setKeyExpirationTime(true, 110.days.inWholeSeconds)
        }.generateCertification(key.publicRing.publicKey, subkey).withoutIssuer()

        assertEquals(
            now + 10.days,
            encryptionSubkeys(key.publicRing.withSubkeySignature(subkey, binding)).single().expiresAt,
        )
    }

    @Test
    fun `signatures without an issuer by a different key are ignored`() {
        val key = key()
        val primary = key.publicRing.publicKey
        val subkey = key.publicRing.getPublicKey(key.encryptionKeyId)
        val attacker = key()
        val tampered = mapOf(
            "binding" to key.publicRing.withSubkeySignature(
                subkey,
                attacker.signer(PGPSignature.SUBKEY_BINDING, now - 1.days) { setKeyFlags(true, KeyFlags.ENCRYPT_COMMS) }
                    .generateCertification(primary, subkey).withoutIssuer(),
            ),
            "subkey revocation" to key.publicRing.withSubkeySignature(
                subkey,
                attacker.signer(PGPSignature.SUBKEY_REVOCATION, now - 1.days)
                    .generateCertification(primary, subkey).withoutIssuer(),
            ),
            "primary revocation" to key.publicRing.withPrimarySignature(
                attacker.signer(PGPSignature.KEY_REVOCATION, now - 1.days)
                    .generateCertification(primary).withoutIssuer(),
            ),
        )

        tampered.forEach { [name, ring] -> assertEquals(health(key.publicRing), health(ring), name) }
    }

    @Test
    fun `health picks the newest usable subkey, not the latest expiry`() {
        val key = key(expiresIn = null)
        val newer = subkeyCreated(now - 50.days)
        val ring = key.publicRing.withOwnSubkey(key, newer, expiresAfter = 150.days)

        assertEquals(2, encryptionSubkeys(ring).size)
        assertEquals(SubkeyState.Valid(newer.hexId, now + 100.days), health(ring).encryption)
    }

    @Test
    fun `health prefers an older usable subkey over a newer expired one`() {
        val key = key(expiresIn = 200.days)
        val newer = subkeyCreated(now - 50.days)
        val ring = key.publicRing.withOwnSubkey(key, newer, expiresAfter = 40.days)

        assertEquals(SubkeyState.Valid(key.encryptionHexId, now + 200.days), health(ring).encryption)
    }

    @Test
    fun `health picks the newest subkey when all are expired`() {
        val key = key(expiresIn = (-5).days)
        val newer = subkeyCreated(now - 50.days)
        val ring = key.publicRing.withOwnSubkey(key, newer, expiresAfter = 30.days)

        assertEquals(SubkeyState.Expired(newer.hexId, now - 20.days), health(ring).encryption)
    }

    @Test
    fun `health prefers an expired subkey over a revoked one that never expires`() {
        val key = key(expiresIn = null, revoked = true)
        val other = key().publicRing.publicKeys.asSequence().first { !it.isMasterKey }
        val ring = key.publicRing.withOwnSubkey(key, other, expiresAfter = 90.days)

        assertEquals(SubkeyState.Expired(other.hexId, now - 10.days), health(ring).encryption)
    }

    @Test
    fun `a certification by someone else's Ed25519 key does not count`() {
        val key = key(expiresIn = 200.days, primaryExpiresIn = 150.days)
        val primary = key.publicRing.publicKey
        val uid = primary.userIDs.next()
        val certification = signatureGenerator(ed25519KeyPair(), PGPSignature.POSITIVE_CERTIFICATION, now - 1.days) {
            setKeyExpirationTime(true, 101.days.inWholeSeconds)
        }.generateCertification(uid, primary)
        val certified = PGPPublicKeyRing.insertPublicKey(
            key.publicRing,
            PGPPublicKey.addCertification(primary, uid, certification),
        ).reparsed()

        assertEquals(2, certified.publicKey.getSignaturesForID(uid).asSequence().count())
        assertEquals(now + 150.days, KeyInspector.primaryExpiresAt(certified))
        assertEquals(now + 150.days, encryptionSubkeys(certified).single().expiresAt)
        assertEquals(health(key.publicRing), health(certified))
    }

    @Test
    fun `Ed25519 signatures that claim to be from the RSA primary are ignored`() {
        val key = key(expiresIn = 200.days)
        val primary = key.publicRing.publicKey
        val subkey = key.publicRing.getPublicKey(key.encryptionKeyId)
        val attacker = ed25519KeyPair()
        fun forge(type: Int) = signatureGenerator(attacker, type, now - 1.days, claimedIssuer = primary) {
            setKeyFlags(true, KeyFlags.AUTHENTICATION)
        }
        val tampered = mapOf(
            "binding" to key.publicRing.withSubkeySignature(
                subkey,
                forge(PGPSignature.SUBKEY_BINDING).generateCertification(primary, subkey),
            ),
            "subkey revocation" to key.publicRing.withSubkeySignature(
                subkey,
                forge(PGPSignature.SUBKEY_REVOCATION).generateCertification(primary, subkey),
            ),
            "primary revocation" to key.publicRing.withPrimarySignature(
                forge(PGPSignature.KEY_REVOCATION).generateCertification(primary),
            ),
        )

        tampered.forEach { [name, ring] -> assertEquals(health(key.publicRing), health(ring), name) }
    }

    @Test
    fun `a foreign subkey whose binding claims the owner as issuer is ignored`() {
        val key = key()
        val attacker = key()
        val subkey = key().publicRing.publicKeys.asSequence().first { !it.isMasterKey }
        val forged = attacker.signer(PGPSignature.SUBKEY_BINDING, now, claimedIssuer = key.publicRing.publicKey) {
            setKeyFlags(true, KeyFlags.ENCRYPT_COMMS)
        }.generateCertification(key.publicRing.publicKey, subkey)

        assertEquals(health(key.publicRing), health(key.publicRing.withSubkeySignature(subkey, forged)))
    }

    @Test
    fun `the primary user ID is the flagged one, else the newest`() {
        val key = key()
        val original = key.publicRing.publicKey.userIDs.next()
        val newer = key.publicRing.withUserId(key, "newer <newer@example.invalid>", now - 2.days)
        val flagged = newer.withUserId(key, "flagged <flagged@example.invalid>", now - 3.days) {
            setPrimaryUserID(true, true)
        }

        assertEquals(original, KeyInspector.primaryUserId(key.publicRing))
        assertEquals("newer <newer@example.invalid>", KeyInspector.primaryUserId(newer))
        assertEquals("flagged <flagged@example.invalid>", KeyInspector.primaryUserId(flagged))
    }

    @Test
    fun `the newest self-certification decides whether a user ID is flagged`() {
        val key = key()
        val flagged = "flagged <flagged@example.invalid>"
        val ring = key.publicRing
            .withUserId(key, flagged, now - 5.days) { setPrimaryUserID(true, true) }
            .withUserId(key, flagged, now - 4.days)
            .withUserId(key, "newer <newer@example.invalid>", now - 3.days)

        assertEquals("newer <newer@example.invalid>", KeyInspector.primaryUserId(ring))
    }

    @Test
    fun `a user ID certified only by someone else is not the primary one`() {
        val key = key()
        val original = key.publicRing.publicKey.userIDs.next()
        val forged = key.publicRing.withUserId(key(), "other <other@example.invalid>", now - 1.days) {
            setPrimaryUserID(true, true)
        }

        assertEquals(original, KeyInspector.primaryUserId(forged))
    }

    @Test
    fun `a revoked user ID is not the primary one until it is certified again`() {
        val key = key()
        val original = key.publicRing.publicKey.userIDs.next()
        val newer = "newer <newer@example.invalid>"
        val revocation = PGPSignature.CERTIFICATION_REVOCATION
        val ring = key.publicRing.withUserId(key, newer, now - 5.days) { setPrimaryUserID(true, true) }
        val revoked = ring.withUserId(key, newer, now - 4.days, revocation)

        assertEquals(original, KeyInspector.primaryUserId(revoked))
        assertEquals(newer, KeyInspector.primaryUserId(ring.withUserId(key(), newer, now - 4.days, revocation)))
        assertEquals(newer, KeyInspector.primaryUserId(revoked.withUserId(key, newer, now - 3.days)))
        assertNull(
            KeyInspector.primaryUserId(key.publicRing.withUserId(key, original, now - 4.days, revocation)),
            "no user ID is left",
        )
    }

    private fun encryptionSubkeys(ring: PGPPublicKeyRing) = KeyInspector.subkeys(ring, SubkeyUsage.ENCRYPTION)

    /** A subkey of another key, for [withOwnSubkey]. */
    private fun subkeyCreated(at: Instant): PGPPublicKey =
        TestKeys.rsa(bits = TEST_KEY_BITS, keyCreated = at).let { it.publicRing.getPublicKey(it.encryptionKeyId) }

    private val PGPPublicKey.hexId get() = keyID.toHexString(HexFormat.UpperCase)

    private fun PGPPublicKeyRing.withCertification(
        signer: TestKey,
        signedAt: Instant,
        expiresAfter: Duration,
    ): PGPPublicKeyRing {
        val uid = publicKey.userIDs.next()
        val signature = signer.signer(PGPSignature.POSITIVE_CERTIFICATION, signedAt, claimedIssuer = publicKey) {
            setKeyExpirationTime(true, expiresAfter.inWholeSeconds)
        }.generateCertification(uid, publicKey)
        val certified = PGPPublicKey.addCertification(publicKey, uid, signature)
        return PGPPublicKeyRing.insertPublicKey(this, certified).reparsed()
    }

    /** Adds a signature of [type] over the user ID [uid], which claims to be by this ring's primary. */
    private fun PGPPublicKeyRing.withUserId(
        signer: TestKey,
        uid: String,
        signedAt: Instant,
        type: Int = PGPSignature.POSITIVE_CERTIFICATION,
        configure: PGPSignatureSubpacketGenerator.() -> Unit = {},
    ): PGPPublicKeyRing {
        val signature = signer.signer(type, signedAt, claimedIssuer = publicKey, configure)
            .generateCertification(uid, publicKey)
        val signed = PGPPublicKey.addCertification(publicKey, uid, signature)
        return PGPPublicKeyRing.insertPublicKey(this, signed).reparsed()
    }

    private fun PGPPublicKeyRing.withPrimarySignature(signature: PGPSignature): PGPPublicKeyRing =
        PGPPublicKeyRing.insertPublicKey(this, PGPPublicKey.addCertification(publicKey, signature)).reparsed()

    private fun PGPPublicKeyRing.withSubkeySignature(subkey: PGPPublicKey, signature: PGPSignature): PGPPublicKeyRing =
        PGPPublicKeyRing.insertPublicKey(this, PGPPublicKey.addCertification(subkey, signature)).reparsed()

    /**
     * The ring as read from a file. A freshly generated signature reports its real signer's key ID; only a parsed one
     * reports the issuer it claims.
     */
    private fun PGPPublicKeyRing.reparsed() = PGPPublicKeyRing(encoded, BcKeyFingerprintCalculator())

    /** Properly binds [subkey] to this ring, whose secret key is [owner]. */
    private fun PGPPublicKeyRing.withOwnSubkey(
        owner: TestKey,
        subkey: PGPPublicKey,
        expiresAfter: Duration,
    ): PGPPublicKeyRing {
        val signedAt = subkey.creationTime.toInstant().toKotlinInstant() + 1.seconds
        val binding = owner.signer(PGPSignature.SUBKEY_BINDING, signedAt) {
            setKeyFlags(true, KeyFlags.ENCRYPT_COMMS)
            setKeyExpirationTime(true, expiresAfter.inWholeSeconds)
        }.generateCertification(publicKey, subkey)
        return withSubkeySignature(subkey, binding)
    }

    /** A generator for signatures of [type] by this key's primary. See [signatureGenerator] for [claimedIssuer]. */
    private fun TestKey.signer(
        type: Int,
        signedAt: Instant,
        claimedIssuer: PGPPublicKey? = null,
        configure: PGPSignatureSubpacketGenerator.() -> Unit = {},
    ): PGPSignatureGenerator = signatureGenerator(
        PGPKeyPair(secretRing.publicKey, secretRing.secretKey.extractPrivateKey(null)),
        type,
        signedAt,
        claimedIssuer,
        configure,
    )

    /**
     * A generator for signatures of [type] by [signer]. With [claimedIssuer], the signature names that key as its
     * issuer, so only the cryptographic check can reject it.
     */
    private fun signatureGenerator(
        signer: PGPKeyPair,
        type: Int,
        signedAt: Instant,
        claimedIssuer: PGPPublicKey? = null,
        configure: PGPSignatureSubpacketGenerator.() -> Unit = {},
    ): PGPSignatureGenerator =
        PGPSignatureGenerator(
            BcPGPContentSignerBuilder(signer.publicKey.algorithm, HashAlgorithmTags.SHA256),
            signer.publicKey,
        ).apply {
            init(type, signer.privateKey)
            setHashedSubpackets(
                PGPSignatureSubpacketGenerator().apply {
                    setSignatureCreationTime(true, Date(signedAt.toEpochMilliseconds()))
                    if (claimedIssuer != null) {
                        setIssuerKeyID(false, claimedIssuer.keyID)
                        setIssuerFingerprint(false, claimedIssuer)
                    }
                    configure()
                }.generate(),
            )
        }

    private fun ed25519KeyPair(): PGPKeyPair {
        val generator = Ed25519KeyPairGenerator()
        generator.init(Ed25519KeyGenerationParameters(SecureRandom()))
        return BcPGPKeyPair(
            PublicKeyPacket.VERSION_4,
            PublicKeyAlgorithmTags.EDDSA_LEGACY,
            generator.generateKeyPair(),
            Date(created.toEpochMilliseconds()),
        )
    }
}

/** Small keys keep generation fast; these tests don't depend on the strength. */
internal const val TEST_KEY_BITS = 1024
