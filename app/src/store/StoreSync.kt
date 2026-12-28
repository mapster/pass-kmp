package no.rosbach.pass.app.store

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.app.Settings
import no.rosbach.pass.app.SettingsFile
import no.rosbach.pass.app.card.BegunAt
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.fill.Associations
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.EntryVersion
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.PassService
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.AppFileUnusable
import no.rosbach.pass.core.errors.DeleteEntryError
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.MoveEntryError
import no.rosbach.pass.core.errors.NotAClone
import no.rosbach.pass.core.errors.OpenError
import no.rosbach.pass.core.errors.SyncError
import no.rosbach.pass.core.errors.UnknownHostKey
import no.rosbach.pass.core.errors.UnsupportedRemote
import no.rosbach.pass.core.errors.UseCardError
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.ConflictSide
import no.rosbach.pass.core.sync.ConflictedFile
import no.rosbach.pass.core.sync.SyncResult
import no.rosbach.pass.core.sync.SyncService
import no.rosbach.pass.core.sync.SyncState
import no.rosbach.pass.git.GitStoreRepository
import no.rosbach.pass.git.SetAside
import no.rosbach.pass.git.ssh.CardSshIdentity
import no.rosbach.pass.git.ssh.KnownHosts
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/**
 * Syncs [store] when the user wants it, and in the background when that disturbs nobody. How it went is in the state of
 * [StoreSession.sync]. Whatever a sync pulled is in [StoreSession.listing] when the call returns, also when the sync
 * failed or was cancelled after that.
 *
 * When the store can't be synced at all, [inBackground] does nothing, and the others change nothing and return
 * [StoreSession.syncProblem], as a [GitIoFailure].
 *
 * [knownHosts] is the one that [store] was opened with. All syncs of the store must go through here, or a background
 * one could keep another from asking for the PIN. The [associations] are kept up to date by [move] and [delete].
 *
 * Every function runs in the coroutine of its caller and leaves nothing behind when that ends. So before
 * [StoreSession.close], cancel **and join** every coroutine that calls one: a cancelled one can take a moment to end.
 */
