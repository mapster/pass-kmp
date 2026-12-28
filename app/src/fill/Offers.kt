package no.rosbach.pass.app.fill

import no.rosbach.pass.app.Deadline
import java.security.SecureRandom
import kotlin.time.Clock
import kotlin.time.Duration.Companion.minutes
import kotlin.time.TimeSource

/**
 * What was offered to the user, by a number. Only that number goes to Android with a suggestion, as other apps handle
 * it there. It is a random one, so that nobody can guess another.
 *
 * An offer can be taken more than once, as the user may cancel and try again. It is forgotten after 10 minutes, or when
 * there are more than 64 newer ones. The process may end at any time, too, so whoever asks must do without it.
 */
class Offers<T : Any>(private val clock: Clock, private val timeSource: TimeSource = TimeSource.Monotonic) {
    private class Offer<T>(val what: T, val deadline: Deadline)

    private val random = SecureRandom()

    /** The oldest first. */
    private val offers = LinkedHashMap<Long, Offer<T>>()

    @Synchronized
    fun add(what: T): Long {
        val number = generateSequence { random.nextLong() }.first { it !in offers }
        offers[number] = Offer(what, Deadline(clock, timeSource, KEPT_FOR))
        offers.values.removeIf { it.deadline.hasCome() }
        while (offers.size > MOST) offers -= offers.keys.first()
        return number
    }

    /** Null when there is no such offer, or not any more. */
    @Synchronized
    fun find(number: Long): T? = offers[number]?.takeUnless { it.deadline.hasCome() }?.what

    private companion object {
        val KEPT_FOR = 10.minutes
        const val MOST = 64
    }
}
