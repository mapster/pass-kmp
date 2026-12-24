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
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import no.rosbach.pass.app.SettingsFile
import no.rosbach.pass.app.UsageFile
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.card.PinPrompt
import no.rosbach.pass.app.card.PromptSource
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
import no.rosbach.pass.core.errors.PinBlocked
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.PinTooLong
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.core.search.EntrySearch
import no.rosbach.pass.core.search.SearchHit
import no.rosbach.pass.core.search.profile
import no.rosbach.pass.core.sync.SyncState
import no.rosbach.pass.crypto.pin.PinPurpose
import no.rosbach.pass.crypto.pin.PinRequest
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

    /** The copy that is going on. One that was replaced here changes nothing any more. */
    private var copying: Copying? = null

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
        val copying = copying
        val asked = copying?.prompt?.takeUnless { it.isAnswered }
        val failure = own.failure
        val elsewhere = promptElsewhere()
        val phase = when {
            // Before one from elsewhere, so that the field isn't replaced under the user's fingers.
            asked != null -> QuickPhase.Pin(asked, copying.name)
            failure?.retry?.isAnswered == false -> QuickPhase.Pin(failure.retry, failure.name, failure.error)
            elsewhere != null -> QuickPhase.Pin(elsewhere)
            copying != null ->
                copier.waitingFor.value?.let(QuickPhase::WaitingForCard) ?: QuickPhase.Working(card.busySince.value)
            failure != null -> QuickPhase.Failed(failure.error)
            else -> QuickPhase.Searching
        }
        val answer = own.answer
        return QuickState(
            answer?.hits.orEmpty(), own.selectedIndex, answer?.profile, phase, store.keyWarnings.value,
        )
    }

    /** A prompt that something else in the app waits for, such as a sync. Only while holding [lock]. */
    private fun promptElsewhere(): PinPrompt? =
        card.prompt.value?.takeUnless { it.isAnswered || it === copying?.prompt }

    private fun answer(request: Request): Answer {
        val inProfile = request.names.filter { it.profile == request.profile }
        val isAll = request.profile == null || inProfile.isEmpty()
        val hits = EntrySearch.search(request.query, if (isAll) request.names else inProfile, usage::score)
        return Answer(request, request.profile.takeUnless { isAll }, hits)
    }

    /** Everything that [state] is made of is read while holding [lock], so the last to write it has the newest. */
    private fun change(block: (Own) -> Own) = synchronized(lock) {
        own.value = block(own.value)
        copying?.let(::followCard)
        mutableState.value = currentState()
    }

    /**
     * Forgets the last search, lists the entries again, and syncs in the background.
     *
     * The popup may have been open all along, or hidden while something went on. A PIN prompt that shows then stays,
     * with the copy that it is for, since the user may be typing in it. Anything else that went on is stopped: whoever
     * opens the popup wants to search, and should not get a copy that they have forgotten about.
     */
    fun opened() {
        synchronized(lock) {
            val isAsking = state.value.phase is QuickPhase.Pin
            if (!isAsking) stopCopying()
            change {
                val failure = it.failure?.takeIf { failure -> isAsking && failure.retry != null }
                Own(Request("", store.listing.value.names, it.request.profile), failure = failure)
            }
            mutableOpenings.value++
        }
        // When the store can't be listed, what is known is still there.
        scope.launch { val _ = store.refresh() }
        scope.launch { sync.inBackground() }
    }

    /**
     * Searches for [query], and selects the best hit. The same query as before changes nothing. Another one also
     * forgets the last error. Does nothing while a copy goes on, or after a wrong PIN: what is typed then isn't a
     * query.
     */
    fun search(query: String): Unit = synchronized(lock) {
        if (query == own.value.request.query || copying != null || own.value.failure?.retry != null) return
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
    private fun isListShowing() =
        copying == null && own.value.failure?.retry == null && promptElsewhere() == null

    /**
     * Copies [field] of the selected entry. While the newest query is still being searched for, it waits for that. Does
     * nothing when nothing is found, or while a copy or a PIN prompt is going on.
     *
     * When no PIN is remembered, it asks for that at once, without waiting for the card, and the PIN is kept until the
     * card is ready. It is only ever used for this copy, and wiped if that ends without it. When there is no card, it
     * is wiped too, and asked for again once there is one.
     *
     * After an error it is about the entry that failed. [EntryField.PASSWORD], which is what Enter gives, then tries
     * the same field again, unless the entry has no such field. After a wrong PIN, only another PIN tries again, by
     * answering the prompt. Nothing does when the PIN is blocked.
     */
    fun choose(field: EntryField): Unit = synchronized(lock) {
        val failure = own.value.failure
        if (!isListShowing() || failure == null && own.value.isNothingFound || failure.isBlocked()) return
        val isRetry = failure != null && failure.error !is FieldMissing && field == EntryField.PASSWORD
        start(failure?.name, if (isRetry) failure.field else field)
    }

    /** Selects [name] and copies its password, as for a click on it. Only does something while the list shows. */
    fun choose(name: EntryName): Unit = synchronized(lock) {
        if (!isListShowing() || own.value.failure != null) return
        change { it.selecting(name) }
        start(name, EntryField.PASSWORD)
    }

    /** Copies from [name], or from the selected entry. [answered] is a prompt that has a PIN for it already. */
    private fun start(name: EntryName?, field: EntryField, answered: PinPrompt? = null) {
        val copy = Copying(name, field)
        copy.prompt = answered ?: if (card.isPinCached()) null else newPrompt()
        val source = PromptSource { request -> promptFor(copy, request) }
        copy.job = scope.launch(source, CoroutineStart.LAZY) { run(copy) }
        copying = copy
        change { it.copy(failure = null) }
        // However it ends, also when it never got to run.
        val _ = copy.job.invokeOnCompletion { synchronized(lock) { copy.prompt?.discard() } }
        val _ = copy.job.start()
    }

    private suspend fun run(copy: Copying) {
        val name = copy.name ?: own.first { it.isAnswered }.selected
        change {
            copy.name = name
            it
        }
        val outcome = name?.let { copier.copy(it, copy.field) }
        synchronized(lock) {
            if (copying !== copy) return
            copying = null
            copy.prompt?.discard()
            val error = (outcome as? Outcome.Err)?.error?.takeUnless { it == PinEntryCancelled }
            change { it.copy(failure = error?.let { e -> Failure(e, name, copy.field, retryPrompt(e)) }) }
            if (name == null || outcome !is Outcome.Ok) return
            check(mutableCopied.tryEmit(name))
        }
        // On its own, so that nothing which stops a copy stops this.
        scope.launch { sync.inBackground() }
    }

    /** One that shows before the card asks for the PIN. */
    private fun newPrompt() =
        PinPrompt(PinRequest(PinPurpose.DECRYPT, card.session.lastKnownRetriesLeft)) { change { it } }

    /** The prompt for a [request] by the card session, which may have a PIN already. */
    private fun promptFor(copy: Copying, request: PinRequest): PinPrompt = synchronized(lock) {
        change { it }
        val shown = copy.prompt?.takeUnless { it.isTaken }
        if (shown != null) return shown
        // The remembered PIN is gone.
        val prompt = PinPrompt(request) { change { it } }
        copy.prompt = prompt
        if (copying === copy) change { it } else prompt.discard()
        prompt
    }

    /** While there is no card, nothing is asked for, and a PIN from before that is gone. Only while holding [lock]. */
    private fun followCard(copy: Copying) {
        val isWaiting = copier.waitingFor.value != null
        if (isWaiting == copy.isWaiting) return
        copy.isWaiting = isWaiting
        copy.prompt?.discard()
        copy.prompt = if (isWaiting || card.isPinCached()) null else newPrompt()
    }

    /** The prompt for another PIN after [error], if that would help. The copy starts again once it has one. */
    private fun retryPrompt(error: CopyError): PinPrompt? {
        val retriesLeft = when (error) {
            is WrongPin -> error.retriesLeft.takeIf { it > 0 } ?: return null
            PinTooLong -> card.session.lastKnownRetriesLeft
            else -> return null
        }
        return PinPrompt(PinRequest(PinPurpose.DECRYPT, retriesLeft)) { hasPin -> retry(hasPin) }
    }

    private fun retry(hasPin: Boolean): Unit = synchronized(lock) {
        val failure = own.value.failure ?: return
        if (hasPin) start(failure.name, failure.field, failure.retry) else change { it.copy(failure = null) }
    }

    private fun Failure?.isBlocked() = this != null && (error == PinBlocked || error == WrongPin(0))

    /** Only while holding [lock]. What the job does after this counts for nothing. */
    private fun stopCopying() {
        val stopped = copying ?: return
        copying = null
        stopped.prompt?.discard()
        stopped.job.cancel()
        change { it }
    }

    /**
     * Stops what is going on and returns true, or returns false when there is nothing to stop. That is a PIN prompt,
     * whoever it is for, a copy, or an error that is showing. The search stays as it is.
     */
    fun back(): Boolean = synchronized(lock) {
        val phase = state.value.phase
        val elsewhere = promptElsewhere()
        if (elsewhere == null && copying == null && own.value.failure == null) return false
        stopCopying()
        own.value.failure?.retry?.discard()
        // Only when it is the one that shows, and not behind a prompt of ours.
        if ((phase as? QuickPhase.Pin)?.prompt === elsewhere) elsewhere?.cancel()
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

    /** [retry] asks for another PIN, when that is what it takes. */
    private data class Failure(
        val error: CopyError,
        val name: EntryName,
        val field: EntryField,
        val retry: PinPrompt?,
    )

    /** A copy from [name], which is null until the search is done. Guarded by [lock]. */
    private class Copying(var name: EntryName?, val field: EntryField) {
        lateinit var job: Job

        /** What its PIN comes from, or null while none is needed. */
        var prompt: PinPrompt? = null
        var isWaiting = false
    }

    /**
     * What this class itself decides about. [answer] may be to an earlier request. The selected hit is [offset] after
     * [anchor], or after the start when there is none, in the answer to [request].
     */
    private data class Own(
        val request: Request,
        val answer: Answer? = null,
        val anchor: EntryName? = null,
        val offset: Int = 0,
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

        /** Keeps the selection when [name] is only among the hits of an earlier query. */
        fun selecting(name: EntryName): Own {
            val index = answer?.hits.orEmpty().indexOfFirst { it.name == name }
            return if (isAnswered && index >= 0) copy(anchor = null, offset = index) else this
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

    /**
     * The prompt may show before the card is ready. It is for copying from [entry], after [error] if there was one.
     * [entry] is null while that is being searched for, or when it is for something else in the app, such as a sync.
     */
    data class Pin(val prompt: PinPrompt, val entry: EntryName? = null, val error: CopyError? = null) : QuickPhase

    /** [since] is when the card was last connected to, or null when it isn't in use now. */
    data class Working(val since: Instant?) : QuickPhase
    data class Failed(val error: CopyError) : QuickPhase
}
