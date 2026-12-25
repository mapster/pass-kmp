package no.rosbach.pass.core.sync

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.SyncError
import no.rosbach.pass.core.ifError
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Instant

/**
 * How the sync of a store is going.
 *
 * [unpushed] is how many commits aren't known to be on the remote. [lastSynced] is when a sync last succeeded, or null
 * if none has since the app started. [lastError] is what the last attempt failed with, or null if it didn't.
 * [conflicts] are the files to choose a side for, with [SyncService.resolve]. They are as of the last attempt, or of
 * the start of the app before that.
 */
data class SyncState(
    val running: Boolean,
    val unpushed: Int,
    val lastSynced: Instant?,
    val lastError: SyncError?,
    val conflicts: List<ConflictedFile>,
)

/**
 * Syncs a store with its [remote] when it is due, one sync at a time, and keeps the [state] of it for the UI.
 *
 * [unfinished] is why a sync from before the app started couldn't be finished, if one couldn't. It is the
 * [SyncState.lastError] until the next attempt, or until [finished].
 *
 * The constructor counts the unpushed commits and looks for conflicts. That reads files, so it doesn't belong on a UI
 * thread.
 */
class SyncService(
    private val remote: StoreRemote,
    private val clock: Clock = Clock.System,
    private val unfinished: SyncError? = null,
) {
    private val mutableState = MutableStateFlow(
        SyncState(running = false, unpushed = 0, lastSynced = null, lastError = unfinished, conflicts = emptyList()),
    )

    val state: StateFlow<SyncState> = mutableState.asStateFlow()

    /** Held during an attempt. Only its holder writes [lastAttempt]. */
    private val attempting = Mutex()

    /** When the last attempt ended, successful or not. A cancelled one doesn't count. */
    @Volatile
    private var lastAttempt: Instant? = null

    /** Held from a count until it is in [state], so that an older count can't replace a newer one. */
    private val counting = Any()

    init {
        updateAll { it }
    }

    /** Syncs now. While another sync runs, this waits for it and then runs its own, for what was written since. */
    suspend fun sync(): Outcome<SyncResult, SyncError> = attempting.withLock { attempt { remote.sync() } }

    /**
     * Syncs, unless the last attempt ended no more than [maxAge] ago; then the result is null. A failed attempt counts
     * too, so that a user who dismissed the PIN prompt isn't asked again at once. While another sync runs, this waits
     * for it, and that one counts as well.
     *
     * [unattended] is for a sync that the user didn't ask for, and that isn't allowed to ask for the PIN. When it ends
     * with [PinEntryCancelled], that is only the result here: it doesn't count as an attempt, and isn't put in
     * [SyncState.lastError], which stays as it was. So a [PinEntryCancelled] there is always the user's own choice.
     */
    suspend fun syncIfStale(
        maxAge: Duration = 10.minutes,
        unattended: Boolean = false,
    ): Outcome<SyncResult, SyncError>? = attempting.withLock {
        if (isStale(maxAge)) attempt(unattended) { remote.sync() } else null
    }

    /**
     * Whether [syncIfStale] would sync now, if no other sync is running. This doesn't wait for one.
     *
     * An attempt in the future is stale: the clock was set back since, so its age is unknown.
     */
    fun isStale(maxAge: Duration = 10.minutes): Boolean {
        val age = clock.now() - (lastAttempt ?: return true)
        return age !in Duration.ZERO..maxAge
    }

    /** Settles the conflicts as [StoreRemote.resolve] does. Otherwise the same as [sync]. */
    suspend fun resolve(choices: Map<ConflictedFile, ConflictSide>): Outcome<SyncResult, SyncError> =
        attempting.withLock { attempt { remote.resolve(choices) } }

    /** Recounts the unpushed commits, after a write. This reads files, so it doesn't belong on a UI thread. */
    fun refresh() = recount { it }

    /** What was [unfinished] is finished now. An error of a later attempt stays. Otherwise as [refresh]. */
    fun finished() = recount { if (it.lastError === unfinished) it.copy(lastError = null) else it }

    /** Runs [call] and puts what came of it in [state]. Only while holding [attempting]. */
    private suspend fun attempt(
        unattended: Boolean = false,
        call: suspend () -> Outcome<SyncResult, SyncError>,
    ): Outcome<SyncResult, SyncError> {
        // Stays as it is when the call is cancelled, or lacked the PIN unattended: only running is reset then.
        var result: (SyncState) -> SyncState = { it }
        mutableState.update { it.copy(running = true) }
        try {
            val outcome = call()
            if (unattended && outcome == PinEntryCancelled.err()) return outcome
            val now = clock.now()
            lastAttempt = now
            result = { it.with(outcome, now) }
            return outcome
        } finally {
            // Also when cancelled, as commits may have been pushed, or a conflict settled, by then.
            withContext(NonCancellable) {
                withContext(Dispatchers.IO) { updateAll { result(it).copy(running = false) } }
            }
        }
    }

    private fun SyncState.with(outcome: Outcome<SyncResult, SyncError>, now: Instant): SyncState = when (outcome) {
        is Outcome.Ok -> when (outcome.value) {
            is SyncResult.Synced -> copy(lastSynced = now, lastError = null)
            is SyncResult.Conflicted -> copy(lastError = null)
        }
        is Outcome.Err -> copy(lastError = outcome.error)
    }

    /**
     * As [recount], and takes the conflicts from [remote]. An attempt that failed may have settled or found some, so
     * its result doesn't tell.
     */
    private fun updateAll(change: (SyncState) -> SyncState) {
        val found = remote.conflicts()
        recount { state -> change(state).copy(conflicts = found.ifError { state.conflicts }) }
    }

    /** Counts the unpushed commits, and updates the state with that and [change] at once. */
    private fun recount(change: (SyncState) -> SyncState) = synchronized(counting) {
        val counted = remote.unpushedCommits()
        mutableState.update { state -> change(state).copy(unpushed = counted.ifError { state.unpushed }) }
    }
}
