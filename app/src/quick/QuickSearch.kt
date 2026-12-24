package no.rosbach.pass.app.quick

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import no.rosbach.pass.app.SettingsFile
import no.rosbach.pass.app.UsageFile
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.card.PinPrompt
import no.rosbach.pass.app.copy.EntryCopier
import no.rosbach.pass.app.copy.EntryField
import no.rosbach.pass.app.store.KeyWarning
import no.rosbach.pass.app.store.StoreSession
import no.rosbach.pass.app.store.StoreSync
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.CardIoError
import no.rosbach.pass.core.errors.CopyError
import no.rosbach.pass.core.errors.FieldMissing
import no.rosbach.pass.core.errors.OpenError
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.search.EntrySearch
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
    /** Guards every change of [own] and [copying]. */
    private val lock = Any()
    private val own = MutableStateFlow(
        Own(Request("", store.listing.value.names, settings.current.value.activeProfile)),
    )

    /** The copy that [Own.isCopying] is about. One that was replaced here changes nothing any more. */
    private var copying: Job? = null

    private val mutableState = MutableStateFlow(currentState())

    /** Follows at once when a function here is called, so that a popup that is shown again never has an old search. */
    val state: StateFlow<QuickState> = mutableState.asStateFlow()

    private val mutableOpenings = MutableStateFlow(0)

    /** How many times this was [opened]. When it changes, whoever shows the query must empty it. */
    val openings: StateFlow<Int> = mutableOpenings.asStateFlow()

    // Never full, so that telling about a copy neither waits for a slow collector nor can be cancelled.
    private val mutableCopied = MutableSharedFlow<EntryName>(extraBufferCapacity = Int.MAX_VALUE)

    /** Emits when an entry was copied and the popup should close. */
    val copied: SharedFlow<EntryName> = mutableCopied.asSharedFlow()

    /** Whether the PIN is remembered. */
    val pinCached: StateFlow<Boolean> get() = card.pinCached

    /** How the sync is going, or null when [syncProblem] says why the store can't be synced. */
    val syncState: StateFlow<SyncState>? get() = store.sync?.state
    val syncProblem: OpenError? get() = store.syncProblem

    init {
        scope.launch {
            merge(card.prompt, copier.waitingFor, card.busySince, store.keyWarnings).collect { change { it } }
        }
        scope.launch {
            own.map { it.request }.distinctUntilChanged { old, new -> old === new }.collectLatest { request ->
                val answer = withContext(Dispatchers.Default) { answer(request) }
                change { if (it.request === request) it.answered(answer) else it }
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
        val prompt = card.prompt.value
        val phase = when {
            prompt != null -> QuickPhase.Pin(prompt)
            own.isCopying ->
                copier.waitingFor.value?.let(QuickPhase::WaitingForCard) ?: QuickPhase.Working(card.busySince.value)
            own.failure != null -> QuickPhase.Failed(own.failure.error)
            else -> QuickPhase.Searching
        }
        val answer = own.answer
        return QuickState(
            answer?.hits.orEmpty(), own.selectedIndex, answer?.profile, phase, store.keyWarnings.value,
        )
    }

    private fun answer(request: Request): Answer {
        val inProfile = request.names.filter { it.profile == request.profile }
        val isAll = request.profile == null || inProfile.isEmpty()
        val hits = EntrySearch.search(request.query, if (isAll) request.names else inProfile, usage::score)
        return Answer(request, request.profile.takeUnless { isAll }, hits)
    }

    /** Everything that [state] is made of is read while holding [lock], so the last to write it has the newest. */
    private fun change(block: (Own) -> Own) = synchronized(lock) {
        own.value = block(own.value)
        mutableState.value = currentState()
    }

    /**
     * Forgets the last search, lists the entries again, and syncs in the background.
     *
     * The popup may have been open all along, or hidden while something went on. A PIN prompt then stays, with what it
     * is for, since the user may be typing in it. Anything else that went on is stopped: whoever opens the popup wants
     * to search, and should not get a copy that they have forgotten about.
     */
    fun opened() {
        synchronized(lock) {
            if (card.prompt.value == null) stopCopying()
            change { Own(Request("", store.listing.value.names, it.request.profile), isCopying = it.isCopying) }
            mutableOpenings.value++
        }
        // When the store can't be listed, what is known is still there.
        scope.launch { val _ = store.refresh() }
        scope.launch { sync.inBackground() }
    }

    /**
     * Searches for [query], and selects the best hit. The same query as before changes nothing. Another one also stops
     * a copy that is going on, and forgets the last error.
     */
    fun search(query: String): Unit = synchronized(lock) {
        if (query == own.value.request.query) return
        stopCopying()
        change { it.searching(Request(query, it.request.names, it.request.profile)) }
    }

    /** Moves the selection down [by] so many hits, and stops at the ends. */
    fun move(by: Int): Unit = synchronized(lock) {
        if (!isListShowing()) return
        change { it.moved(by).copy(failure = null) }
    }

    /** Goes from all to each profile and back to all. Which one it is, is kept in the settings. */
    fun nextProfile(): Unit = synchronized(lock) {
        if (!isListShowing()) return
        val profiles = store.profiles.value
        change {
            // One that is gone isn't found, so the first comes after it, as after all.
            val next = profiles.getOrNull(profiles.indexOf(it.request.profile) + 1)
            it.searching(Request(it.request.query, it.request.names, next))
        }
    }

    /** Whether the user can choose from the list, or sees an error in its place. */
    private fun isListShowing() = copying == null && card.prompt.value == null

    /**
     * Copies [field] of the selected entry. While the newest query is still being searched for, it waits for that. Does
     * nothing when nothing is found, or while a copy or a PIN prompt is going on.
     *
     * After an error it is about the entry that failed. [EntryField.PASSWORD], which is what Enter gives, then tries
     * the same field again, unless the entry has no such field.
     */
    fun choose(field: EntryField): Unit = synchronized(lock) {
        val failure = own.value.failure
        if (!isListShowing() || failure == null && own.value.isNothingFound) return
        val isRetry = failure != null && failure.error !is FieldMissing && field == EntryField.PASSWORD
        val job = scope.launch(start = CoroutineStart.LAZY) {
            copy(failure?.name, if (isRetry) failure.field else field, coroutineContext.job)
        }
        copying = job
        change { it.copy(isCopying = true, failure = null) }
        val _ = job.start()
    }

    /** Copies from [name], or from the entry that is selected once the search is done. */
    private suspend fun copy(name: EntryName?, field: EntryField, job: Job) {
        val chosen = name ?: own.first { it.isAnswered }.selected
        val outcome = chosen?.let { copier.copy(it, field) }
        synchronized(lock) {
            if (copying !== job) return
            copying = null
            val error = (outcome as? Outcome.Err)?.error?.takeUnless { it == PinEntryCancelled }
            change { it.copy(isCopying = false, failure = error?.let { e -> Failure(e, chosen, field) }) }
            if (chosen == null || outcome !is Outcome.Ok) return
            check(mutableCopied.tryEmit(chosen))
        }
        // On its own, so that nothing which stops a copy stops this.
        scope.launch { sync.inBackground() }
    }

    /** Only while holding [lock]. What the job does after this counts for nothing. */
    private fun stopCopying() {
        copying?.cancel()
        copying = null
        change { it.copy(isCopying = false) }
    }

    /**
     * Stops what is going on and returns true, or returns false when there is nothing to stop. That is a PIN prompt,
     * whoever it is for, a copy, or an error that is showing. The search stays as it is.
     */
    fun back(): Boolean = synchronized(lock) {
        val prompt = card.prompt.value
        if (prompt == null && copying == null && own.value.failure == null) return false
        stopCopying()
        prompt?.cancel()
        change { it.copy(failure = null) }
        true
    }

    /** Forgets the PIN, and locks the card in the background. */
    fun forgetPin() {
        card.clearPin()
    }

    /** What to search for. It is about which one, not what is in it: the same again can give another order. */
    private class Request(val query: String, val names: List<EntryName>, val profile: String?)

    /** [profile] is null when it is gone. */
    private class Answer(val request: Request, val profile: String?, val hits: List<SearchHit>)

    private data class Failure(val error: CopyError, val name: EntryName, val field: EntryField)

    /**
     * What this class itself decides about. [answer] may be to an earlier request. The selected hit is [offset] after
     * [anchor], or after the start when there is none, in the answer to [request].
     */
    private data class Own(
        val request: Request,
        val answer: Answer? = null,
        val anchor: EntryName? = null,
        val offset: Int = 0,
        val isCopying: Boolean = false,
        val failure: Failure? = null,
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

        fun searching(request: Request) = copy(request = request, anchor = null, offset = 0, failure = null)

        fun answered(answer: Answer): Own = copy(answer = answer).settled()

        fun moved(by: Int): Own {
            val moved = copy(offset = offset + by)
            if (isAnswered) return moved.settled()
            return if (anchor == null) moved.copy(offset = moved.offset.coerceAtLeast(0)) else moved
        }

        private fun settled() = copy(anchor = null, offset = selectedIndex)

        /** The selection stays on its entry, so that a sync can't put another one under the user's finger. */
        fun withNames(names: List<EntryName>): Own {
            if (names == request.names) return this
            val changed = copy(request = Request(request.query, names, request.profile))
            return if (isAnswered) changed.copy(anchor = selected, offset = 0) else changed
        }
    }
}

/**
 * What the popup shows. [selected] is an index in [hits], or 0 when there are none. [profile] is the one that [hits]
 * are limited to, or null for all. [warnings] has the most urgent first.
 */
data class QuickState(
    val hits: List<SearchHit>,
    val selected: Int,
    val profile: String?,
    val phase: QuickPhase,
    val warnings: List<KeyWarning>,
)

/** What takes the place of the list, which only shows while [Searching]. */
sealed interface QuickPhase {
    data object Searching : QuickPhase

    /** It goes on by itself when a card is connected. */
    data class WaitingForCard(val reason: CardIoError) : QuickPhase

    /** The prompt may be for something else in the app, such as a sync. */
    data class Pin(val prompt: PinPrompt) : QuickPhase

    /** [since] is when the card was last connected to, or null when it isn't in use now. */
    data class Working(val since: Instant?) : QuickPhase
    data class Failed(val error: CopyError) : QuickPhase
}
