package no.rosbach.pass.git

import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.IntegrateError
import no.rosbach.pass.core.errors.RemoteHistoryRewritten
import no.rosbach.pass.core.errors.RemoteRejected
import no.rosbach.pass.core.errors.SyncError
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.map
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.ConflictSide
import no.rosbach.pass.core.sync.ConflictedFile
import no.rosbach.pass.core.sync.StoreHistory
import no.rosbach.pass.core.sync.SyncResult
import no.rosbach.pass.git.transport.GitAccess
import no.rosbach.pass.git.transport.printable
import no.rosbach.pass.git.transport.withSshConnection
import org.eclipse.jgit.api.TransportConfigCallback
import org.eclipse.jgit.lib.Constants
import org.eclipse.jgit.lib.NullProgressMonitor
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.RefUpdate
import org.eclipse.jgit.lib.Repository
import org.eclipse.jgit.transport.RefSpec
import org.eclipse.jgit.transport.RemoteRefUpdate
import org.eclipse.jgit.transport.TagOpt
import org.eclipse.jgit.transport.Transport
import org.eclipse.jgit.transport.URIish

/**
 * Syncs a clone with the branch of [remote] that it is for. [trackingRef] is where the clone keeps what the remote had
 * last. [history] is only locked while files may change, never while waiting for the remote or the user.
 *
 * Files that aren't committed yet are committed first. With [refuseChanges], they never are: it is called instead,
 * inside `exclusive`, and says which error they are.
 */
