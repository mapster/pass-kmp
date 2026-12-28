package no.rosbach.pass.app.fill

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import no.rosbach.pass.app.Deadline
import no.rosbach.pass.app.copy.SecretClipboard
import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.site.FillTarget
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

/**
 * The entry of the last fill, for the next page of the same login, which then needs no key. Many sites ask for the user
 * name on one page and for the password on the next.
 *
 * It is held for 2 minutes, by the [clock] or the [timeSource], whichever says so first, and for one more fill. Whoever
 * forgets the PIN, or hides what is decrypted, has to [clear] it. Can be used on any thread.
 */
class JustFilled(
    private val clock: Clock,
    private val scope: CoroutineScope,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    private class Kept(val target: FillTarget, val name: EntryName, val entry: Entry, val deadline: Deadline)

    private val lock = Any()
    private var kept: Kept? = null

    /** Takes over [entry], and wipes it in time. What was kept before is wiped now. */
    fun keep(target: FillTarget, name: EntryName, entry: Entry) {
        val next = Kept(target, name, entry, Deadline(clock, timeSource, KEPT_FOR))
        val before = synchronized(lock) { kept.also { kept = next } }
        before?.entry?.clear()
        val clearing = scope.launch { next.deadline.await() }
        // Also when the scope has ended.
        val _ = clearing.invokeOnCompletion { drop(next) }
    }

    /** Gives what is kept for exactly this [target] and entry to the caller, who wipes it. Anything else stays. */
    fun take(target: FillTarget, name: EntryName): Entry? {
        val found = synchronized(lock) {
            val found = kept?.takeIf { it.target == target && it.name == name } ?: return null
            kept = null
            found
        }
        val isOver = found.deadline.hasCome()
        if (isOver) found.entry.clear()
        return found.entry.takeUnless { isOver }
    }

    /** Wipes what is kept, before this returns. */
    fun clear() {
        synchronized(lock) { kept.also { kept = null } }?.entry?.clear()
    }

    /** Wipes what is kept if its time is over, for when the phone wakes up. */
    fun clearIfDue() {
        synchronized(lock) { kept }?.takeIf { it.deadline.hasCome() }?.let(::drop)
    }

    private fun drop(over: Kept) {
        synchronized(lock) {
            if (kept !== over) return
            kept = null
        }
        over.entry.clear()
    }

    private companion object {
        val KEPT_FOR = 2.minutes
    }
}

/** For a swipe on the notification that tells of either: any is for all that is decrypted. */
fun clearDecrypted(justFilled: JustFilled, clipboard: SecretClipboard?) {
    justFilled.clear()
    clipboard?.clearNow()
}
