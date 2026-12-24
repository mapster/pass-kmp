package no.rosbach.pass.ui.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlinx.coroutines.delay

/** What tells how long ago something was. */
internal val LocalClock = staticCompositionLocalOf<Clock> { Clock.System }

/** The time, updated after each [interval]. The default is often enough for telling minutes. */
@Composable
internal fun now(interval: Duration = 10.seconds): Instant {
    val clock = LocalClock.current
    var now by remember(clock) { mutableStateOf(clock.now()) }
    LaunchedEffect(clock, interval) {
        while (true) {
            delay(interval)
            now = clock.now()
        }
    }
    return now
}

internal fun ago(time: Duration): String = when {
    time < 1.minutes -> "just now"
    time < 1.hours -> "${time.inWholeMinutes} min ago"
    time < 1.days -> "${time.inWholeHours} h ago"
    else -> "${counted(time.inWholeDays.toInt(), "day")} ago"
}

internal fun counted(count: Int, what: String) = if (count == 1) "1 $what" else "$count ${what}s"
