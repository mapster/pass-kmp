package no.rosbach.pass.app.fill

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.selects.select
import no.rosbach.pass.core.Outcome
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/**
 * Holds up an answer that is ready for the changes that aren't pushed, while the card is still at the phone: for at
 * most 10 seconds, and never for getting changes. The sync goes on by itself when nobody waits for it any more. It
 * never asks for the PIN.
 *
 * It runs in [scope]. Everything here is only used while holding [lock], and [onChange] is called with it held.
 */
internal class Sending(
    private val filling: Filling,
    private val scope: CoroutineScope,
    private val lock: Any,
    private val onChange: () -> Unit,
) {
    /** Whether it is still being looked at if the card is there, or the user is told that it is needed. */
    enum class State { LOOKING, SHOWN }

    /** Null when nothing is waited for, and the answer is to go out. */
    var state: State? = null
        private set

    /** Waits, if there is anything to push. */
    fun begin() {
        if (!filling.sync.hasUnsent || !filling.card.isPinCached()) return
        state = State.LOOKING
        onChange()
        scope.launch {
            delay(MOST)
            end()
        }
        scope.launch {
            if (isCardThere()) {
                synchronized(lock) {
                    if (state != null) state = State.SHOWN
                    onChange()
                }
                // It outlives this, and ends by itself.
                val sync = filling.scope.launch { filling.sync.sendChanges() }
                val watch = launch { while (isCardThere()) delay(LOOKING_PAUSE) }
                select {
                    sync.onJoin {}
                    watch.onJoin {}
                }
                watch.cancel()
            }
            end()
        }
    }

    private fun end() = synchronized(lock) { val _ = stop() }

    /** Waits no longer, and returns whether it did. */
    fun stop(): Boolean {
        if (state == null) return false
        state = null
        onChange()
        return true
    }

    /** The same, for within [onChange]. */
    fun drop() {
        state = null
    }

    /** Android doesn't say when a card has left, so it has to be opened for that. */
    private suspend fun isCardThere(): Boolean = filling.card.isPresent() is Outcome.Ok

    private companion object {
        val MOST = 10.seconds
        val LOOKING_PAUSE = 500.milliseconds
    }
}
