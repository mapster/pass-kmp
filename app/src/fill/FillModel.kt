package no.rosbach.pass.app.fill

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import no.rosbach.pass.app.Settings
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.card.CardUse
import no.rosbach.pass.app.quick.EntryTask
import no.rosbach.pass.app.quick.EntryTasks
import no.rosbach.pass.app.quick.QuickPhase
import no.rosbach.pass.app.quick.SearchAnswer
import no.rosbach.pass.app.quick.SearchRequest
import no.rosbach.pass.app.quick.answerLatest
import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CopyError
import no.rosbach.pass.core.errors.FieldMissing
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.search.SearchHit
import no.rosbach.pass.core.site.FillTarget
import kotlin.time.Instant

/**
 * One fill, from the suggestion to the answer: of the fields of a [form] for [target], with the entry [start] that the
 * user took from the suggestions, or with one that they search for here when that is null, or gone from the store.
 *
 * Nothing is decrypted before the user has chosen an entry. They are also asked first:
 * - once, whether an entry that is only a guess is the right one. The yes is remembered for exactly this [target], as
 *   is what they choose in the search;
 * - each time, when the page isn't encrypted.
 *
 * The user is then asked for the PIN and the card as for a copy, see [EntryTasks]. While something else in the app asks
 * for them, that shows, and this goes on after it. When the form only wants the user name, the entry is kept for the
 * next page in [JustFilled]. So that needs no card, but may need an answer again.
 *
 * Whoever makes one has to [close] it, which wipes what was decrypted. Everything here can be called on any thread.
 */
