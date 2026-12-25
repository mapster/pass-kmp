package no.rosbach.pass.core.crypto

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.DecryptError
import no.rosbach.pass.core.errors.EncryptError
import no.rosbach.pass.core.errors.MalformedMessage
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/**
 * OpenPGP encryption and decryption of entry contents. Implemented in `crypto`.
 */
interface EntryCrypto {
    /**
     * Decrypts [ciphertext]. Messages without integrity protection fail with `NotIntegrityProtected` unless
     * [allowUnprotected] is set; a failed integrity check is always `IntegrityCheckFailed`. The caller owns the result.
     */
    suspend fun decrypt(ciphertext: Ciphertext, allowUnprotected: Boolean = false): Outcome<Plaintext, DecryptError>

    /** Whether [ciphertext] is integrity protected, judged by packet type only; no card, no decryption. */
    fun isIntegrityProtected(ciphertext: Ciphertext): Outcome<Boolean, MalformedMessage>

    /**
     * Encrypts [plaintext], which the caller still owns, to [recipients] (`.gpg-id` specs). An expired key is refused
     * unless its ID is in [acceptedExpired], as [SubkeyState.Expired.keyId] has it. A revoked one always is.
     */
    fun encrypt(
        plaintext: Plaintext,
        recipients: List<String>,
        acceptedExpired: Set<String> = emptySet(),
    ): Outcome<Ciphertext, EncryptError>

    /** Health of each recipient's keys at [now]; a subkey expiring within [warnWithin] is `ExpiringSoon`. */
    fun keyHealth(recipients: List<String>, now: Instant, warnWithin: Duration = 60.days): List<KeyHealth>
}
