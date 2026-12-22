package no.rosbach.pass.core.crypto

import kotlin.time.Instant

/**
 * Key health for one `.gpg-id` [recipient]. [primaryFingerprint] is null when no key matches the recipient.
 * Key IDs and fingerprints are uppercase hex without spaces or `0x`.
 */
data class KeyHealth(
    val recipient: String,
    val primaryFingerprint: String?,
    val encryption: SubkeyState,
    val authentication: SubkeyState,
)

/** State of the subkey used for one capability (encryption or authentication). */
sealed interface SubkeyState {
    /** Usable; [expiresAt] is null when the subkey never expires. */
    data class Valid(val keyId: String, val expiresAt: Instant?) : SubkeyState

    /** Usable, but expires within the warning window. */
    data class ExpiringSoon(val keyId: String, val expiresAt: Instant, val daysLeft: Int) : SubkeyState

    data class Expired(val keyId: String, val expiredAt: Instant) : SubkeyState

    data class Revoked(val keyId: String) : SubkeyState

    /** No subkey with this capability. */
    data object Missing : SubkeyState
}
