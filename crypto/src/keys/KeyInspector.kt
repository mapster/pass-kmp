package no.rosbach.pass.crypto.keys

import no.rosbach.pass.core.crypto.Fingerprint
import no.rosbach.pass.core.crypto.KeyHealth
import no.rosbach.pass.core.crypto.SubkeyState
import org.bouncycastle.bcpg.sig.KeyFlags
import org.bouncycastle.openpgp.PGPException
import org.bouncycastle.openpgp.PGPPublicKey
import org.bouncycastle.openpgp.PGPPublicKeyRing
import org.bouncycastle.openpgp.PGPSignature
import org.bouncycastle.openpgp.operator.bc.BcPGPContentVerifierBuilderProvider
import java.util.Date
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

enum class SubkeyUsage(internal val flags: Int) {
    ENCRYPTION(KeyFlags.ENCRYPT_COMMS or KeyFlags.ENCRYPT_STORAGE),
    AUTHENTICATION(KeyFlags.AUTHENTICATION),
}

/**
 * A subkey bound to its primary. [keyId] is uppercase hex. [expiresAt] is the effective expiry, capped by the
 * primary's; null means never. [revoked] is also set when the primary is revoked.
 */
data class SubkeyStatus(val key: PGPPublicKey, val keyId: String, val expiresAt: Instant?, val revoked: Boolean) {
    internal fun isExpired(now: Instant): Boolean = expiresAt != null && expiresAt <= now
}

/**
 * Reads key state from a public key ring. Key files are untrusted input: only signatures that verify against the
 * ring's primary key count, so a tampered file can't add a subkey, extend an expiry or revoke a key.
 */
object KeyInspector {
    /** The subkeys whose newest verified binding allows [usage], including expired and revoked ones. */
    fun subkeys(ring: PGPPublicKeyRing, usage: SubkeyUsage): List<SubkeyStatus> {
        val primary = ring.publicKey
        val primaryExpiry = primaryExpiresAt(ring)
        val primaryRevoked = primaryRevoked(ring)
        return ring.subkeys().mapNotNull { subkey ->
            val binding = primary.newestBinding(subkey) ?: return@mapNotNull null
            if (binding.hashedSubPackets.keyFlags and usage.flags == 0) return@mapNotNull null
            SubkeyStatus(
                key = subkey,
                keyId = subkey.keyID.toHexString(HexFormat.UpperCase),
                expiresAt = listOfNotNull(binding.keyExpiry(subkey), primaryExpiry).minOrNull(),
                revoked = primaryRevoked || primary.hasRevoked(subkey),
            )
        }.toList()
    }

    /**
     * When the primary key expires, or null for never. As in gpg, an expiry in the newest direct-key signature takes
     * precedence; otherwise the newest certification of each user ID counts, and the newest of those with an expiry
     * decides.
     */
    fun primaryExpiresAt(ring: PGPPublicKeyRing): Instant? {
        val primary = ring.publicKey
        val direct = primary.getSignaturesOfType(PGPSignature.DIRECT_KEY).asSequence()
            .newestVerified(primary) { verifyCertification(primary) }
        direct?.keyExpiry(primary)?.let { return it }

        return primary.rawUserIDs.asSequence()
            .mapNotNull { uid ->
                primary.getSignaturesForID(uid)?.asSequence().orEmpty()
                    .filter { it.isCertification }
                    .newestVerified(primary) { verifyCertification(uid, primary) }
            }
            .filter { it.keyExpiry(primary) != null }
            .maxByOrNull { it.creationTime }
            ?.keyExpiry(primary)
    }

    fun primaryRevoked(ring: PGPPublicKeyRing): Boolean {
        val primary = ring.publicKey
        return primary.getSignaturesOfType(PGPSignature.KEY_REVOCATION).asSequence()
            .any { it.verifies(primary) { verifyCertification(primary) } }
    }

    /**
     * The user ID that stands for the key: of those that the key itself has certified and not revoked, the newest that
     * is flagged as primary, or else the newest. As in gpg, a certification made after a revocation counts again.
     */
    fun primaryUserId(ring: PGPPublicKeyRing): String? {
        val primary = ring.publicKey
        return primary.rawUserIDs.asSequence()
            .mapNotNull { uid -> primary.currentCertification(uid)?.let { uid to it } }
            .maxWithOrNull(
                compareBy<Pair<ByteArray, PGPSignature>> { it.second.hashedSubPackets.isPrimaryUserID }
                    .thenBy { it.second.creationTime },
            )
            ?.first?.decodeToString()
    }

    /** Whether [ring] has a user ID with `<[email]>`, in any case, that it has certified itself and not revoked. */
    internal fun hasEmail(ring: PGPPublicKeyRing, email: String): Boolean {
        val primary = ring.publicKey
        return primary.rawUserIDs.asSequence()
            .filter { it.decodeToString().contains("<$email>", ignoreCase = true) }
            .any { primary.currentCertification(it) != null }
    }

    /** Health of the best encryption and authentication subkeys of [ring], the key found for the recipient [spec]. */
    fun health(spec: String, ring: PGPPublicKeyRing?, now: Instant, warnWithin: Duration): KeyHealth {
        fun state(usage: SubkeyUsage): SubkeyState =
            ring?.let { bestSubkey(it, usage, now) }?.state(now, warnWithin) ?: SubkeyState.Missing

        return KeyHealth(
            recipient = spec,
            primaryFingerprint = ring?.publicKey?.fingerprint?.let(Fingerprint::of),
            encryption = state(SubkeyUsage.ENCRYPTION),
            authentication = state(SubkeyUsage.AUTHENTICATION),
        )
    }

