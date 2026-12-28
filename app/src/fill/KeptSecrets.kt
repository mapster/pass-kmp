package no.rosbach.pass.app.fill

import kotlinx.coroutines.CoroutineScope
import no.rosbach.pass.app.copy.SecretClipboard
import kotlin.time.Clock
import kotlin.time.TimeSource

/**
 * All that stays decrypted after a fill, each for its time. Whoever forgets the PIN, or hides what is decrypted, has to
 * [clear] it, and so nothing that is kept can be left out there. Can be used on any thread.
 */
class KeptSecrets(clock: Clock, scope: CoroutineScope, timeSource: TimeSource = TimeSource.Monotonic) {
    val justFilled: JustFilled = JustFilled(clock, scope, timeSource)
    val justReplaced: JustReplaced = JustReplaced(clock, scope, timeSource)

    /** Wipes all of it, before this returns. */
    fun clear() {
        justFilled.clear()
        justReplaced.clear()
    }

    /** Wipes what is over, for when the phone wakes up. */
    fun clearIfDue() {
        justFilled.clearIfDue()
        justReplaced.clearIfDue()
    }
}

/** For a swipe on the notification that tells of what was copied: that is for all that is decrypted. */
fun clearDecrypted(kept: KeptSecrets, clipboard: SecretClipboard?) {
    kept.clear()
    clipboard?.clearNow()
}
