package no.rosbach.pass.app.store

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.EntryCrypto
import no.rosbach.pass.core.crypto.KeyHealth
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.errors.DecryptError
import no.rosbach.pass.core.errors.EncryptError
import no.rosbach.pass.core.errors.MalformedMessage
import no.rosbach.pass.crypto.PassCrypto
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * Passes every call on to [current], which can be replaced at any time, when the keys have changed. A call that has
 * begun goes on with the one it began with.
 */
internal class ReloadingCrypto(@Volatile var current: PassCrypto) : EntryCrypto {
    override suspend fun decrypt(ciphertext: Ciphertext, allowUnprotected: Boolean): Outcome<Plaintext, DecryptError> =
        current.decrypt(ciphertext, allowUnprotected)

    override fun isIntegrityProtected(ciphertext: Ciphertext): Outcome<Boolean, MalformedMessage> =
        current.isIntegrityProtected(ciphertext)

    override fun matchesRecipients(
        ciphertext: Ciphertext,
        recipients: List<String>,
    ): Outcome<Boolean?, MalformedMessage> = current.matchesRecipients(ciphertext, recipients)

    override fun encrypt(
        plaintext: Plaintext,
        recipients: List<String>,
        acceptedExpired: Set<String>,
    ): Outcome<Ciphertext, EncryptError> = current.encrypt(plaintext, recipients, acceptedExpired)

    override fun keyHealth(recipients: List<String>, now: Instant, warnWithin: Duration): List<KeyHealth> =
        current.keyHealth(recipients, now, warnWithin)
}