class StoreSync(
    private val store: StoreSession,
    private val card: CardAccess,
    private val settings: SettingsFile,
    private val knownHosts: KnownHosts,
    private val associations: Associations,
) {
    private val mutableChangeNote = MutableStateFlow(store.repository?.unfinished?.takeIf { it.isChange }?.why)

    /** Whether a sync from before the app started is still to be finished, see [GitStoreRepository.unfinished]. */
    @Volatile
    private var isSyncUnfinished = store.repository?.unfinished?.isChange == false

    /**
     * Why the store's files don't have the last change yet, although it is recorded. It may be from before the app
     * started. Null once another change or a sync has worked, since they have it then, or once [inBackground] has tried
     * again.
     */
    val changeNote: StateFlow<GitIoFailure?> = mutableChangeNote.asStateFlow()

    private val mutableChanges = MutableStateFlow(0)

    /** How many changes were recorded here. This tells them apart, as two can fail in the same way after that. */
    internal val changes: StateFlow<Int> = mutableChanges.asStateFlow()

    /** Held while [changes] and [changeNote] change, so that they are about the same change. */
    private val noting = Any()

    /** Held during a sync, so that [StoreSession.syncMayPrompt] is for that one only. */
    private val syncing = Mutex()

    /**
     * Syncs if it is due, a card is connected and the PIN is cached. Never asks for the PIN. It is due when the last
     * attempt, of any kind, is older than [Settings.syncAfterMinutes]. It is also due when there are changes to push,
     * but not after an attempt that failed or ended in a conflict, or it would do so again each time.
     *
     * Does nothing while another sync runs. When the PIN expires before the server wants it, this ends without a trace,
     * and the next call tries again. So it does when the card is gone by then, if the user brings that when it is asked
     * for, as this never asks. Any other error is in the state, as for a sync that the user asked for.
     *
     * Whether or not it syncs, this first tries again to finish what was interrupted, which needs neither card nor PIN.
     * Afterwards this also tidies the clone, which [now] and the others leave to it, since someone waits for them.
     */
    suspend fun inBackground() {
        settle()
        val sync = store.sync ?: return
        // The cheapest first. Looking for a card opens it, and waits while the user is asked for the PIN.
        if (syncing.isLocked || !isDue(sync) || !card.pinCached.value) return
        card.isPresent().ifError { return }
        // Using the card has also wiped a PIN that had expired.
        if (!card.pinCached.value || !syncing.tryLock()) return
        val outcome = try {
            unattended(sync, if (hasChangesToPush(sync)) ANY_AGE else interval())
        } finally {
            syncing.unlock()
        }
        if (outcome != null) {
            // When it fails, the clone works as before, and the next sync tries again.
            val _ = store.repository?.tidy()
        }
    }

    private fun isDue(sync: SyncService): Boolean = sync.isStale(interval()) || hasChangesToPush(sync)

    private fun hasChangesToPush(sync: SyncService): Boolean {
        val state = sync.state.value
        return isUnfinished(state) && state.lastError == null && state.conflicts.isEmpty()
    }

    /** Whether there are changes here that the remote may not have. One with a [changeNote] isn't counted yet. */
    private fun isUnfinished(state: SyncState): Boolean = state.unpushed > 0 || changeNote.value != null

    /** Syncs without ever asking for the PIN. Only while holding [syncing]. */
    private suspend fun unattended(sync: SyncService, maxAge: Duration): Outcome<SyncResult, SyncError>? = try {
        store.syncMayPrompt = false
        refreshingAfter { sync.syncIfStale(maxAge, unattended = true) }
    } finally {
        store.syncMayPrompt = true
    }

    /**
     * After a change here: syncs if a card is connected and the PIN is cached, however recent the last sync was. Waits
     * for one that runs, and does nothing if that one took the change along. Never asks for the PIN. Otherwise as
     * [inBackground], which tries again when this can't.
     */
    suspend fun afterChange() {
        val sync = store.sync ?: return
        if (!card.pinCached.value) return
        card.isPresent().ifError { return }
        syncing.withLock {
            if (!card.pinCached.value || !isUnfinished(sync.state.value)) return
            val _ = unattended(sync, ANY_AGE)
        }
    }

    /**
     * Whether there are changes here that the remote may not have, and that it is worth trying to push now. As for
     * [inBackground], it isn't in a conflict, nor soon after an attempt that failed. So a server that can't be reached
     * is only waited for once in a while.
     */
    internal val hasUnsent: Boolean
        get() {
            val sync = store.sync ?: return false
            val state = sync.state.value
            return isUnfinished(state) && state.conflicts.isEmpty() &&
                (state.lastError == null || sync.isStale(interval()))
        }

    /**
     * Pushes what [hasUnsent] tells of, while someone waits for that with the card in their hand. Otherwise as
     * [afterChange]. Whoever waits can stop doing so at any time, and should let this go on: it ends by itself when the
     * card is gone.
     */
    internal suspend fun sendChanges() {
        val sync = store.sync ?: return
        if (!hasUnsent || !card.pinCached.value) return
        card.isPresent().ifError { return }
        syncing.withLock {
            if (hasUnsent && card.pinCached.value) { val _ = unattended(sync, ANY_AGE) }
        }
    }

    /** Whether a sync runs, or would by [inBackground] if a card was there, so that it is good for one to stay. */
    val isWanted: Boolean
        get() = syncing.isLocked || card.pinCached.value && store.sync?.let(::isDue) == true

    /** Syncs as [inBackground], and returns once no sync runs any more, whoever has begun it. */
    suspend fun finishDue() {
        syncing.withLock {}
        inBackground()
        // Another one may have come first.
        syncing.withLock {}
    }

    /**
     * Makes a change to the store with [make], which runs on `Dispatchers.IO`. When it was recorded, also if that is
     * with a [GitIoFailure], see [PassService], [changeNote] tells about it, and the entries and the unpushed commits
     * are up to date when this returns. Call [afterChange] after that, when nobody waits any more.
     */
    internal suspend fun <E : Any> change(make: suspend (PassService) -> Outcome<Unit, E>): Outcome<Unit, E> {
        val outcome = withContext(Dispatchers.IO) { make(store.passwords) }
        if (!outcome.isRecorded()) {
            // It may have finished the one before first.
            settle()
            return outcome
        }
        synchronized(noting) {
            mutableChanges.value++
            mutableChangeNote.value = (outcome as? Outcome.Err)?.error as? GitIoFailure
        }
        // What can't be read now is as it was, and the change is made in any case.
        val _ = store.refresh()
        withContext(Dispatchers.IO) { store.sync?.refresh() }
        return outcome
    }

    /** Renames an entry, as [change]. What was remembered for it follows, also when the files can't yet. */
    internal suspend fun move(from: EntryName, to: EntryName): Outcome<Unit, MoveEntryError> = change { passwords ->
        // Before the entries are listed again, so that nobody finds the new name without what belongs to it.
        passwords.move(from, to).also { if (it.isRecorded()) associations.renamed(from, to) }
    }

    /** Deletes an entry if it is [version], as [change], with what was remembered for it. */
    internal suspend fun delete(name: EntryName, version: EntryVersion): Outcome<Unit, DeleteEntryError> =
        change { passwords ->
            passwords.delete(name, version).also { if (it.isRecorded()) associations.forget(name) }
        }

    /** Tries again to finish a change or a sync that couldn't be. Does nothing when there is none. */
    private suspend fun settle() {
        if (changeNote.value == null && !isSyncUnfinished) return
        val before = changes.value
        checkNotNull(store.repository).finishInterrupted().ifError { return }
        forgetNote(before)
        val _ = store.refresh()
        val sync = checkNotNull(store.sync)
        withContext(Dispatchers.IO) { if (isSyncUnfinished) sync.finished() else sync.refresh() }
        isSyncUnfinished = false
    }

    /**
     * Whether the file of [name] may have its old content, as [changeNote] is about a change to it. When it can't be
     * told which entry that is about, it may be any.
     */
    internal suspend fun isWaiting(name: EntryName): Boolean {
        if (changeNote.value == null) return false
        val files = withContext(Dispatchers.IO) { checkNotNull(store.repository).waitingFiles() }
            .ifError { return true }
        return name.path + ENTRY_SUFFIX in files
    }

    /**
     * Syncs now, asking for the PIN if needed. Waits for a sync that is running, and then runs its own. After
     * [CardAccess.stopAsking], it doesn't ask any more, and neither do the others here.
     */
    suspend fun now(): Outcome<SyncResult, SyncError> {
        val sync = syncable().ifError { return it.err() }
        val begun = begun()
        return syncing.withLock { sync(begun) { sync.sync() } }
    }

    /**
     * Syncs as [now] does, and settles the conflicts with [choices], see `StoreRemote.resolve`. When something else is
     * in conflict by now, that is the result, and none of the choices has been used.
     */
    suspend fun resolve(choices: Map<ConflictedFile, ConflictSide>): Outcome<SyncResult, SyncError> {
        val sync = syncable().ifError { return it.err() }
        val begun = begun()
        return syncing.withLock { sync(begun) { sync.resolve(choices) } }
    }

    /**
     * Puts the files back as in the last commit, after something else than the app has changed them. What was changed or
     * added is moved to a new directory in [AppPaths.setAside]. This doesn't sync, but waits for a sync that runs. After
     * an error, some may have been moved: it says where. [StoreSession.listing] is up to date in any case.
     */
    suspend fun undoOutsideChanges(): Outcome<SetAside, GitIoFailure> {
        val _ = syncable().ifError { return it.err() }
        val repository = checkNotNull(store.repository)
        return syncing.withLock {
            val before = changes.value
            try {
                val directory = withContext(Dispatchers.IO) { store.newSetAside() }.ifError { return it.err() }
                repository.setAsideOutsideChanges(directory).also {
                    // It has finished that change first.
                    if (it is Outcome.Ok) forgetNote(before)
                }
            } finally {
                withContext(NonCancellable) { val _ = store.refresh() }
            }
        }
    }

    /**
     * Trusts [key], after the user has compared its fingerprint, and syncs. When the host has become known by another
     * key, or the key can't be saved, that is a [GitIoFailure] and nothing is synced.
     */
    suspend fun trustHost(key: UnknownHostKey): Outcome<SyncResult, SyncError> {
        val sync = syncable().ifError { return it.err() }
        val begun = begun()
        return syncing.withLock {
            withContext(Dispatchers.IO) { knownHosts.trust(key) }.ifError { return it.err() }
            sync(begun) { sync.sync() }
        }
    }

    /**
     * Uses the authentication key of the connected card from now on, or of the one that the user brings, and syncs.
     * When there is no card, or it has no key that can be used, nothing changes. When it is the sync that fails, the
     * card stays chosen, also if the server doesn't accept it: the user may have to add its key there first.
     *
     * When it is another card than before, the cached PIN is forgotten, and the sync asks for one. The new card would
     * count the old card's PIN as a failed attempt.
     */
    suspend fun useConnectedCard(): Outcome<SyncResult, UseCardError> {
        val sync = syncable().ifError { return it.err() }
        val begun = begun()
        return syncing.withLock {
            val identity = CardSshIdentity.readWhenBrought(card.session).ifError { return it.err() }
            withContext(Dispatchers.IO) { chooseCard(identity, settings, card) }.ifError { return it.err() }
            sync(begun) { sync.sync() }
        }
    }

    private fun interval() = settings.current.value.syncAfterMinutes.minutes

    private fun syncable(): Outcome<SyncService, GitIoFailure> =
        store.sync?.let { Outcome.Ok(it) } ?: checkNotNull(store.syncProblem).asGitIoFailure().err()

    /** Only while holding [syncing]. */
    private suspend fun sync(
        begun: CoroutineContext,
        run: suspend () -> Outcome<SyncResult, SyncError>,
    ): Outcome<SyncResult, SyncError> {
        store.syncBegun = begun
        return refreshingAfter(run)
    }

    /** From the caller, if that has begun something already. */
    private suspend fun begun(): CoroutineContext = currentCoroutineContext()[BegunAt] ?: card.begin()

    /**
     * Runs [block], and then refreshes the store unless it is certain that nothing was pulled. An error, a conflict or
     * a cancellation doesn't tell. No later sync would, so this is done even when cancelled.
     */
    private suspend fun <T : Outcome<SyncResult, SyncError>?> refreshingAfter(block: suspend () -> T): T {
        var mayHavePulled = true
        // The files get that change at the start of a sync, whatever is pulled.
        val [before, hadNote] = synchronized(noting) { changes.value to (changeNote.value != null) }
        try {
            return block().also {
                mayHavePulled = hadNote || it.mayHavePulled()
                if (it is Outcome.Ok<*>) forgetNote(before)
            }
        } finally {
            if (mayHavePulled) {
                // What can't be read now is as it was, and the sync itself went as it did.
                withContext(NonCancellable) { val _ = store.refresh() }
            }
        }
    }

    /** The files have what the first [before] changes made. A [changeNote] about one that was made since stays. */
    private fun forgetNote(before: Int) = synchronized(noting) {
        if (changes.value == before) mutableChangeNote.value = null
    }

    /** Null is for a sync that wasn't due. */
    private fun Outcome<SyncResult, SyncError>?.mayHavePulled(): Boolean = when (this) {
        null -> false
        is Outcome.Err -> true
        is Outcome.Ok -> when (val result = value) {
            is SyncResult.Synced -> result.pulled > 0
            is SyncResult.Conflicted -> true
        }
    }
}

