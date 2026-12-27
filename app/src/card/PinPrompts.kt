package no.rosbach.pass.app.card

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.errors.CopyError
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinProvider
import no.rosbach.pass.crypto.pin.PinRequest
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.AbstractCoroutineContextElement
import kotlin.coroutines.CoroutineContext

/**
 * A PIN that is being waited for, or soon will be. Only the first answer counts. Answers may come from any thread, also
 * after the request has ended. [onAnswer] is called on that thread when the user has given a PIN, or won't. [findEntry]
 * gives the entry that it is for, if that is known, and can be called on any thread too. [error] is why the last PIN
 * for the same thing didn't do, or null when this is the first.
 */
class PinPrompt internal constructor(
    val request: PinRequest,
    private val findEntry: () -> EntryName? = { null },
    val error: CopyError? = null,
    private val onAnswer: (hasPin: Boolean) -> Unit = {},
) {
    /** Null when that is still being searched for, or when it is for something else, such as a sync. */
    val entry: EntryName? get() = findEntry()

    private val answer = CompletableDeferred<Pin?>()

    /** Set by the one who gets a submitted PIN, and so has to wipe it. */
    private val taken = AtomicBoolean()

    internal val isAnswered: Boolean get() = answer.isCompleted
    internal val isTaken: Boolean get() = taken.get()

    /** Whether [forget] has ended it, so that what it is for ends too, and doesn't ask anew. */
    @Volatile
    internal var isForgotten: Boolean = false
        private set

    /** Answers with [pin] and takes ownership of it: it is wiped here if the prompt already has an answer or is gone. */
    fun submit(pin: Pin) {
        if (answer.complete(pin)) onAnswer(true) else pin.close()
    }

    /** Answers that the user won't give a PIN. */
    fun cancel() {
        if (answer.complete(null)) onAnswer(false)
    }

    /** Ends a prompt that nobody needs any more, and wipes a PIN that was submitted before anyone waited for it. */
    @OptIn(ExperimentalCoroutinesApi::class)
    internal fun discard() {
        val _ = answer.complete(null)
        if (taken.compareAndSet(false, true)) answer.getCompleted()?.close()
    }

    /** Wipes a PIN that was submitted before anyone waited for it, whose use then ends. Any other prompt stays. */
    internal fun forget() {
        if (!isAnswered || isTaken) return
        isForgotten = true
        discard()
    }

    /**
     * Waits for the answer, which is null when the prompt was discarded. Call it only once. When cancelled, it wipes a
     * PIN that was submitted but not received.
     */
    internal suspend fun await(): Pin? = if (taken.compareAndSet(false, true)) awaitAnswer() else null

    private suspend fun awaitAnswer(): Pin? = try {
        answer.await()
    } catch (e: CancellationException) {
        cancel()
        // There is an answer now, ours or an earlier one, so this doesn't wait.
        withContext(NonCancellable) { answer.await() }?.close()
        throw e
    }
}

/**
 * In the coroutine context of a use of the card, this gives the prompt for its PIN. The prompt may have been shown, and
 * even answered, before the card is ready. Any other use of the card has another context, so it can't get that PIN.
 * [findEntry] gives the entry that the use is for, as for a [PinPrompt], and [stop] is for [CardAccess.stopUse].
 */
internal class PromptSource(
    val findEntry: () -> EntryName? = { null },
    val stop: (() -> Unit)? = null,
    val prompt: (PinRequest) -> PinPrompt,
) : AbstractCoroutineContextElement(PromptSource) {
    /** Set when nobody wants the use any more. It can take a moment to end. */
    @Volatile
    var isOver: Boolean = false

    companion object : CoroutineContext.Key<PromptSource>
}

/**
 * In the coroutine context of what may ask for the PIN: how many times [PinPrompts.stop] had been called by then.
 * [stop] is for [CardAccess.stopUse].
 */
internal class BegunAt(val stops: Int, val stop: (() -> Unit)?) : AbstractCoroutineContextElement(BegunAt) {
    companion object : CoroutineContext.Key<BegunAt>
}

/**
 * Asks for the PIN by showing a [PinPrompt] in [pending]. Requests must come one at a time, as they do from a
 * `CardSession`. A request that is `cachedOnly` is answered with `null` and shows nothing. Normally the cache in front
 * has answered it already.
 */
class PinPrompts : PinProvider {
    private val prompt = MutableStateFlow<PinPrompt?>(null)

    /** The prompt to show, or null when no PIN is being waited for. */
    val pending: StateFlow<PinPrompt?> = prompt.asStateFlow()

    /** Guards [stops], and that no prompt shows after a [stop] that shouldn't. */
    private val lock = Any()
    private var stops = 0

    /** For the context of something that begins now. Its requests are answered with `null` after the next [stop]. */
    internal fun begin(stop: (() -> Unit)? = null): BegunAt = synchronized(lock) { BegunAt(stops, stop) }

    /** Answers the prompt that shows with no. What has begun before this, see [begin], can't show another. */
    internal fun stop() {
        val shown = synchronized(lock) {
            stops++
            prompt.value
        }
        shown?.cancel()
    }

    /** Whether [stop] was called since the caller began. False when it isn't known when that was. */
    internal suspend fun isStopped(): Boolean {
        val begun = currentCoroutineContext()[BegunAt] ?: return false
        return synchronized(lock) { begun.stops != stops }
    }

    override suspend fun requestPin(request: PinRequest): Pin? {
        if (request.cachedOnly) return null
        val shown = currentCoroutineContext()[PromptSource]?.prompt(request) ?: PinPrompt(request)
        val begun = currentCoroutineContext()[BegunAt]
        synchronized(lock) {
            if (begun != null && begun.stops != stops) shown.discard()
            if (!shown.isAnswered) prompt.value = shown
        }
        return try {
            shown.await()
        } finally {
            prompt.value = null
        }
    }
}
