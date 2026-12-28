package no.rosbach.pass.app.quick

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.card.PinPrompt
import no.rosbach.pass.app.card.PromptSource
import no.rosbach.pass.app.copy.EntryCopier
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.CopyError
import no.rosbach.pass.core.errors.PinBlocked
import no.rosbach.pass.core.errors.PinEntryCancelled
import no.rosbach.pass.core.errors.PinTooLong
import no.rosbach.pass.core.errors.WrongPin
import no.rosbach.pass.crypto.CardWanted
import no.rosbach.pass.crypto.pin.PinPurpose
import no.rosbach.pass.crypto.pin.PinRequest

/** Something to do with an entry that takes the card, through an [EntryCopier]. */
internal interface EntryTask {
    /** Null while it is being searched for. Can be read on any thread. */
    val entry: EntryName?

    /** Does it, or returns null when there was nothing to do. It is called again after a wrong PIN. */
    suspend fun run(): Outcome<*, CopyError>?

    /** Called after [run] has succeeded, while holding the lock, unless it was stopped before that. */
    fun onSuccess() = Unit
}

/**
 * The one [EntryTask] that goes on in a window, the PIN for it, and how the last one failed. The windows have one each.
 *
 * When no PIN is remembered, a task asks for that at once, without waiting for the card, and the PIN is kept until the
 * card is ready. It is only ever used for that task, and wiped if the task ends without it. When there is no card, it
 * is wiped too, and asked for again once there is one. After a wrong PIN, another PIN starts the task again.
 *
 * When the card accepts a PIN for something else meanwhile, a task that is waiting for its first PIN goes on with that.
 * One that has failed never starts again without the user, who may have copied something else since. It no longer asks
 * for another PIN then, and only the error is left.
 *
 * When the user brings the card when it is asked for, the PIN always comes first, and is kept until the card has done
 * what it should. [phase] then says that the card is waited for, also when that is for something else in the app.
 *
 * The tasks run in [scope]. Everything else here is only called while holding [lock]. [onChange] is called with it held
 * when [phase] may have changed, and must call [followCard] before it reads that. Call it, too, when something changes
 * in [card] or [copier].
 */