internal class GitSync(
    private val repository: Repository,
    private val remote: RemoteUrl,
    branch: String,
    private val trackingRef: String,
    private val access: GitAccess,
    private val history: StoreHistory,
    private val integrator: Integrator,
    private val refuseChanges: (() -> Outcome<Unit, IntegrateError>)? = null,
) {
    private val remoteRef = "${Constants.R_HEADS}$branch"

    /** Held for a whole sync, so that they run one after the other. */
    private val mutex = Mutex()

    suspend fun run(): Outcome<SyncResult, SyncError> = run(resolution = null)

    /** As [run], but settles a conflict with [choices], if they are for the versions in conflict by then. */
    suspend fun resolve(choices: Map<ConflictedFile, ConflictSide>): Outcome<SyncResult, SyncError> =
        run(Resolution(choices))

    /** Runs [block] while no sync does, or returns null at once when one is running. */
    suspend fun <T : Any> unlessRunning(block: suspend () -> T): T? {
        if (!mutex.tryLock()) return null
        return try {
            block()
        } finally {
            mutex.unlock()
        }
    }

    /** What is in conflict with what the remote had last. */
    fun conflicts(): Outcome<List<ConflictedFile>, GitIoFailure> {
        val remoteTip = git("conflicts") { repository.resolve(trackingRef) }.ifError { return it.err() }
        return if (remoteTip == null) emptyList<ConflictedFile>().ok() else integrator.conflicts(remoteTip)
    }

    /** What [side] had in [file] when that was in conflict, or null if it was deleted. */
    fun conflictVersion(file: ConflictedFile, side: ConflictSide): Outcome<Ciphertext?, GitIoFailure> {
        val version = when (side) {
            ConflictSide.LOCAL -> file.local
            ConflictSide.REMOTE -> file.remote
        }
        val id = version.id ?: return null.ok()
        if (!ObjectId.isId(id)) return GitIoFailure("read conflict", "the version is not valid").err()
        return git("read conflict") {
            val blob = repository.open(ObjectId.fromString(id), Constants.OBJ_BLOB)
            if (blob.size > MAX_VERSION_BYTES) return GitIoFailure("read conflict", "the file is too large").err()
            Ciphertext(blob.getCachedBytes(MAX_VERSION_BYTES))
        }
    }

    private suspend fun run(resolution: Resolution?): Outcome<SyncResult, SyncError> = mutex.withLock {
        // Before anything that can fail without a network or a card.
        history.exclusive { settleFiles() }.ifError { return it.err() }
        val [integration, pushed] = withSshConnection(remote, access) { exchange(it, resolution) }
            .ifError { return it.err() }
            .ifError { return it.err() }
        when (integration) {
            is Integration.Conflicted -> SyncResult.Conflicted(integration.files)
            is Integration.Done -> SyncResult.Synced(integration.pulled, pushed)
        }.ok()
    }

    /** Commits the files that aren't yet, or refuses them. After this, the files are as in the last commit. */
    private fun StoreHistory.Scope.settleFiles(): Outcome<Unit, IntegrateError> =
        if (refuseChanges != null) refuseChanges() else commit(LEFTOVERS_MESSAGE)

    /** Returns what came of integrating, in all rounds, and how many commits were pushed. */
    private suspend fun exchange(
        connection: TransportConfigCallback,
        resolution: Resolution?,
    ): Outcome<Pair<Integration, Int>, SyncError> {
        var pulled = 0
        repeat(MAX_ROUNDS) {
            val remoteTip = fetch(connection).ifError { return it.err() }
            val [integration, tip] = integrate(remoteTip, resolution).ifError { return it.err() }
            when (integration) {
                is Integration.Conflicted -> return (integration to 0).ok()
                is Integration.Done -> pulled += integration.pulled
            }
            if (tip == remoteTip) return (Integration.Done(pulled) to 0).ok()

            val unpushed = git("sync") { countCommits(repository, tip, notIn = remoteTip) }.ifError { return it.err() }
            val isPushed = push(connection, remoteTip, tip).ifError { return it.err() }
            if (isPushed) return (Integration.Done(pulled) to unpushed).ok()
        }
        return RemoteRejected("The remote changed during each of $MAX_ROUNDS attempts").err()
    }

    /**
     * Fetches the branch, and returns its tip. The tracking ref only ever moves forward. When it can't, the remote's
     * history was rewritten, and the ref keeps the old tip, so that the next fetch finds that too.
     */
    private fun fetch(connection: TransportConfigCallback): Outcome<ObjectId, SyncError> =
        openTransport(connection).use { transport ->
            transport.tagOpt = TagOpt.NO_TAGS
            // Without a leading `+`, which would let it replace the tracking ref.
            val refSpec = RefSpec("$remoteRef:$trackingRef")
            // It reads the trees of what the clone has already, to see whether anything is missing.
            val result = readingTrees { transport.fetch(NullProgressMonitor.INSTANCE, listOf(refSpec)) }
            // Null when the remote has what it had. JGit doesn't throw when it refuses.
            when (val update = result.getTrackingRefUpdate(trackingRef)?.result) {
                null, in MOVED -> result.getAdvertisedRef(remoteRef).objectId.ok()
                RefUpdate.Result.REJECTED -> RemoteHistoryRewritten.err()
                else -> GitIoFailure("fetch", "the tracking branch could not be updated: $update").err()
            }
        }

    /** Integrates [remoteTip], and returns what came of it with the tip of the branch after that. */
    private suspend fun integrate(
        remoteTip: ObjectId,
        resolution: Resolution?,
    ): Outcome<Pair<Integration, ObjectId>, IntegrateError> =
        history.exclusive {
            // Again, since a save whose commit failed, or another change, may have come in between.
            settleFiles().ifError { return@exclusive it.err() }
            val integration = integrator.integrate(remoteTip, resolution).ifError { return@exclusive it.err() }
            git("sync") { repository.resolve(Constants.HEAD) }.map { integration to it }
        }

    /**
     * Pushes exactly [tip], if the remote is still at [remoteTip]. Returns false when it isn't. A remote that was set
     * back since it was fetched would otherwise look like one that [tip] builds on, and get its old commits again.
     *
     * This uses the connection itself, because `Transport.push`, and so `PushCommand`, always runs the `pre-push` hook.
     */
    private fun push(
        connection: TransportConfigCallback,
        remoteTip: ObjectId,
        tip: ObjectId,
    ): Outcome<Boolean, SyncError> {
        val update = RemoteRefUpdate(repository, tip.name, tip, remoteRef, false, null, remoteTip)
        openTransport(connection).use { transport ->
            transport.openPush().use { push ->
                if (push.getRef(remoteRef)?.objectId != remoteTip) return false.ok()
                push.push(NullProgressMonitor.INSTANCE, mapOf(remoteRef to update))
            }
        }
        if (update.status != RemoteRefUpdate.Status.OK) {
            return RemoteRejected(printable(update.message ?: "${update.status}")).err()
        }

        val tracked = repository.updateRef(trackingRef).apply {
            setNewObjectId(tip)
            setRefLogMessage("push", false)
        }.update()
        return if (tracked in MOVED) true.ok()
        else GitIoFailure("push", "the tracking branch could not be updated: $tracked").err()
    }

    /** By its URL and not its name, so that no setting of the clone has a say. */
    private fun openTransport(connection: TransportConfigCallback): Transport =
        Transport.open(repository, URIish(remote.toUrl())).also { connection.configure(it) }

    private companion object {
        const val LEFTOVERS_MESSAGE = "Save uncommitted changes."

        /** How often to fetch, integrate and push, when others push at the same time. */
        const val MAX_ROUNDS = 3

        /** What `PassDecryptor` takes by default. A version can come from anyone who can push. */
        const val MAX_VERSION_BYTES = 16 * 1024 * 1024

        /** A ref is where it should be. */
        val MOVED = setOf(RefUpdate.Result.NEW, RefUpdate.Result.FAST_FORWARD, RefUpdate.Result.NO_CHANGE)
    }
}
