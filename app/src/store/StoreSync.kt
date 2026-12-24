package no.rosbach.pass.app.store

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import no.rosbach.pass.app.Settings
import no.rosbach.pass.app.SettingsFile
import no.rosbach.pass.app.card.BegunAt
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.AppFileUnusable
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.NotAClone
import no.rosbach.pass.core.errors.OpenError
import no.rosbach.pass.core.errors.SyncError
import no.rosbach.pass.core.errors.UnknownHostKey
import no.rosbach.pass.core.errors.UnsupportedRemote
import no.rosbach.pass.core.errors.UseCardError
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.SyncResult
import no.rosbach.pass.core.sync.SyncService
import no.rosbach.pass.git.ssh.CardSshIdentity
import no.rosbach.pass.git.ssh.KnownHosts
import kotlin.coroutines.CoroutineContext
import kotlin.time.Duration.Companion.minutes

/**
 * Syncs [store] when the user wants it, and in the background when that disturbs nobody. How it went is in the state of
 * [StoreSession.sync]. Whatever a sync pulled is in [StoreSession.listing] when the call returns, also when the sync
 * failed or was cancelled after that.
 *
 * When the store can't be synced at all, [inBackground] does nothing, and the others change nothing and return
 * [StoreSession.syncProblem], as a [GitIoFailure].
 *
 * [knownHosts] is the one that [store] was opened with. All syncs of the store must go through here, or a background
 * one could keep another from asking for the PIN.
 *
 * Every function runs in the coroutine of its caller and leaves nothing behind when that ends. So before
 * [StoreSession.close], cancel **and join** every coroutine that calls one: a cancelled one can take a moment to end.
 */
class StoreSync(
    private val store: StoreSession,
    private val card: CardAccess,
    private val settings: SettingsFile,
    private val knownHosts: KnownHosts,
) {
    /** Held during a sync, so that [StoreSession.syncMayPrompt] is for that one only. */
    private val syncing = Mutex()

    /**
     * Syncs if it is due, a card is connected and the PIN is cached. Never asks for the PIN. It is due when the last
     * attempt, of any kind, is older than [Settings.syncAfterMinutes].
     *
     * Does nothing while another sync runs. When the PIN expires before the server wants it, this ends without a trace,
     * and the next call tries again. Any other error is in the state, as for a sync that the user asked for.
     *
     * Afterwards this also tidies the clone, which [now] and the others leave to it, since someone waits for them.
     */
    suspend fun inBackground() {
        val sync = store.sync ?: return
        // The cheapest first. Looking for a card opens it, and waits while the user is asked for the PIN.
        if (syncing.isLocked || !sync.isStale(interval()) || !card.pinCached.value) return
        card.isPresent().ifError { return }
        // Using the card has also wiped a PIN that had expired.
        if (!card.pinCached.value || !syncing.tryLock()) return
        val outcome = try {
            store.syncMayPrompt = false
            refreshingAfter { sync.syncIfStale(interval(), unattended = true) }
        } finally {
            store.syncMayPrompt = true
            syncing.unlock()
        }
        if (outcome != null) {
            // When it fails, the clone works as before, and the next sync tries again.
            val _ = store.repository?.tidy()
        }
    }

    /**
     * Syncs now, asking for the PIN if needed. Waits for a sync that is running, and then runs its own. After
     * [CardAccess.stopAsking], it doesn't ask any more, and neither do the others here.
     */
    suspend fun now(): Outcome<SyncResult, SyncError> {
        val sync = syncable().ifError { return it.err() }
        val begun = begun()
        return syncing.withLock { sync(sync, begun) }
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
            sync(sync, begun)
        }
    }

    /**
     * Uses the authentication key of the connected card from now on, and syncs. When there is no card, or it has no key
     * that can be used, nothing changes. When it is the sync that fails, the card stays chosen, also if the server
     * doesn't accept it: the user may have to add its key there first.
     *
     * When it is another card than before, the cached PIN is forgotten, and the sync asks for one. The new card would
     * count the old card's PIN as a failed attempt.
     */
    suspend fun useConnectedCard(): Outcome<SyncResult, UseCardError> {
        val sync = syncable().ifError { return it.err() }
        val begun = begun()
        return syncing.withLock {
            val identity = CardSshIdentity.read(card.session).ifError { return it.err() }
            withContext(Dispatchers.IO) { chooseCard(identity, settings, card) }.ifError { return it.err() }
            sync(sync, begun)
        }
    }

    private fun interval() = settings.current.value.syncAfterMinutes.minutes

    private fun syncable(): Outcome<SyncService, GitIoFailure> =
        store.sync?.let { Outcome.Ok(it) } ?: checkNotNull(store.syncProblem).asGitIoFailure().err()

    /** Only while holding [syncing]. */
    private suspend fun sync(sync: SyncService, begun: CoroutineContext): Outcome<SyncResult, SyncError> {
        store.syncBegun = begun
        return refreshingAfter { sync.sync() }
    }

    /** From the caller, if that has begun something already. */
    private suspend fun begun(): CoroutineContext = currentCoroutineContext()[BegunAt] ?: card.begin()

    /**
     * Runs [block], and then refreshes the store unless it is certain that nothing was pulled. An error, a conflict or
     * a cancellation doesn't tell. No later sync would, so this is done even when cancelled.
     */
    private suspend fun <T : Outcome<SyncResult, SyncError>?> refreshingAfter(block: suspend () -> T): T {
        var mayHavePulled = true
        try {
            return block().also { mayHavePulled = it.mayHavePulled() }
        } finally {
            if (mayHavePulled) {
                // What can't be read now is as it was, and the sync itself went as it did.
                withContext(NonCancellable) { val _ = store.refresh() }
            }
        }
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
