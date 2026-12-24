package no.rosbach.pass.app

import kotlinx.coroutines.delay
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

/**
 * Waits until [time] has passed by this clock or by the running time of the computer, whichever says so first. A plain
 * delay doesn't count the time that the computer sleeps. A clock that is set back doesn't make it longer.
 */
internal suspend fun Clock.delayEvenAsleep(time: Duration) {
    val end = now() + time
    val _ = withTimeoutOrNull(time) { while (now() < end) delay(CLOCK_INTERVAL) }
}

private val CLOCK_INTERVAL = 1.seconds
