package no.rosbach.pass.app.quick

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import no.rosbach.pass.app.SettingsFile
import no.rosbach.pass.app.UsageFile
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.card.PinPrompt
import no.rosbach.pass.app.copy.Copied
import no.rosbach.pass.app.copy.EntryCopier
import no.rosbach.pass.app.copy.EntryField
import no.rosbach.pass.app.store.KeyWarning
import no.rosbach.pass.app.store.StoreSession
import no.rosbach.pass.app.store.StoreSync
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.CardIoError
import no.rosbach.pass.core.errors.ClipboardBusy
import no.rosbach.pass.core.errors.CopyError
import no.rosbach.pass.core.errors.FieldMissing
import no.rosbach.pass.core.errors.OpenError
import no.rosbach.pass.core.map
import no.rosbach.pass.core.search.SearchHit
import no.rosbach.pass.core.search.profile
import no.rosbach.pass.core.sync.SyncState
import kotlin.time.Instant

/**
 * The state of the popup, which outlives its window. The functions return at once, and can be called from any thread.
 *
 * The search runs in the background, and [state] keeps the hits of an earlier query until it is done. But [move] and
 * [choose] are always about the newest query.
 *
 * Everything runs in [scope]. Cancel and join it before closing [store], see [StoreSync].
 */