    /**
     * The subkey to use for [usage] at [now], or null when [ring] has none. Like gpg, it picks the newest-created
     * subkey that is neither revoked nor expired, so that after a rotation the new subkey is used even if the old one
     * expires later or never. If all are expired, it picks the newest-created of those.
     *
     * Both [health] and encryption use it, so a warning is always about the subkey that is encrypted to. The result is
     * revoked only when every subkey is, to tell that apart from having none; callers must not encrypt to it.
     */
    internal fun bestSubkey(ring: PGPPublicKeyRing, usage: SubkeyUsage, now: Instant): SubkeyStatus? =
        subkeys(ring, usage).maxWithOrNull(
            compareBy<SubkeyStatus> { !it.revoked }
                .thenBy { !it.isExpired(now) }
                .thenBy { it.key.creationTime },
        )

    /** Whether [ring] has a subkey with this ID that is bound to its primary, whatever its usage. */
    internal fun hasBoundSubkey(ring: PGPPublicKeyRing, keyId: Long): Boolean =
        ring.subkeys().any { it.keyID == keyId && ring.publicKey.newestBinding(it) != null }

    /** Whether the key with this ID is the primary of [ring], or a subkey that is bound to it. */
    internal fun hasKey(ring: PGPPublicKeyRing, keyId: Long): Boolean =
        ring.publicKey.keyID == keyId || hasBoundSubkey(ring, keyId)

    private fun SubkeyStatus.state(now: Instant, warnWithin: Duration): SubkeyState {
        val expiry = expiresAt
        return when {
            revoked -> SubkeyState.Revoked(keyId)
            expiry == null -> SubkeyState.Valid(keyId, null)
            isExpired(now) -> SubkeyState.Expired(keyId, expiry)
            expiry - now <= warnWithin -> SubkeyState.ExpiringSoon(keyId, expiry, (expiry - now).inWholeDays.toInt())
            else -> SubkeyState.Valid(keyId, expiry)
        }
    }

    private fun PGPPublicKeyRing.subkeys(): Sequence<PGPPublicKey> =
        publicKeys.asSequence().filterNot { it.isMasterKey }

    /** The newest verified self-certification of [uid], or null when there is none or it has been revoked since. */
    private fun PGPPublicKey.currentCertification(uid: ByteArray): PGPSignature? {
        val signatures = getSignaturesForID(uid)?.asSequence().orEmpty().toList()
        val certification = signatures.asSequence().filter { it.isCertification }
            .newestVerified(this) { verifyCertification(uid, this@currentCertification) } ?: return null
        val revoked = signatures.any {
            it.signatureType == PGPSignature.CERTIFICATION_REVOCATION &&
                it.creationTime >= certification.creationTime &&
                it.verifies(this) { verifyCertification(uid, this@currentCertification) }
        }
        return certification.takeUnless { revoked }
    }

    private fun PGPPublicKey.newestBinding(subkey: PGPPublicKey): PGPSignature? =
        subkey.getSignaturesOfType(PGPSignature.SUBKEY_BINDING).asSequence()
            .newestVerified(this) { verifyCertification(this@newestBinding, subkey) }

    private fun PGPPublicKey.hasRevoked(subkey: PGPPublicKey): Boolean =
        subkey.getSignaturesOfType(PGPSignature.SUBKEY_REVOCATION).asSequence()
            .any { it.verifies(this) { verifyCertification(this@hasRevoked, subkey) } }

    private fun Sequence<PGPSignature>.newestVerified(
        primary: PGPPublicKey,
        check: PGPSignature.() -> Boolean,
    ): PGPSignature? =
        // Without hashed subpackets (v3 signatures) there are no signed key flags or expiry to rely on.
        filter { it.hashedSubPackets != null && it.verifies(primary, check) }.maxByOrNull { it.creationTime }

    /** Whether this is a self-signature by [primary] that passes [check]. One we can't process doesn't verify. */
    private fun PGPSignature.verifies(primary: PGPPublicKey, check: PGPSignature.() -> Boolean): Boolean {
        if (!mayBeIssuedBy(primary)) return false
        return try {
            init(BcPGPContentVerifierBuilderProvider(), primary)
            check()
        } catch (_: PGPException) {
            false
        } catch (_: RuntimeException) {
            // The issuer is only a claim, so the signature may be malformed or use another algorithm than [primary].
            // Bouncy Castle then throws unchecked exceptions, such as ClassCastException. Nothing here suspends, so
            // this can't swallow a CancellationException.
            false
        }
    }

    /**
     * False when the signature names an issuer other than [primary]. Not proof: only good for skipping others'
     * signatures. The issuer is optional, and a key ID of 0 means there is none, so such a signature is a candidate.
     */
    private fun PGPSignature.mayBeIssuedBy(primary: PGPPublicKey): Boolean {
        val fingerprints = listOfNotNull(hashedSubPackets, unhashedSubPackets).mapNotNull { it.issuerFingerprint }
        return (keyID == primary.keyID || keyID == 0L) && fingerprints.all { primary.hasFingerprint(it.fingerprint) }
    }

    /** The expiry this signature gives [key], from the hashed subpackets only; null means never. */
    private fun PGPSignature.keyExpiry(key: PGPPublicKey): Instant? =
        hashedSubPackets.keyExpirationTime.takeIf { it > 0 }?.let { key.creationTime.toInstantKt() + it.seconds }

    private fun Date.toInstantKt(): Instant = Instant.fromEpochMilliseconds(time)
}
