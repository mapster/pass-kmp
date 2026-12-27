package no.rosbach.pass.git.ssh

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Fingerprint
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.ChooseCardError
import no.rosbach.pass.core.errors.MalformedCardData
import no.rosbach.pass.core.errors.NoAuthenticationKey
import no.rosbach.pass.core.errors.SshIdentityError
import no.rosbach.pass.core.errors.UnsupportedCardKey
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import no.rosbach.pass.crypto.CardSession
import no.rosbach.pass.crypto.card.CardInfo
import no.rosbach.pass.crypto.card.OpenPgpCard

/**
 * The public half of a card's authentication key: its OpenPGP v4 [fingerprint], which tells cards apart, and the same
 * key for SSH, which must be RSA. The app keeps [toLine], so that the card is only needed to sign.
 */
data class CardSshIdentity(val fingerprint: Fingerprint, val publicKey: SshPublicKey) {
    init {
        require(V4_FINGERPRINT.matches(fingerprint.hex)) { "Not a v4 fingerprint" }
        requireNotNull(publicKey.toRsaOrNull()) { "Not an RSA key" }
    }

    /** `ssh-rsa AAAA… openpgp:<fingerprint>`: a public key line for `authorized_keys`, and the input to [parse]. */
    fun toLine(): String = "${publicKey.type} ${publicKey.base64} $COMMENT_PREFIX${fingerprint.hex}"

    companion object {
        private const val COMMENT_PREFIX = "openpgp:"
        private val V4_FINGERPRINT = Regex("[0-9A-F]{40}")

        /** Reads what [toLine] wrote, or returns null for anything else. */
        fun parse(line: String): CardSshIdentity? {
            val parts = line.split(' ')
            if (parts.size != 3) return null
            val [type, base64, comment] = parts

            val publicKey = SshPublicKey.parse(base64) ?: return null
            if (publicKey.type != type || publicKey.toRsaOrNull() == null) return null
            val fingerprint = comment.removePrefix(COMMENT_PREFIX)
            if (fingerprint == comment || !V4_FINGERPRINT.matches(fingerprint)) return null
            return CardSshIdentity(Fingerprint(fingerprint), publicKey)
        }

        /** Reads the identity from the card, which needs no PIN. */
        suspend fun read(session: CardSession): Outcome<CardSshIdentity, SshIdentityError> =
            session.withCard(::readFrom).ifError { return it.err() }

        /** As [read], but asks the user for the card if they bring it, see [CardSession.withCard]. */
        suspend fun readWhenBrought(session: CardSession): Outcome<CardSshIdentity, ChooseCardError> =
            session.withCard(awaitTap = true, ::readFrom).ifError { return it.err() }

        private fun readFrom(card: OpenPgpCard, info: CardInfo): Outcome<CardSshIdentity, SshIdentityError> {
            val fingerprint = info.authenticationFingerprint ?: return NoAuthenticationKey.err()
            if (info.authenticationRsaModulusBits == null) return UnsupportedCardKey("not an RSA key").err()

            val key = card.readAuthenticationKey().ifError { return it.err() }
            if (key.modulus.signum() == 0 || key.exponent.signum() == 0) {
                return MalformedCardData("RSA modulus or exponent is zero").err()
            }
            return CardSshIdentity(fingerprint, SshPublicKey.rsa(key.modulus, key.exponent)).ok()
        }
    }
}