/** Whether a change was made. A [GitIoFailure] means that only the files don't have it yet, see [PassService]. */
internal fun Outcome<Unit, *>.isRecorded(): Boolean = when (this) {
    is Outcome.Ok -> true
    is Outcome.Err -> error is GitIoFailure
}

/**
 * Saves [identity] as the card to log in with. When it is another than before, the cached PIN is forgotten, since the
 * new card would count it as a failed attempt.
 *
 * Doesn't suspend, so that a cancellation can't leave the new card with the PIN of the old one.
 */
internal fun chooseCard(
    identity: CardSshIdentity,
    settings: SettingsFile,
    card: CardAccess,
): Outcome<Unit, AppFileUnusable> {
    val line = identity.toLine()
    val isAnother = settings.current.value.cardIdentity != line
    settings.update { it.copy(cardIdentity = line) }.ifError { return it.err() }
    if (isAnother) card.clearPin()
    return Unit.ok()
}

/** For a sync or setup, which have no errors of their own for a store that isn't a clone. The reason is kept. */
internal fun OpenError.asGitIoFailure(): GitIoFailure = when (this) {
    is GitIoFailure -> this
    is NotAClone -> GitIoFailure(OPEN, detail)
    is UnsupportedRemote -> GitIoFailure(OPEN, reason)
}

private const val OPEN = "open the store"
private const val ENTRY_SUFFIX = ".gpg"

/** With this as the oldest that a sync may be, none is recent enough, not even one from this moment. */
private val ANY_AGE = (-1).seconds
