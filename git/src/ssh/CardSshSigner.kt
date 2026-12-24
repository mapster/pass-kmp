package no.rosbach.pass.git.ssh

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.andThen
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardFailure
import no.rosbach.pass.core.errors.MalformedCardData
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import no.rosbach.pass.crypto.CardSession
import no.rosbach.pass.crypto.pin.PinPurpose
import java.security.MessageDigest

/**
 * Signs with the authentication key of the card that [identity] was read from. Any other card is `NoMatchingKey`, before
 * the PIN is sent to it. An expired key still signs, since expiry means nothing to SSH.
 *
 * [mayPrompt] is called for each signature. When it says no, the user isn't asked for the PIN: without a cached one, the
 * result is `PinEntryCancelled`.
 */
class CardSshSigner(
    private val session: CardSession,
    private val identity: CardSshIdentity,
    private val mayPrompt: () -> Boolean = { true },
) : SshSigner {
    /** The key ID of a v4 key: the last 8 bytes of its fingerprint. */
    private val keyId: Long = identity.fingerprint.hex.takeLast(16).hexToLong()
    private val modulusBytes: Int =
        (checkNotNull(identity.publicKey.toRsaOrNull()).modulus.bitLength() + 7) / 8

    override val publicKey: SshPublicKey get() = identity.publicKey

    override suspend fun sign(data: ByteArray, algorithm: SshSignatureAlgorithm): Outcome<ByteArray, CardFailure> {
        val digestInfo = digestInfo(data, algorithm)
        return session
            .withUnlockedCard(setOf(keyId), PinPurpose.AUTHENTICATE, cachedOnly = !mayPrompt()) { card, _ ->
                card.internalAuthenticate(digestInfo)
            }
            .ifError { return it.err() }
            .andThen(::padded)
    }

    /** A card may leave out leading zeros, but an SSH signature is always as long as the modulus. */
    private fun padded(signature: ByteArray): Outcome<ByteArray, MalformedCardData> {
        if (signature.size !in 1..modulusBytes) {
            return MalformedCardData("Signature is ${signature.size} bytes for a $modulusBytes-byte modulus").err()
        }
        return (ByteArray(modulusBytes - signature.size) + signature).ok()
    }
}

/** The DER `DigestInfo` of PKCS#1 v1.5: a fixed prefix that names the hash, and the hash of [data]. */
private fun digestInfo(data: ByteArray, algorithm: SshSignatureAlgorithm): ByteArray = when (algorithm) {
    SshSignatureAlgorithm.RSA_SHA2_512 -> SHA512_PREFIX + MessageDigest.getInstance("SHA-512").digest(data)
    SshSignatureAlgorithm.RSA_SHA2_256 -> SHA256_PREFIX + MessageDigest.getInstance("SHA-256").digest(data)
}

private val SHA512_PREFIX: ByteArray = "3051300d060960864801650304020305000440".hexToByteArray()
private val SHA256_PREFIX: ByteArray = "3031300d060960864801650304020105000420".hexToByteArray()
