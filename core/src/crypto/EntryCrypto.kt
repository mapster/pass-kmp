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
 * Key IDs and fingerprints are uppercase hex without spaces or `0x`.
 */
interface EntryCrypto {
    /**
     * Decrypts [ciphertext]. Messages without integrity protection fail with `NotIntegrityProtected` unless
     * [allowUnprotected] is set; a failed integrity check is always `IntegrityCheckFailed`.
     */
    suspend fun decrypt(ciphertext: ByteArray, allowUnprotected: Boolean = false): Outcome<ByteArray, DecryptError>

    /** Whether [ciphertext] is integrity protected, judged by packet type only; no card, no decryption. */
    fun isIntegrityProtected(ciphertext: ByteArray): Outcome<Boolean, MalformedMessage>

    /** Encrypts [plaintext] to [recipients] (`.gpg-id` specs). Expired keys are refused unless [allowExpired]. */
    fun encrypt(plaintext: ByteArray, recipients: List<String>, allowExpired: Boolean): Outcome<ByteArray, EncryptError>

    /** Health of each recipient's keys at [now]; a subkey expiring within [warnWithin] is `ExpiringSoon`. */
    fun keyHealth(recipients: List<String>, now: Instant, warnWithin: Duration = 60.days): List<KeyHealth>
}
