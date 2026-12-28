package no.rosbach.pass.app.browse

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.copy.Copied
import no.rosbach.pass.app.copy.EntryCopier
import no.rosbach.pass.app.copy.EntryField
import no.rosbach.pass.app.delayEvenAsleep
import no.rosbach.pass.app.quick.EntryTask
import no.rosbach.pass.app.quick.EntryTasks
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.quick.SearchAnswer
import no.rosbach.pass.app.quick.SearchRequest
import no.rosbach.pass.app.quick.answerLatest
import no.rosbach.pass.app.store.ConfirmedChanges
import no.rosbach.pass.app.store.StoreSession
import no.rosbach.pass.app.store.StoreSync
import no.rosbach.pass.app.store.isRecorded
import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.EntryVersion
import no.rosbach.pass.core.OpenedEntry
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.ClipboardBusy
import no.rosbach.pass.core.errors.DeleteEntryError
import no.rosbach.pass.core.errors.MoveEntryError
import no.rosbach.pass.core.errors.StoreAccessError
import no.rosbach.pass.core.fromInput
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.map
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.search.SearchHit
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds

/**
 * The entries in the main window, and the one that is selected there. The functions return at once, and can be called
 * from any thread.
 *
 * Nothing is decrypted until [unlock], or [copy]. The decrypted entry belongs to this class, which clears it when
 * another entry is selected, on [hide], when something fails, when a sync has changed or deleted its file, and after 60
 * seconds, which also pass while the computer sleeps. What was going on for it is stopped then, and shows nothing
 * afterwards.
 *
 * The selected entry can also be renamed and deleted, once the user has answered the question in [changing].
 *
 * Everything runs in [scope]. Cancel and join it before closing [store], which also clears the entry.
 *
 * ## String exposure
 *
 * The lines of an [Entry] after the password are `String`s, which clearing it doesn't wipe.
 */
