package no.rosbach.pass.app.fill

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import no.rosbach.pass.app.Deadline
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.site.FillTarget
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

/**
 * The passwords that were just replaced in entries for forms in other apps. A site can refuse a new password after it
 * was saved, and then wants the one from before again, which the entry has no more.
 *
 * Each is held in memory only, for exactly the target and entry of that change, and for 10 minutes, by the [clock] or
 * the [timeSource], whichever says so first. It is one of the [KeptSecrets], which are wiped together. When Android ends
 * the app, it is gone, and only the git history has it. Can be used on any thread.
 */
class JustReplaced(
    private val clock: Clock,
    private val scope: CoroutineScope,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) {
    private class Kept(val target: FillTarget, val name: EntryName, val password: CharArray, val deadline: Deadline) {
        fun isFor(target: FillTarget, name: EntryName) = this.target == target && this.name == name
    }

    private val lock = Any()
    private var kept = emptyList<Kept>()
    private val mutableChanges = MutableStateFlow(0)

    /** Another number whenever something comes or goes. */
    val changes: StateFlow<Int> = mutableChanges.asStateFlow()

    /** Takes over [password], and wipes it in time. What was kept before for the same target and entry is wiped now. */
    fun keep(target: FillTarget, name: EntryName, password: CharArray) {
        val next = Kept(target, name, password, Deadline(clock, timeSource, KEPT_FOR))
        replace { all -> all.filterNot { it.isFor(target, name) } + next }
        val clearing = scope.launch { next.deadline.await() }
        // Also when the scope has ended.
        val _ = clearing.invokeOnCompletion { replace { it - next } }
    }

    /** Whether [copy] gives anything. */
    fun has(target: FillTarget, name: EntryName): Boolean =
        synchronized(lock) { kept.any { it.isFor(target, name) && !it.deadline.hasCome() } }

    /** A copy for the caller, who wipes it. It stays for the next change, for as long as it had. */
    fun copy(target: FillTarget, name: EntryName): CharArray? {
        clearIfDue()
        return synchronized(lock) { kept.find { it.isFor(target, name) }?.password?.copyOf() }
    }

    /** Wipes all, before this returns. */
    fun clear() = replace { emptyList() }

    /** Wipes those whose time is over, for when the phone wakes up. */
    fun clearIfDue() = replace { all -> all.filterNot { it.deadline.hasCome() } }

    private fun replace(change: (List<Kept>) -> List<Kept>) {
        synchronized(lock) {
            val before = kept
            kept = change(before)
            if (kept == before) return
            for (gone in before - kept.toSet()) gone.password.fill('\u0000')
        }
        mutableChanges.update { it + 1 }
    }

    private companion object {
        val KEPT_FOR = 10.minutes
    }
}
