package no.rosbach.pass.core.sync

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.SyncError

/** The remote that a store is shared through. */
interface StoreRemote {
    /**
     * Brings the changes of this device and the remote together, on both. It may ask for the PIN. Concurrent calls run
     * one after the other, and entries can be read and saved in the meantime. Not to be called inside
     * [StoreHistory.exclusive].
     *
     * On an error, the changes of this device are kept, and the next sync has them.
     */
    suspend fun sync(): Outcome<SyncResult, SyncError>

    /** The commits that aren't known to be on the remote. This doesn't ask the remote. */
    fun unpushedCommits(): Outcome<Int, GitIoFailure>
}

/** What came of a sync. */
sealed interface SyncResult {
    /**
     * This device and the remote have the same commits, except for those made since. [pulled] is how many commits the
     * remote had that this device didn't. [pushed] is how many of this device's the remote has now, but didn't before.
     */
    data class Synced(val pulled: Int, val pushed: Int) : SyncResult

    /** Both sides changed these files, to different things. They were left as they are, and nothing was pushed. */
    data class Conflicted(val files: List<ConflictedFile>) : SyncResult
}