class Browser(
    private val store: StoreSession,
    private val sync: StoreSync,
    private val copier: EntryCopier,
    private val card: CardAccess,
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.System,
) {
    /** Guards everything below. */
    private val lock = Any()
    private val request = MutableStateFlow(SearchRequest("", store.listing.value.names, profile = null))
    private var answer: SearchAnswer? = null
    private var selected: EntryName? = null

    /** The decrypted entry of [selected], and what clears it in time. */
    private var opened: OpenedEntry? = null
    private val entry: Entry? get() = opened?.entry
    private var clearing: Job? = null

    /** When the question in [changing] is whether to delete: the version that it is about. */
    private var deleting: Deferred<Outcome<EntryVersion, StoreAccessError>>? = null

    /** The change that goes on, also when [changing] doesn't show it any more. */
    private var goingOn: ChangeState? = null

    /** The one in [goingOn]. When it ends, [failedChange] and [changing] have what came of it. */
    internal val confirmed = ConfirmedChanges()
    private val mutableChanging = MutableStateFlow<ChangeState?>(null)

    /** What the user is asked about the selected entry, or null. It stays while that is done, and when it failed. */
    val changing: StateFlow<ChangeState?> = mutableChanging.asStateFlow()
    private val mutableFailedChange = MutableStateFlow<ChangeState?>(null)

    /**
     * What the user said yes to, but failed, when that isn't shown in [changing] any more. It stays until
     * [dismissFailure], or until another change to the store works.
     */
    val failedChange: StateFlow<ChangeState?> = mutableFailedChange.asStateFlow()

    /** The last change that failed, as [changing] shows it, and how many had been made to the store by then. */
    private var lastFailure: ChangeState? = null
    private var changesBeforeFailure = 0
    private val tasks: EntryTasks = EntryTasks(copier, card, scope, lock, onChange = ::update)

    private val mutableState = MutableStateFlow(currentState())
    val state: StateFlow<BrowserState> = mutableState.asStateFlow()

    // Never full, so that telling about a copy neither waits for a slow collector nor can be cancelled.
    private val mutableCopied = MutableSharedFlow<Copied>(extraBufferCapacity = Int.MAX_VALUE)

    /** Emits when something was copied. */
    val copied: SharedFlow<Copied> = mutableCopied.asSharedFlow()

    init {
        scope.launch {
            merge(card.prompt, card.wanted, copier.waitingFor, card.busySince, card.pinCached).collect { update() }
        }
        scope.launch {
            // Sorted by name, since the user looks for them by eye here.
            answerLatest(request, score = { 0.0 }) { newest ->
                synchronized(lock) {
                    if (newest.request === request.value) answer = newest
                    update()
                }
            }
        }
        scope.launch { store.listing.collect { follow() } }
        scope.launch { store.refreshes.collect { hideIfChanged() } }
        scope.launch {
            sync.changes.collect { count ->
                synchronized(lock) { if (count > changesBeforeFailure) mutableFailedChange.value = null }
            }
        }
    }

    /** Only while holding [lock]. */
    private fun currentState() =
        BrowserState(answer?.hits.orEmpty(), answer?.profile, selected, entry, tasks.phase)

    /** Everything that [state] is made of is read while holding [lock], so the last to write it has the newest. */
    private fun update() = synchronized(lock) {
        tasks.followCard()
        mutableState.value = currentState()
    }

    /** What a sync has deleted is no longer selected. What is being renamed gets its new name selected later. */
    private fun follow(): Unit = synchronized(lock) {
        // What is there now, as the selected entry may be newer than what this was called for.
        val names = store.listing.value.names
        val now = request.value
        if (names != now.names) request.value = SearchRequest(now.query, names, now.profile)
        val name = selected ?: return
        if (name !in names && name != goingOn?.name) change(selected = null)
    }

    /** Clears the decrypted entry if its file is another one by now, such as after a sync. */
    private suspend fun hideIfChanged() {
        val [name, shown] = synchronized(lock) { (selected ?: return) to (opened ?: return) }
        val isAsShown = withContext(Dispatchers.IO) {
            store.passwords.versionOf(name).map { it == shown.version }.ifError { false }
        }
        synchronized(lock) {
            if (opened !== shown || isAsShown) return
            clear()
            update()
        }
    }

    /** Limits the hits to those that match [query]. The selected entry stays selected, whether or not it does. */
    fun search(query: String): Unit = synchronized(lock) {
        val now = request.value
        if (query != now.query) request.value = SearchRequest(query, now.names, now.profile)
    }

    /** Limits the hits to those in the profile [name]. Null shows those of all profiles. */
    fun showProfile(name: String?): Unit = synchronized(lock) {
        val now = request.value
        if (name != now.profile) request.value = SearchRequest(now.query, now.names, name)
    }

    /** Selects an entry, without decrypting it, or none. Does nothing when it is selected already. */
    fun select(name: EntryName?): Unit = synchronized(lock) {
        if (name != selected) change(selected = name)
    }

    /**
     * Decrypts the selected entry, and shows it. It waits for the card, and asks for the PIN, as a copy does: see
     * [EntryCopier.copy], and [EntryTasks] for the PIN. Does nothing while something else goes on.
     */
    fun unlock(): Unit = synchronized(lock) {
        val name = selected ?: return
        if (entry == null && canStart()) tasks.start(Unlock(name))
    }

    /**
     * Copies [field] of the selected entry. When that is unlocked, it needs no card, and is done on return. Does
     * nothing while something else goes on.
     */
    fun copy(field: EntryField): Unit = synchronized(lock) {
        val name = selected ?: return
        if (!canStart()) return
        val task = Copy(name, field)
        val opened = entry ?: return tasks.start(task)
        tasks.forgetFailure()
        task.copied = copier.copyFrom(opened, name, field).ifError { error ->
            clear()
            tasks.failed(task, error)
            return
        }
        task.onSuccess()
    }

    /**
     * Shows that [copy] failed after all, as another program took the clipboard before others could get the text. The
     * entry is locked then, as after any failed copy. While something else goes on, this does nothing.
     */
    fun notDelivered(copy: Copied): Unit = synchronized(lock) {
        val name = copy.entry ?: return
        if (!tasks.isIdle) return
        clear()
        tasks.failed(Copy(name, copy.field), ClipboardBusy)
    }

    private fun canStart() = tasks.isIdle && !tasks.isAskedElsewhere

    private inner class Unlock(override val entry: EntryName) : EntryTask {
        override suspend fun run() = copier.open(entry) { opened ->
            // It may have been stopped after the last look at that.
            synchronized(lock) { if (tasks.isRunning(this)) show(opened) else opened.entry.clear() }
        }
    }

    private inner class Copy(override val entry: EntryName, val field: EntryField) : EntryTask {
        var copied: Copied? = null
        override suspend fun run() = copier.copy(entry, field).map { copied = it }
        override fun onSuccess() = check(mutableCopied.tryEmit(checkNotNull(copied)))
    }

    /** Only while holding [lock]. */
    private fun show(opened: OpenedEntry) {
        this.opened = opened
        val clearing = scope.launch(start = CoroutineStart.UNDISPATCHED) { clock.delayEvenAsleep(SHOWN_FOR) }
        this.clearing = clearing
        // Also when the scope is cancelled, even before that has begun.
        val _ = clearing.invokeOnCompletion {
            synchronized(lock) {
                if (this.opened !== opened) return@synchronized
                clear()
                update()
            }
        }
        update()
        // A sync may have changed it while it was being decrypted.
        val _ = scope.launch { hideIfChanged() }
    }

    /** Clears the decrypted entry. Call [update] afterwards. Only while holding [lock]. */
    private fun clear() {
        val cleared = entry ?: return
        opened = null
        clearing?.cancel()
        clearing = null
        // First, so that nobody finds a password there that is wiped.
        update()
        cleared.clear()
    }

    /**
     * Gives the unlocked entry, with its name, to the caller, who clears it. It is locked here afterwards. Null when
     * none is unlocked, or while it is being renamed or deleted.
     */
    fun takeForEditing(): Pair<EntryName, OpenedEntry>? = synchronized(lock) {
        val name = selected ?: return null
        val taken = opened ?: return null
        if (goingOn != null) return null
        opened = null
        clearing?.cancel()
        clearing = null
        leaveQuestion()
        update()
        name to taken
    }

    /** Asks for another name for the selected entry. Does nothing while another change goes on. */
    fun askRename(): Unit = synchronized(lock) {
        val name = selected ?: return
        if (goingOn != null) return
        cancelChange()
        mutableChanging.value = ChangeState.Renaming(name, isBusy = false, error = null)
    }

    /**
     * Renames the entry to what the user typed, and selects it by its new name. The name that it has is no change, and
     * ends the question.
     */
    fun confirmRename(to: String): Unit = synchronized(lock) {
        val asked = mutableChanging.value as? ChangeState.Renaming ?: return
        if (goingOn != null) return
        // Before it is read as a name: that would give another one when this is stored in another form.
        if (to == asked.name.path) return cancelChange()
        val target = EntryName.fromInput(to, store.listing.value.names).ifError {
            mutableChanging.value = asked.copy(error = it)
            return
        }
        if (target == asked.name) return cancelChange()
        val busy = asked.copy(isBusy = true, error = null)
        carryOut(busy, { sync.move(asked.name, target) }, { busy.copy(isBusy = false, error = it) }) { target }
    }

    /**
     * Asks whether to delete the selected entry, as it is now, or as it is shown when it is unlocked. Does nothing
     * while another change goes on.
     */
    fun askDelete(): Unit = synchronized(lock) {
        val name = selected ?: return
        if (goingOn != null) return
        cancelChange()
        val shown = opened?.version
        deleting = if (shown != null) CompletableDeferred(shown.ok())
        else scope.async(Dispatchers.IO) { store.passwords.versionOf(name) }
        mutableChanging.value = ChangeState.Deleting(name, isBusy = false, error = null)
    }

    /** Deletes the entry, if it still is the version that [askDelete] was about. */
    fun confirmDelete(): Unit = synchronized(lock) {
        val asked = mutableChanging.value as? ChangeState.Deleting ?: return
        val version = deleting ?: return
        if (goingOn != null) return
        val busy = asked.copy(isBusy = true, error = null)
        carryOut<DeleteEntryError>(
            busy,
            { sync.delete(asked.name, version.await().ifError { return@carryOut it.err() }) },
            { busy.copy(isBusy = false, error = it) },
        ) { null }
    }

    /** Waits until it is known what the question whether to delete is about, for tests. */
    internal suspend fun awaitVersion() {
        val _ = synchronized(lock) { deleting }?.await()
    }

    /**
     * Makes the change that [busy] is about with [make], one of [sync], and then syncs it. [failed] is what to
     * show after an error, and [selectedAfter] is the entry to select afterwards. Only while holding [lock].
     */
    private fun <E : Any> carryOut(
        busy: ChangeState,
        make: suspend () -> Outcome<Unit, E>,
        failed: (E) -> ChangeState,
        selectedAfter: () -> EntryName?,
    ) {
        goingOn = busy
        mutableChanging.value = busy
        val result = confirmed.begin()
        val job = scope.launch {
            val outcome = make()
            synchronized(lock) {
                goingOn = null
                // When it isn't, the user has left the question.
                val isShown = mutableChanging.value === busy
                if (outcome.isRecorded()) {
                    if (isShown) cancelChange()
                    if (selected == busy.name) {
                        // The files may not have the change yet.
                        val names = store.listing.value.names
                        change(listOf(selectedAfter(), busy.name).firstOrNull { it != null && it in names })
                    }
                } else {
                    lastFailure = (outcome as? Outcome.Err)?.let { failed(it.error) }
                    changesBeforeFailure = sync.changes.value
                    if (isShown) mutableChanging.value = lastFailure else mutableFailedChange.value = lastFailure
                }
                // What a sync deleted meanwhile.
                follow()
            }
            val _ = result.complete(outcome.isRecorded())
            if (outcome.isRecorded()) sync.afterChange()
        }
        // Also when it was cancelled, or failed in a way that nobody expected.
        val _ = job.invokeOnCompletion {
            synchronized(lock) {
                if (goingOn !== busy) return@synchronized
                goingOn = null
                if (mutableChanging.value === busy) cancelChange()
                follow()
            }
            val _ = result.complete(false)
        }
    }

    /**
     * Ends the question in [changing]. What the user has said yes to already is done all the same, and [failedChange]
     * tells if it fails. An error that the question shows is gone, as the user has read it.
     */
    fun cancelChange(): Unit = synchronized(lock) {
        deleting = null
        mutableChanging.value = null
    }

    /**
     * As [cancelChange], for when the user goes elsewhere, and may not have seen that the change failed. A name that
     * couldn't be used isn't a change that failed. Only while holding [lock].
     */
    private fun leaveQuestion() {
        val shown = mutableChanging.value
        if (shown != null && shown === lastFailure && sync.changes.value == changesBeforeFailure) {
            mutableFailedChange.value = shown
        }
        cancelChange()
    }

    /** The user has read [failedChange]. */
    fun dismissFailure(): Unit = synchronized(lock) { mutableFailedChange.value = null }

    /** Only while holding [lock]. */
    private fun change(selected: EntryName?) {
        hide()
        this.selected = selected
        update()
    }

    /**
     * Clears the decrypted entry, and stops what goes on. For when the window is closed or minimised: what the user
     * can't see should neither ask for a PIN nor copy anything. The entry stays selected. A question in [changing]
     * ends, but what the user has said yes to goes on, and [failedChange] tells if it failed.
     */
    fun hide(): Unit = synchronized(lock) {
        leaveQuestion()
        clear()
        tasks.stop()
        tasks.forgetFailure()
    }

    /**
     * Stops what is going on and returns true, or returns false when there is nothing to stop. That is a PIN prompt,
     * whoever it is for, unlocking or copying, or an error that is showing. A decrypted entry stays.
     */
    fun back(): Boolean = synchronized(lock) { tasks.back(state.value.phase) }

    private companion object {
        val SHOWN_FOR = 60.seconds
    }
}

/** A change to the entry [name]: a question to the user, or while [isBusy], what they said yes to. */
sealed interface ChangeState {
    val name: EntryName
    val isBusy: Boolean

    /** [error] is why the last answer couldn't be used. Another one can be given. */
    data class Renaming(
        override val name: EntryName,
        override val isBusy: Boolean,
        val error: MoveEntryError?,
    ) : ChangeState

    /** [error] is why it wasn't deleted. */
    data class Deleting(
        override val name: EntryName,
        override val isBusy: Boolean,
        val error: DeleteEntryError?,
    ) : ChangeState
}

/**
 * [hits] are sorted by name, or best first when something is searched for, and [profile] is the one that they are
 * limited to, or null for all. [selected] needn't be among them. [entry] is there only while unlocked. In [phase],
 * [QuickPhase.Searching] is when nothing goes on.
 */
data class BrowserState(
    val hits: List<SearchHit>,
    val profile: String?,
    val selected: EntryName?,
    val entry: Entry?,
    val phase: QuickPhase,
)
