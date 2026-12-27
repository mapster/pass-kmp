package no.rosbach.pass.phone

import android.os.SystemClock
import kotlin.time.AbstractLongTimeSource
import kotlin.time.DurationUnit

/** Also counts the time that the phone sleeps, which [kotlin.time.TimeSource.Monotonic] doesn't. Nobody can set it. */
internal object TimeWithSleep : AbstractLongTimeSource(DurationUnit.NANOSECONDS) {
    override fun read(): Long = SystemClock.elapsedRealtimeNanos()
}
