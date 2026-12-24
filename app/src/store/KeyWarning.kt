package no.rosbach.pass.app.store

import no.rosbach.pass.core.crypto.Fingerprint
import no.rosbach.pass.core.crypto.KeyHealth
import no.rosbach.pass.core.crypto.SubkeyState
import no.rosbach.pass.crypto.keys.SubkeyUsage
import kotlin.time.Instant

/**
 * One thing to say about a key that the store is encrypted to. `recipient` is the line in `.gpg-id`, which is untrusted
 * text.
 *
 * Ordered by urgency, which is the order of the types here:
 * - [NotFound], [Untrusted] and [Revoked]: nothing can be encrypted to the key, and waiting or renewing won't help.
 * - [Expired]: the same, until the key is renewed.
 * - [ExpiresSoon]: everything still works. The one that expires first comes first.
 *
 * Among [Revoked] and [Expired], the encryption subkey goes before the authentication subkey, since SSH doesn't care
 * about either. What is still equal goes by date, then by recipient.
 */
sealed interface KeyWarning {
    /** There is no key for [recipient], or it has nothing to encrypt to. */
    data class NotFound(val recipient: String) : KeyWarning

    /** The user hasn't said that the key is the right one. It can have other warnings too. */
    data class Untrusted(val recipient: String, val fingerprint: Fingerprint) : KeyWarning
    data class Revoked(val recipient: String, val usage: SubkeyUsage) : KeyWarning
    data class Expired(val recipient: String, val usage: SubkeyUsage, val at: Instant) : KeyWarning
    data class ExpiresSoon(
        val recipient: String,
        val usage: SubkeyUsage,
        val at: Instant,
        val daysLeft: Int,
    ) : KeyWarning
}

/** What there is to say about the keys in [health], most urgent first. No authentication subkey is nothing to say. */
internal fun keyWarnings(health: List<KeyHealth>, trustedKeys: Set<Fingerprint>): List<KeyWarning> =
    health.flatMap { key ->
        val fingerprint = key.primaryFingerprint
        listOfNotNull(
            KeyWarning.NotFound(key.recipient).takeIf { key.encryption == SubkeyState.Missing },
            fingerprint?.takeIf { it !in trustedKeys }?.let { KeyWarning.Untrusted(key.recipient, it) },
            warning(key.recipient, SubkeyUsage.ENCRYPTION, key.encryption),
            warning(key.recipient, SubkeyUsage.AUTHENTICATION, key.authentication),
        )
    }.sortedWith(BY_URGENCY)

private fun warning(recipient: String, usage: SubkeyUsage, state: SubkeyState): KeyWarning? = when (state) {
    is SubkeyState.Revoked -> KeyWarning.Revoked(recipient, usage)
    is SubkeyState.Expired -> KeyWarning.Expired(recipient, usage, state.expiredAt)
    is SubkeyState.ExpiringSoon -> KeyWarning.ExpiresSoon(recipient, usage, state.expiresAt, state.daysLeft)
    is SubkeyState.Valid, SubkeyState.Missing -> null
}

/** What a [KeyWarning] is ordered by. A part that a type doesn't have is null for all of that type. */
private class Urgency(
    val type: Int,
    val expiresAt: Instant?,
    val usage: SubkeyUsage?,
    val expiredAt: Instant?,
    val recipient: String,
)

private val KeyWarning.urgency: Urgency
    get() = when (this) {
        is KeyWarning.NotFound -> Urgency(0, null, null, null, recipient)
        is KeyWarning.Untrusted -> Urgency(1, null, null, null, recipient)
        is KeyWarning.Revoked -> Urgency(2, null, usage, null, recipient)
        is KeyWarning.Expired -> Urgency(3, null, usage, at, recipient)
        is KeyWarning.ExpiresSoon -> Urgency(4, at, usage, null, recipient)
    }

private val BY_URGENCY: Comparator<KeyWarning> = compareBy(
    { it.urgency.type },
    { it.urgency.expiresAt },
    { it.urgency.usage },
    { it.urgency.expiredAt },
    { it.urgency.recipient },
)
