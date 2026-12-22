package no.rosbach.pass.crypto

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.EntryCrypto
import no.rosbach.pass.core.crypto.KeyHealth
import no.rosbach.pass.core.errors.DecryptError
import no.rosbach.pass.core.errors.EncryptError
import no.rosbach.pass.core.errors.MalformedMessage
import no.rosbach.pass.crypto.keys.KeyInspector
import no.rosbach.pass.crypto.keys.PublicKeyring
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/** [EntryCrypto] with the public keys in [keyring] and the private key on the card behind `session`. */
class PassCrypto(
    private val keyring: PublicKeyring,
    trustedPrimaryFingerprints: Set<String>,
    session: CardSession,
    clock: Clock = Clock.System,
) : EntryCrypto {
    private val encryptor = PassEncryptor(keyring, trustedPrimaryFingerprints, clock)
    private val decryptor = PassDecryptor(session)

    override suspend fun decrypt(ciphertext: ByteArray, allowUnprotected: Boolean): Outcome<ByteArray, DecryptError> =
        decryptor.decrypt(ciphertext, allowUnprotected)

    override fun isIntegrityProtected(ciphertext: ByteArray): Outcome<Boolean, MalformedMessage> =
        decryptor.isIntegrityProtected(ciphertext)

    override fun encrypt(
        plaintext: ByteArray,
        recipients: List<String>,
        allowExpired: Boolean,
    ): Outcome<ByteArray, EncryptError> = encryptor.encrypt(plaintext, recipients, allowExpired)

    override fun keyHealth(recipients: List<String>, now: Instant, warnWithin: Duration): List<KeyHealth> =
        recipients.map { spec -> KeyInspector.health(spec, keyring.resolve(spec), now, warnWithin) }
}
