package no.rosbach.pass.crypto

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.EntryCrypto
import no.rosbach.pass.core.crypto.Fingerprint
import no.rosbach.pass.core.crypto.KeyHealth
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.errors.DecryptError
import no.rosbach.pass.core.errors.EncryptError
import no.rosbach.pass.core.errors.MalformedMessage
import no.rosbach.pass.core.map
import no.rosbach.pass.crypto.keys.KeyInspector
import no.rosbach.pass.crypto.keys.PublicKeyring
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant

/** [EntryCrypto] with the public keys in [keyring] and the private key on the card behind `session`. */
class PassCrypto(
    private val keyring: PublicKeyring,
    trustedPrimaryFingerprints: Set<Fingerprint>,
    session: CardSession,
    clock: Clock = Clock.System,
) : EntryCrypto {
    private val encryptor = PassEncryptor(keyring, trustedPrimaryFingerprints, clock)
    private val decryptor = PassDecryptor(session)

    override suspend fun decrypt(ciphertext: Ciphertext, allowUnprotected: Boolean): Outcome<Plaintext, DecryptError> =
        decryptor.decrypt(ciphertext, allowUnprotected)

    override fun isIntegrityProtected(ciphertext: Ciphertext): Outcome<Boolean, MalformedMessage> =
        decryptor.isIntegrityProtected(ciphertext)

    override fun matchesRecipients(
        ciphertext: Ciphertext,
        recipients: List<String>,
    ): Outcome<Boolean?, MalformedMessage> = decryptor.recipientKeyIds(ciphertext).map { keyIds ->
        if (keyIds == null) return@map false
        val rings = recipients.map(keyring::resolve)
        val known = rings.filterNotNull()
        val hasAllKeys = known.size == rings.size
        val visible = keyIds - WILDCARD_KEY_ID
        val hasHidden = WILDCARD_KEY_ID in keyIds
        // Someone who isn't a recipient can read it, and a recipient can't.
        val hasStranger = visible.any { id -> known.none { KeyInspector.hasKey(it, id) } }
        val lacksRecipient = known.any { ring -> visible.none { KeyInspector.hasKey(ring, it) } }
        when {
            hasStranger && hasAllKeys || lacksRecipient && !hasHidden -> false
            hasStranger || lacksRecipient || hasHidden || !hasAllKeys -> null
            else -> true
        }
    }

    override fun encrypt(
        plaintext: Plaintext,
        recipients: List<String>,
        acceptedExpired: Set<String>,
    ): Outcome<Ciphertext, EncryptError> = encryptor.encrypt(plaintext, recipients, acceptedExpired)

    override fun keyHealth(recipients: List<String>, now: Instant, warnWithin: Duration): List<KeyHealth> =
        recipients.map { spec -> KeyInspector.health(spec, keyring.resolve(spec), now, warnWithin) }
}
