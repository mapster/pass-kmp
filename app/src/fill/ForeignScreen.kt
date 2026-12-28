package no.rosbach.pass.app.fill

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.time.Duration.Companion.minutes

/**
 * Gives what [read] gives about the screen of another app, or null after telling [onFailure] when that can't be read.
 *
 * The other app may be gone by then, or send anything. Android throws all kinds of exceptions for that, and reads what
 * is on the screen by recursion, so one that is made up to be very deep overflows the stack. None of them may end this
 * app.
 */
fun <T : Any> readForeign(onFailure: (Throwable) -> Unit, read: () -> T?): T? = try {
    read()
} catch (e: CancellationException) {
    throw e
} catch (e: RuntimeException) {
    onFailure(e)
    null
} catch (e: StackOverflowError) {
    onFailure(e)
    null
}

/**
 * For a window over another app, from which the user has gone to Android's settings, as it told them to. They are about
 * to come back, so what it asks for isn't stopped. But nothing may go on asking unseen: when they go to another window
 * of the app in place of that, or take more than 2 minutes, it is left after all.
 *
 * Only to be used on the thread of [scope].
 */
class AwayInSettings(private val scope: CoroutineScope) {
    private class Away(val leave: () -> Unit) {
        lateinit var limit: Job
    }

    private var away: Away? = null

    /** The user has gone there. [leave] is called at most once, and not after [onBack]. */
    fun begin(leave: () -> Unit) {
        giveUp()
        val next = Away(leave)
        next.limit = scope.launch {
            delay(MOST)
            if (away === next) giveUp()
        }
        away = next
    }

    /** They are back at the window. */
    fun onBack() {
        away?.limit?.cancel()
        away = null
    }

    /** They are somewhere else in the app. */
    fun giveUp() {
        val left = away ?: return
        onBack()
        left.leave()
    }

    private companion object {
        val MOST = 2.minutes
    }
}
