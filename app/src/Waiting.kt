package no.rosbach.pass.app

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Waits until [time] has passed by this clock or by the running time of the computer, whichever says so first. A plain
 * delay doesn't count the time that the computer sleeps. A clock that is set back doesn't make it longer.
 *
 * The time begins when this is called. In a coroutine of its own, that is only at once with
 * [UNDISPATCHED][kotlinx.coroutines.CoroutineStart.UNDISPATCHED]: a busy computer can start others much later.
 */
internal suspend fun Clock.delayEvenAsleep(time: Duration) {
    val end = now() + time
    val _ = withTimeoutOrNull(time) { while (now() < end) delay(CLOCK_INTERVAL) }
}

/**
 * The end of a [time] that began when this was made. It has come when this clock says so, or the [timeSource], or, for
 * [await], the running time, whichever is first. So a clock that is set back doesn't make it later.
 */
internal class Deadline(private val clock: Clock, timeSource: TimeSource, private val time: Duration) {
    private val begin = timeSource.markNow()

    /** What the clock will say then. */
    val end = clock.now() + time

    fun hasCome(): Boolean = clock.now() >= end || begin.elapsedNow() >= time

    /** Looks every second, and so waits for a second at most after the computer has slept. */
    suspend fun await() {
        val _ = withTimeoutOrNull(time) { while (!hasCome()) delay(CLOCK_INTERVAL) }
    }
}

private val CLOCK_INTERVAL = 1.seconds