internal class EntryTasks(
    private val copier: EntryCopier,
    private val card: CardAccess,
    private val scope: CoroutineScope,
    private val lock: Any,
    private val onChange: () -> Unit,
) {
    /** One that was replaced in [running] changes nothing any more. */
    private class Running(val task: EntryTask) {
        lateinit var job: Job

        /** What it runs in the context of, which tells whether it is this that waits for a tap. */
        lateinit var source: PromptSource

        /** What its PIN comes from, or null while none is needed. */
        var prompt: PinPrompt? = null
        var isWaiting = false
    }

    /** [retry] asks for another PIN, when that is what it takes. */
    class Failure(val error: CopyError, val task: EntryTask, val retry: PinPrompt?) {
        val isPinBlocked: Boolean get() = error == PinBlocked || error == WrongPin(0)
    }

    private var running: Running? = null

    var failure: Failure? = null
        private set

    /** Whether nothing goes on, not even waiting for another PIN. There may be an error to show. */
    val isIdle: Boolean get() = running == null && failure?.retry == null

    val phase: QuickPhase
        get() {
            val running = running
            val asked = running?.prompt?.takeUnless { it.isAnswered }
            val failure = failure
            val elsewhere = promptElsewhere()
            val wanted = wantedCard()
            return when {
                // Before one from elsewhere, so that the field isn't replaced under the user's fingers.
                asked != null -> QuickPhase.Pin(asked, running.task.entry)
                failure?.retry?.isAnswered == false ->
                    QuickPhase.Pin(failure.retry, failure.task.entry, failure.error)
                elsewhere != null ->
                    QuickPhase.Pin(elsewhere, elsewhere.entry, elsewhere.error, isElsewhere = true)
                wanted != null ->
                    QuickPhase.Tap(card.wantedFor?.findEntry?.invoke(), wanted.lastProblem, isTapElsewhere())
                running != null -> copier.waitingFor.value?.let(QuickPhase::WaitingForCard)
                    ?: QuickPhase.Working(card.busySince.value)
                failure != null -> QuickPhase.Failed(failure.error)
                else -> QuickPhase.Searching
            }
        }

    /** A prompt that something else in the app waits for, such as a sync. */
    fun promptElsewhere(): PinPrompt? =
        card.prompt.value?.takeUnless { it.isAnswered || it === running?.prompt }

    /** What waits for a tap, here or elsewhere, unless that is a task that was stopped and is about to end. */
    private fun wantedCard(): CardWanted? = card.wanted.value?.takeUnless { card.wantedFor?.isOver == true }

    /** Whether something else in the app waits for a tap. */
    private fun isTapElsewhere(): Boolean {
        if (wantedCard() == null) return false
        val own = running?.source
        return own == null || card.wantedFor !== own
    }

    /** Whether something else in the app waits for the user, for the PIN or a tap. That shows, so nothing can start. */
    val isAskedElsewhere: Boolean get() = promptElsewhere() != null || isTapElsewhere()

    fun isRunning(task: EntryTask): Boolean = running?.task === task

    /** Whether a task goes on whose entry is still being searched for. */
    val isSearching: Boolean get() = running != null && running?.task?.entry == null

    /** Starts [task], when [isIdle]. */
    fun start(task: EntryTask) = start(task, if (card.isPinCached()) null else newPrompt(task))

    private fun start(task: EntryTask, prompt: PinPrompt?) {
        val run = Running(task)
        run.prompt = prompt
        run.source = PromptSource(task::entry, stop = { stopFromCard(run) }) { request -> promptFor(run, request) }
        run.job = scope.launch(run.source, CoroutineStart.LAZY) { run(run) }
        running = run
        failure = null
        onChange()
        // However it ends, also when it never got to run.
        val queued = prompt?.let(card::forgetsToo)
        val _ = run.job.invokeOnCompletion {
            queued?.close()
            synchronized(lock) { run.prompt?.discard() }
        }
        val _ = run.job.start()
    }

    private suspend fun run(run: Running) {
        val outcome = run.task.run()
        synchronized(lock) {
            if (running !== run) return
            running = null
            run.prompt?.discard()
            val error = (outcome as? Outcome.Err)?.error?.takeUnless { it == PinEntryCancelled }
            if (error != null) failed(run.task, error) else onChange()
            if (outcome is Outcome.Ok) run.task.onSuccess()
        }
        if (outcome is Outcome.Ok) card.used()
    }

    /** Shows that [task] failed. */
    fun failed(task: EntryTask, error: CopyError) {
        failure = Failure(error, task, retryPrompt(task, error))
        onChange()
    }

    private fun changed() = synchronized(lock) { onChange() }

    /** One that shows before the card asks for the PIN. */
    private fun newPrompt(task: EntryTask) =
        PinPrompt(PinRequest(PinPurpose.DECRYPT, card.session.lastKnownRetriesLeft), task::entry) { changed() }

    /** The prompt for a [request] by the card session, which may have a PIN already. */
    private fun promptFor(run: Running, request: PinRequest): PinPrompt = synchronized(lock) {
        onChange()
        // One that was forgotten ends the task.
        val shown = run.prompt?.takeUnless { it.isTaken && !it.isForgotten }
        if (shown != null) return shown
        // The remembered PIN is gone.
        val prompt = PinPrompt(request, run.task::entry) { changed() }
        run.prompt = prompt
        if (running === run) onChange() else prompt.discard()
        prompt
    }

    /**
     * While there is no card, nothing is asked for, and a PIN from before that is gone. Nor is anything asked for once
     * a PIN is remembered.
     */
    fun followCard() {
        val run = running ?: return followCardAfterFailure()
        val isWaiting = copier.waitingFor.value != null
        val isOutdated = isWaiting != run.isWaiting
        run.isWaiting = isWaiting
        if (!isOutdated && !run.prompt.isNeedless()) return
        run.prompt?.discard()
        run.prompt = if (isWaiting || card.isPinCached()) null else newPrompt(run.task)
    }

    private fun followCardAfterFailure() {
        val failed = failure ?: return
        if (!failed.retry.isNeedless()) return
        failure = Failure(failed.error, failed.task, retry = null)
        failed.retry?.discard()
    }

    /** Whether it asks for a PIN although one is remembered. */
    private fun PinPrompt?.isNeedless() = this != null && !isAnswered && card.isPinCached()

    /** The prompt for another PIN after [error], if that would help. The task starts again once it has one. */
    private fun retryPrompt(task: EntryTask, error: CopyError): PinPrompt? {
        val retriesLeft = when (error) {
            is WrongPin -> error.retriesLeft.takeIf { it > 0 } ?: return null
            PinTooLong -> card.session.lastKnownRetriesLeft
            else -> return null
        }
        return PinPrompt(PinRequest(PinPurpose.DECRYPT, retriesLeft), task::entry) { hasPin -> retry(hasPin) }
    }

    private fun retry(hasPin: Boolean): Unit = synchronized(lock) {
        val failed = failure ?: return
        if (hasPin) return start(failed.task, failed.retry)
        failure = null
        onChange()
    }

    /** Stops the task that goes on. What its job does after this counts for nothing. */
    fun stop() {
        val stopped = running ?: return
        running = null
        stopped.source.isOver = true
        stopped.prompt?.discard()
        stopped.job.cancel()
        onChange()
    }

    /** Stops [run] if it still goes on, and nothing that has begun since. */
    private fun stopFromCard(run: Running): Unit = synchronized(lock) { if (running === run) stop() }

    /** Forgets the last error, and stops asking for another PIN after it. */
    fun forgetFailure() {
        val forgotten = failure ?: return
        failure = null
        forgotten.retry?.discard()
        onChange()
    }

    /**
     * Stops what is going on and returns true, or returns false when there is nothing to stop. That is a PIN prompt,
     * whoever it is for, something that waits for a tap, a task, or an error that is showing. [shown] is the [phase]
     * that the user sees.
     *
     * On a phone, what waits for the user covers everything else. So when that is something elsewhere, only that ends,
     * and a task or an error here stays.
     */
    fun back(shown: QuickPhase): Boolean {
        val elsewhere = promptElsewhere()
        val isTapElsewhere = isTapElsewhere()
        if (elsewhere == null && !isTapElsewhere && running == null && failure == null) return false
        if (card.hasTap && elsewhere != null && (shown as? QuickPhase.Pin)?.prompt === elsewhere) {
            elsewhere.cancel()
            onChange()
            return true
        }
        if (isTapElsewhere && shown is QuickPhase.Tap) {
            card.stopWaiting()
            onChange()
            return true
        }
        stop()
        forgetFailure()
        // Only when it is the one that shows, and not behind a prompt of ours.
        if ((shown as? QuickPhase.Pin)?.prompt === elsewhere) elsewhere?.cancel()
        onChange()
        return true
    }
}