class QuickSearch(
    private val store: StoreSession,
    private val sync: StoreSync,
    private val copier: EntryCopier,
    private val card: CardAccess,
    private val usage: UsageFile,
    private val settings: SettingsFile,
    private val scope: CoroutineScope,
) {
    /** Guards every change of [own] and [copies]. */
    private val lock = Any()
    private val own = MutableStateFlow(
        Own(SearchRequest("", store.listing.value.names, settings.current.value.activeProfile)),
    )

    /** The copy that is going on, or how the last one failed. */
    private val copies: EntryTasks = EntryTasks(copier, card, scope, lock, onChange = { change { it } })

    private val mutableState = MutableStateFlow(currentState())

    /** Follows at once when a function here is called, so that a popup that is shown again never has an old search. */
    val state: StateFlow<QuickState> = mutableState.asStateFlow()

    private val mutableOpenings = MutableStateFlow(0)

    /** How many times this was [opened]. When it changes, whoever shows the query must empty it. */
    val openings: StateFlow<Int> = mutableOpenings.asStateFlow()

    // Never full, so that telling about a copy neither waits for a slow collector nor can be cancelled.
    private val mutableCopied = MutableSharedFlow<QuickCopy>(extraBufferCapacity = Int.MAX_VALUE)

    /** Emits when an entry was copied and the popup should close, unless it was [opened] again since. */
    val copied: SharedFlow<QuickCopy> = mutableCopied.asSharedFlow()

    /** Whether the PIN is remembered. */
    val pinCached: StateFlow<Boolean> get() = card.pinCached

    /** How the sync is going, or null when [syncProblem] says why the store can't be synced. */
    val syncState: StateFlow<SyncState>? get() = store.sync?.state
    val syncProblem: OpenError? get() = store.syncProblem

    init {
        scope.launch {
            merge(card.prompt, card.wanted, copier.waitingFor, card.busySince, card.pinCached, store.keyWarnings)
                .collect { change { it } }
        }
        scope.launch {
            answerLatest(own.map { it.request }, usage::score) { answer ->
                change { if (it.request === answer.request) it.answered(answer) else it }
            }
        }
        scope.launch { store.listing.collect { listing -> change { it.withNames(listing.names) } } }
        scope.launch {
            own.map { it.request.profile }.distinctUntilChanged().collect { profile ->
                if (settings.current.value.activeProfile == profile) return@collect
                // When it can't be saved, it still counts until the app stops.
                withContext(Dispatchers.IO) { val _ = settings.update { it.copy(activeProfile = profile) } }
            }
        }
    }

    /** Only while holding [lock]. */
    private fun currentState(): QuickState {
        val own = own.value
        val answer = own.answer
        return QuickState(
            answer?.hits.orEmpty(), own.selectedIndex, answer?.profile, copies.phase, store.keyWarnings.value,
            own.outdated,
        )
    }

    /** Everything that [state] is made of is read while holding [lock], so the last to write it has the newest. */
    private fun change(block: (Own) -> Own) = synchronized(lock) {
        own.value = block(own.value)
        copies.followCard()
        mutableState.value = currentState()
    }

    /**
     * Forgets the last search, lists the entries again, and syncs in the background.
     *
     * The popup may have been open all along, or hidden while something went on. A PIN prompt that shows then stays,
     * with the copy that it is for, since the user may be typing in it. Anything else that went on is stopped: whoever
     * opens the popup wants to search, and should not get a copy that they have forgotten about. So is a copy whose
     * entry is still being searched for, since that search is gone.
     */
    fun opened() {
        synchronized(lock) {
            val isKept = state.value.phase is QuickPhase.Pin && !copies.isSearching
            change { Own(SearchRequest("", store.listing.value.names, it.request.profile)) }
            if (!isKept) copies.stop()
            // One that waits for another PIN is only there while that is asked for.
            if (copies.isIdle) copies.forgetFailure()
            mutableOpenings.value++
        }
        // When the store can't be listed, what is known is still there.
        scope.launch { val _ = store.refresh() }
        scope.launch { sync.inBackground() }
    }

    /**
     * Searches for [query], and selects the best hit. The same query as before changes nothing. Does nothing during a
     * copy, or until the user has gone back from an error: what is typed then may be the rest of a PIN.
     */
    fun search(query: String): Unit = synchronized(lock) {
        if (query == own.value.request.query || !copies.isIdle || copies.failure != null) return
        change { it.searching(SearchRequest(query, it.request.names, it.request.profile)) }
    }

    /** Moves the selection down [by] so many hits, and stops at the ends. */
    fun move(by: Int): Unit = synchronized(lock) {
        if (!isListShowing()) return
        copies.forgetFailure()
        change { it.moved(by) }
    }

    /** Goes from all to each profile and back to all. Which one it is, is kept in the settings. */
    fun nextProfile(): Unit = synchronized(lock) {
        if (!isListShowing()) return
        val profiles = store.profiles.value
        copies.forgetFailure()
        change {
            // One that is gone isn't found, so the first comes after it, as after all.
            val next = profiles.getOrNull(profiles.indexOf(it.request.profile) + 1)
            it.searching(SearchRequest(it.request.query, it.request.names, next))
        }
    }

    /** Whether the user can choose from the list, or sees an error in its place. */
    private fun isListShowing() = copies.isIdle && !copies.isAskedElsewhere

    /**
     * Copies [field] of the selected entry, also when a sync has just deleted that, which is an error then. While the
     * newest query is still being searched for, it waits for that. Does nothing when nothing is found, or while a copy
     * or a PIN prompt is going on.
     *
     * When no PIN is remembered, it asks for that at once, without waiting for the card, and the PIN is kept until the
     * card is ready. It is only ever used for this copy, and wiped if that ends without it. When there is no card, it
     * is wiped too, and asked for again once there is one.
     *
     * After an error it is about the entry that failed. [EntryField.PASSWORD], which is what Enter gives, then tries
     * the same field again, unless the entry has no such field. After a wrong PIN, only another PIN tries again, by
     * answering the prompt, until a PIN is remembered. Nothing does when the PIN is blocked.
     */
    fun choose(field: EntryField): Unit = synchronized(lock) {
        val failure = copies.failure
        if (!isListShowing() || failure == null && own.value.isNothingFound || failure?.isPinBlocked == true) return
        val failed = failure?.task as Copy?
        val isRetry = failed != null && failure.error !is FieldMissing && field == EntryField.PASSWORD
        val entry = if (failed != null) failed.entry else own.value.chosen
        change { it.copy(outdated = null) }
        copies.start(Copy(entry, if (isRetry) failed.field else field))
    }

    /** Selects [name] and copies its password, as for a click on it. Only does something while the list shows. */
    fun choose(name: EntryName): Unit = synchronized(lock) {
        if (!isListShowing() || copies.failure != null) return
        change { it.selecting(name) }
        copies.start(Copy(name, EntryField.PASSWORD))
    }

    /** Copies from [entry], or when that is null, from the one that is selected once the newest query is answered. */
    private inner class Copy(entry: EntryName?, val field: EntryField) : EntryTask {
        @Volatile
        override var entry: EntryName? = entry
            private set
        private var copied: Copied? = null
        private var mayBeOld = false

        override suspend fun run(): Outcome<Unit, CopyError>? {
            val name = entry ?: own.first { it.isAnswered }.selected ?: return null
            change {
                entry = name
                it
            }
            // Before, as the file may get the change once it was read, and after, as the change may be newer than this.
            val wasWaiting = sync.isWaiting(name)
            return copier.copy(name, field).map {
                copied = it
                mayBeOld = wasWaiting || sync.isWaiting(name)
            }
        }

        override fun onSuccess() {
            if (mayBeOld) change { it.copy(outdated = entry) }
            check(mutableCopied.tryEmit(QuickCopy(checkNotNull(copied), mutableOpenings.value, mayBeOld)))
            // On its own, so that nothing which stops a copy stops this.
            scope.launch { sync.inBackground() }
        }
    }

    /**
     * Shows that [copy] failed after all, as another program took the clipboard before others could get the text. It
     * can be tried again like any other. During another copy this does nothing, since that takes its place.
     */
    fun notDelivered(copy: QuickCopy): Unit = synchronized(lock) {
        if (copies.isIdle) copies.failed(Copy(copy.entry, copy.copied.field), ClipboardBusy)
    }

    /**
     * Stops what is going on and returns true, or returns false when there is nothing to stop. That is a PIN prompt,
     * whoever it is for, a copy, or an error that is showing. The search stays as it is.
     */
    fun back(): Boolean = synchronized(lock) { copies.back(state.value.phase) }

    /** Stops a copy that is going on, with its PIN prompt, and forgets an error. The search stays as it is. */
    fun stop(): Unit = synchronized(lock) {
        copies.stop()
        copies.forgetFailure()
    }

    /** Forgets the PIN, and locks the card in the background. */
    fun forgetPin() {
        card.clearPin()
    }

    /**
     * What this class itself decides about. [answer] may be to an earlier request. The selected hit is [offset] after
     * [anchor], or after the start when there is none, in the answer to [request].
     */
    private data class Own(
        val request: SearchRequest,
        val answer: SearchAnswer? = null,
        val anchor: EntryName? = null,
        val offset: Int = 0,
        /** See [QuickState.outdated]. */
        val outdated: EntryName? = null,
    ) {
        val isAnswered: Boolean get() = answer?.request === request
        val isNothingFound: Boolean get() = isAnswered && answer?.hits.isNullOrEmpty()

        /** In the hits that there are, or 0 when there are none. */
        val selectedIndex: Int
            get() {
                val hits = answer?.hits.orEmpty()
                val start = if (anchor == null) 0 else hits.indexOfFirst { it.name == anchor }.coerceAtLeast(0)
                return (start + offset).coerceIn(0, hits.lastIndex.coerceAtLeast(0))
            }

        val selected: EntryName? get() = answer?.hits?.getOrNull(selectedIndex)?.name

        /**
         * The [selected] entry, or null when that is one for an earlier query or profile. An answer that is only
         * outdated because the entries have changed is what the user sees and chooses from.
         */
        val chosen: EntryName?
            get() = selected.takeIf {
                answer?.request?.query == request.query && answer.request.profile == request.profile
            }

        fun searching(request: SearchRequest) = copy(request = request, anchor = null, offset = 0, outdated = null)

        /** When the entry that was selected is gone, the one that comes in its place is selected. */
        fun answered(answer: SearchAnswer): Own {
            val kept = when {
                anchor == null -> this
                answer.hits.any { it.name == selected } -> copy(anchor = selected, offset = 0)
                else -> copy(anchor = null, offset = selectedIndex)
            }
            return kept.copy(answer = answer).settled()
        }

        fun moved(by: Int): Own {
            val moved = copy(offset = offset + by, outdated = null)
            if (isAnswered) return moved.settled()
            return if (anchor == null) moved.copy(offset = moved.offset.coerceAtLeast(0)) else moved
        }

        /** Keeps the selection when [name] is only among the hits of an earlier query. */
        fun selecting(name: EntryName): Own {
            val index = answer?.hits.orEmpty().indexOfFirst { it.name == name }
            val chosen = copy(outdated = null)
            return if (isAnswered && index >= 0) chosen.copy(anchor = null, offset = index) else chosen
        }

        private fun settled() = copy(anchor = null, offset = selectedIndex)

        /** The selection stays on its entry, so that a sync can't put another one under the user's finger. */
        fun withNames(names: List<EntryName>): Own {
            if (names == request.names) return this
            val changed = copy(request = SearchRequest(request.query, names, request.profile))
            return if (isAnswered) changed.copy(anchor = selected, offset = 0) else changed
        }
    }
}

