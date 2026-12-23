package no.rosbach.pass.core.sync

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Ciphertext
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

    /**
     * Syncs as [sync] does, and settles a conflict with [choices]: whose version to keep of each file. The other
     * version stays in the history.
     *
     * A choice is between the two versions in its [ConflictedFile], and only counts when they are what is in conflict
     * now. When a file in conflict has no choice that counts, the result is [SyncResult.Conflicted] again, with what is
     * in conflict now, and none of the choices is applied. A choice for a file that isn't in conflict any more is
     * ignored.
     *
     * A file on one side and a directory of that name on the other are decided together: the file and all that is in
     * the directory need the same choice, and a change to any of them since means that all have to be chosen again.
     *
     * The remote can change again before it gets the result. Then the choices have been applied here, and a
     * [SyncResult.Conflicted] is about what came after them.
     */
    suspend fun resolve(choices: Map<ConflictedFile, ConflictSide>): Outcome<SyncResult, SyncError>

    /**
     * What is in conflict between this device's commits and what the remote had when it was last asked, by path. This
     * doesn't ask the remote. It reads files, so it doesn't belong on a UI thread.
     */
    fun conflicts(): Outcome<List<ConflictedFile>, GitIoFailure>

    /**
     * What [side] has in [file], or null if it deleted the file. It is the version that [file] was made with, whatever
     * was committed since. One that is too large for an entry, or that doesn't exist, is an error. This doesn't ask the
     * remote.
     */
    fun conflictVersion(file: ConflictedFile, side: ConflictSide): Outcome<Ciphertext?, GitIoFailure>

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

    /**
     * Both sides changed these files, to different things. They were left as they are here, and the remote didn't get
     * this device's commits.
     */
    data class Conflicted(val files: List<ConflictedFile>) : SyncResult
}