class FillModel(private val filling: Filling, val target: FillTarget, val form: FormKind, start: EntryName?) :
    AutoCloseable {
    init {
        require(form != FormKind.NEW_PASSWORD) { "There is no password for a new account yet" }
    }

    private val card = filling.card
    private val scope =
        CoroutineScope(filling.scope.coroutineContext + SupervisorJob(filling.scope.coroutineContext.job))

    /** Whether a choice in the search is remembered. It isn't for an app that can't be told from others. */
    val remembersChoice: Boolean = filling.associations.canRemember(target)

    /** What the user is at. */
    private sealed interface Step {
        /** Until it is known whether the user must be asked about [entry]. */
        data class Looking(val entry: EntryName) : Step
        data object Choosing : Step
        data class Confirming(val choice: Choice, val question: FillQuestion) : Step
        data class Opening(val choice: Choice) : Step
        data object Cancelled : Step
    }

    /** An entry, and whether it came from the search, which is where a cancelled one goes back to. */
    private class Choice(val entry: EntryName, val isFromSearch: Boolean, val isRemembered: Boolean)

    /** Guards everything below. */
    private val lock = Any()
    private var step: Step = if (start == null) Step.Choosing else Step.Looking(start)
    private val request = MutableStateFlow(SearchRequest("", filling.store.listing.value.names, profile = null))
    private var answer: SearchAnswer? = null

    /** Where the entries for [target] are in an unfiltered list. */
    private var ranks: Map<EntryName, Int> = emptyMap()

    /** What is to be opened once nothing else in the app asks the user for something. */
    private var waiting: Fill? = null
    private var filled: Filled? = null
    private val tasks: EntryTasks = EntryTasks(filling.copier, card, scope, lock, onChange = ::update)

    private val mutableState = MutableStateFlow(currentState())
    val state: StateFlow<FillState> = mutableState.asStateFlow()

    private val mutablePhase = MutableStateFlow(tasks.phase)

    /** What the user is asked for now, whoever in the app wants it. It covers what [state] says. */
    val phase: StateFlow<QuickPhase> = mutablePhase.asStateFlow()

    /** See [CardAccess]. */
    val cardBusySince: StateFlow<Instant?> get() = card.busySince
    val cardUse: StateFlow<CardUse?> get() = card.use

    val settings: StateFlow<Settings> get() = filling.settings.current

    /** See [Settings.pinKeyboard]. When it can't be saved, it stays as it was. */
    fun choosePinKeyboard(isChosen: Boolean) {
        filling.scope.launch(Dispatchers.IO) { val _ = filling.settings.update { it.copy(pinKeyboard = isChosen) } }
    }

    init {
        scope.launch {
            merge(card.prompt, card.wanted, filling.copier.waitingFor, card.busySince, card.pinCached)
                .collect { update() }
        }
        scope.launch {
            answerLatest(request, filling.usage::score) { newest ->
                synchronized(lock) {
                    if (newest.request === request.value) answer = newest
                    update()
                }
            }
        }
        scope.launch {
            filling.store.listing.collect { listing ->
                synchronized(lock) {
                    val now = request.value
                    if (listing.names != now.names) request.value = SearchRequest(now.query, listing.names, null)
                }
            }
        }
        scope.launch { found(filling.matches(target)) }
    }

    private fun found(matches: List<FillMatch>): Unit = synchronized(lock) {
        ranks = matches.withIndex().associate { [i, match] -> match.entry to i }
        val entry = (step as? Step.Looking)?.entry ?: return update()
        if (entry !in filling.store.listing.value.names) {
            step = Step.Choosing
            return update()
        }
        // One that isn't found any more is certainly no better than a guess.
        val isGuess = matches.none { it.entry == entry && it.why != FillMatch.Why.GUESS }
        begin(Choice(entry, isFromSearch = false, isRemembered = isGuess && remembersChoice), isGuess)
    }

    /** Asks, or opens the entry. Only while holding [lock]. */
    private fun begin(choice: Choice, isGuess: Boolean) {
        val isInsecure = when (target) {
            is FillTarget.Website -> !target.isSecure
            is FillTarget.Claimed -> !target.isSecure
            is FillTarget.App -> false
        }
        if (!isGuess && !isInsecure) return open(choice)
        step = Step.Confirming(choice, FillQuestion(target, choice.entry, form, isGuess, isInsecure))
        update()
    }

    /** Only while holding [lock]. */
    private fun open(choice: Choice) {
        step = Step.Opening(choice)
        val kept = if (form == FormKind.USERNAME_ONLY) null else filling.justFilled.take(target, choice.entry)
        if (kept != null) {
            val _ = fill(choice, kept, isSameUse = true)
        } else {
            waiting = Fill(choice)
        }
        update()
    }

    /**
     * Everything that [state] is made of is read while holding [lock], so the last to write it has the newest. It also
     * goes on, or back, when what was waited for is over.
     */
    private fun update(): Unit = synchronized(lock) {
        val next = waiting
        if (next != null && tasks.isIdle && !tasks.isAskedElsewhere) {
            waiting = null
            // This comes back here.
            return tasks.start(next)
        }
        tasks.followCard()
        val opening = step as? Step.Opening
        // The user didn't give the PIN, or didn't bring the card.
        if (opening != null && filled == null && waiting == null && tasks.isIdle && tasks.failure == null) {
            step = if (opening.choice.isFromSearch) Step.Choosing else Step.Cancelled
        }
        mutablePhase.value = tasks.phase
        mutableState.value = currentState()
    }

    /** Only while holding [lock]. */
    private fun currentState(): FillState {
        filled?.let { return FillState.Done(it) }
        return when (val step = step) {
            is Step.Looking -> FillState.Opening(step.entry, QuickPhase.Working(null))
            Step.Choosing -> FillState.Choosing(hits(), request.value.query)
            is Step.Confirming -> FillState.Confirming(step.choice.entry, step.question)
            is Step.Opening -> {
                val failure = tasks.failure?.takeIf { it.retry == null }
                if (failure != null) FillState.Failed(step.choice.entry, failure.error)
                else FillState.Opening(step.choice.entry, tasks.phase)
            }
            Step.Cancelled -> FillState.Cancelled
        }
    }

    private fun hits(): List<SearchHit> {
        val answer = answer ?: return emptyList()
        if (answer.request.query.isNotBlank()) return answer.hits
        return answer.hits.sortedBy { ranks[it.name] ?: Int.MAX_VALUE }
    }

    /** Limits the entries to choose from to those that match [query]. */
    fun search(query: String): Unit = synchronized(lock) {
        val now = request.value
        if (step == Step.Choosing && query != now.query) request.value = SearchRequest(query, now.names, null)
    }

    /** Takes [entry] from the search. That is a yes to filling it in here, but not to a page that isn't encrypted. */
    fun choose(entry: EntryName): Unit = synchronized(lock) {
        if (step != Step.Choosing) return
        begin(Choice(entry, isFromSearch = true, isRemembered = remembersChoice), isGuess = false)
    }

    /** Answers the question with yes, or tries again after an error. */
    fun confirm(): Unit = synchronized(lock) {
        when (val step = step) {
            is Step.Confirming -> open(step.choice)
            is Step.Opening -> if (mutableState.value is FillState.Failed) {
                waiting = Fill(step.choice)
                tasks.forgetFailure()
            }
            is Step.Looking, Step.Choosing, Step.Cancelled -> Unit
        }
    }

    /** Goes to the search from the question or an error, as this isn't the right entry. */
    fun chooseAnother(): Unit = synchronized(lock) {
        val isFailed = step is Step.Opening && mutableState.value is FillState.Failed
        if (!isFailed && step !is Step.Confirming) return
        step = Step.Choosing
        tasks.forgetFailure()
        update()
    }

    /**
     * Stops what the user is asked for, or what goes on, and returns true, or goes back to the search that the entry
     * is from. Returns false when there is nothing to go back to, so that the whole fill ends.
     */
    fun back(): Boolean = synchronized(lock) {
        if (tasks.back(phase.value)) return true
        val question = step as? Step.Confirming
        if (question?.choice?.isFromSearch != true) return false
        step = Step.Choosing
        update()
        true
    }

    /** Stops only what the user is asked for the PIN or the card for, or what uses that. */
    fun stopAsked() {
        val phase = phase.value
        if (phase !is QuickPhase.Pin && phase !is QuickPhase.Tap) {
            // One that is shown may only be waiting behind something else.
            if (card.stopUse() || phase == QuickPhase.Searching || phase is QuickPhase.Failed) return
        }
        val _ = back()
    }

    private inner class Fill(val choice: Choice) : EntryTask {
        override val entry: EntryName get() = choice.entry

        override suspend fun run(): Outcome<*, CopyError> {
            var outcome: Outcome<Unit, CopyError> = Unit.ok()
            filling.copier.open(entry) { opened ->
                synchronized(lock) {
                    // It may have been stopped after the last look at that.
                    if (tasks.isRunning(this)) outcome = fill(choice, opened.entry) else opened.entry.clear()
                }
            }.ifError { return it.err() }
            return outcome
        }

        /** Not before, as the task must have ended by then, for the sync that follows the use of a card. */
        override fun onSuccess() = update()
    }

    /**
     * Takes over [entry]. From then on this is done, whatever is stopped. With [isSameUse], this is the second
     * page of one use of the entry. Only while holding [lock].
     */
    private fun fill(choice: Choice, entry: Entry, isSameUse: Boolean = false): Outcome<Unit, CopyError> {
        val username = entry.login?.takeIf { it.isNotEmpty() }
        val justFilled = filling.justFilled
        if (form != FormKind.USERNAME_ONLY) {
            filled = Filled(choice.entry, username, entry.password.copyOf(), choice.isRemembered)
            entry.clear()
            justFilled.clear()
        } else {
            if (username == null) {
                entry.clear()
                return FieldMissing("login").err()
            }
            filled = Filled(choice.entry, username, null, choice.isRemembered)
            justFilled.keep(target, choice.entry, entry)
            // It may have been forgotten since the card had it.
            if (!card.isPinCached()) justFilled.clear()
        }
        // These outlive the screen.
        filling.scope.launch(Dispatchers.IO) {
            if (!isSameUse) filling.usage.record(choice.entry)
            // When it can't be saved, the user is asked again, and the settings say why.
            if (choice.isRemembered) { val _ = filling.associations.remember(target, choice.entry) }
        }
        return Unit.ok()
    }

    /** Ends this, and wipes what [FillState.Done] has. What is in [JustFilled] stays. */
    override fun close() {
        synchronized(lock) {
            waiting = null
            // One that is done is just ending by itself.
            if (filled == null) tasks.stop()
            tasks.forgetFailure()
            filled?.clear()
        }
        scope.cancel()
    }
}