/**
 * That something was [copied] when [QuickSearch.openings] was [opening]. When it [mayBeOld], [QuickState.outdated] says
 * so, and the user has to see that.
 */
data class QuickCopy(val copied: Copied, val opening: Int, val mayBeOld: Boolean = false) {
    // Only the password of a new entry can be without one.
    val entry: EntryName get() = checkNotNull(copied.entry)
}

/**
 * What the popup shows. [selected] is an index in [hits], or 0 when there are none. [profile] is the one that [hits]
 * are limited to, or null for all. [warnings] has the most urgent first. [outdated] is the entry that was copied from
 * last, if its file may not have the last change to it yet, see [StoreSync.changeNote]. That takes the place of the
 * list, until the user goes on with the search or opens the popup again.
 */
data class QuickState(
    val hits: List<SearchHit>,
    val selected: Int,
    val profile: String?,
    val phase: QuickPhase,
    val warnings: List<KeyWarning>,
    val outdated: EntryName? = null,
)

/**
 * What takes the place of the list, which only shows while [Searching]. With `isElsewhere`, the user is asked for
 * something else than what this window does, such as a sync or what another window has begun.
 */
sealed interface QuickPhase {
    data object Searching : QuickPhase

    /** It goes on by itself when a card is connected. */
    data class WaitingForCard(val reason: CardIoError) : QuickPhase

    /**
     * The prompt may show before the card is ready. It is for [entry], which may be what the other window is copying
     * from or unlocking, after [error] if there was one. [entry] is null while that is being searched for, or when it
     * is for something else in the app, which is a sync.
     */
    data class Pin(
        val prompt: PinPrompt,
        val entry: EntryName? = null,
        val error: CopyError? = null,
        val isElsewhere: Boolean = false,
    ) : QuickPhase

    /**
     * The PIN is known, and the user is to bring the card, which only a phone asks for. [lastProblem] is why the last
     * try didn't do, or null when there was none. [entry] is as in [Pin].
     */
    data class Tap(val entry: EntryName?, val lastProblem: CardIoError?, val isElsewhere: Boolean = false) : QuickPhase

    /** [since] is when the card was last connected to, or null when it isn't in use now. */
    data class Working(val since: Instant?) : QuickPhase
    data class Failed(val error: CopyError) : QuickPhase
}
