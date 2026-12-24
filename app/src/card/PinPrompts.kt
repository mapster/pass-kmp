package no.rosbach.pass.app.card

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinProvider
import no.rosbach.pass.crypto.pin.PinRequest

/**
 * A PIN that is being waited for. Only the first answer counts. Answers may come from any thread, also after the
 * request has ended.
 */
class PinPrompt internal constructor(val request: PinRequest) {
    private val answer = CompletableDeferred<Pin?>()

    /** Answers with [pin] and takes ownership of it: it is wiped here if the prompt already has an answer or is gone. */
    fun submit(pin: Pin) {
        if (!answer.complete(pin)) pin.close()
    }

    /** Answers that the user won't give a PIN. */
    fun cancel() {
        val _ = answer.complete(null)
    }

    /** Waits for the answer. When cancelled, it wipes a PIN that was submitted but not received. */
    internal suspend fun await(): Pin? = try {
        answer.await()
    } catch (e: CancellationException) {
        cancel()
        // There is an answer now, ours or an earlier one, so this doesn't wait.
        withContext(NonCancellable) { answer.await() }?.close()
        throw e
    }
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

    override suspend fun requestPin(request: PinRequest): Pin? {
        if (request.cachedOnly) return null
        val shown = PinPrompt(request)
        prompt.value = shown
        return try {
            shown.await()
        } finally {
            prompt.value = null
        }
    }
}
