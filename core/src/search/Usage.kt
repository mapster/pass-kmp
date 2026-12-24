package no.rosbach.pass.core.search

import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.Outcome
import kotlin.math.pow
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Instant

/** The uses of one entry: [count] is their sum as it was at the [last] one, with the older ones already faded. */
data class Use(val count: Double, val last: Instant)

/**
 * How often and how recently entries were used. Immutable.
 *
 * Each use adds 1 to an entry's score, and the score halves every [HALF_LIFE]. To store it, save [toMap] and rebuild it
 * with [of].
 */
@ConsistentCopyVisibility
data class Usage internal constructor(internal val uses: Map<String, Use>) {
    /** 0.0 when never used. A last use after [now], from before the clock was set back, counts as now. */
    fun score(name: EntryName, now: Instant): Double = uses[name.path]?.scoreAt(now) ?: 0.0

    /** With one more use of [name]. Also drops the entries whose score is below 0.01. */
    fun recorded(name: EntryName, now: Instant): Usage {
        val remaining = uses.filterValues { it.scoreAt(now) >= MIN_SCORE }
        return Usage(remaining + (name.path to Use(score(name, now) + 1, now)))
    }

    /** The uses by the entry's path, for storing them. */
    fun toMap(): Map<String, Use> = uses

    private fun Use.scoreAt(now: Instant): Double =
        count * 0.5.pow((now - last).coerceAtLeast(Duration.ZERO) / HALF_LIFE)

    companion object {
        val NONE: Usage = Usage(emptyMap())

        /** The time in which a score halves. */
        val HALF_LIFE: Duration = 14.days

        private const val MIN_SCORE = 0.01

        /**
         * Rebuilds what [toMap] gave. What can't be right is left out, as if the entry was never used, and the rest is
         * kept: a count that isn't a finite number above zero, or a path that isn't an entry name.
         */
        fun of(uses: Map<String, Use>): Usage = Usage(
            uses.filter { [path, use] ->
                use.count > 0 && use.count.isFinite() && EntryName.parse(path) is Outcome.Ok
            },
        )
    }
}
