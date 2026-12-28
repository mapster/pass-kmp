package no.rosbach.pass.app.card

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.ok
import no.rosbach.pass.crypto.card.CardTransport
import no.rosbach.pass.crypto.card.ResponseApdu
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

// Nothing here is for several threads: on a phone, all of it is called on the main thread. Only connections are used on
// others.

/** A screen that hears of cards from [start] to [stop]. */
interface CardListening {
    fun start()
    fun stop()

    /**
     * In place of [stop], which then comes later: it hears of nothing more, but what is plugged in now can still be
     * used. That isn't possible over NFC.
     */
    fun linger()
}

/**
 * Has only the screen in front listen for cards. When another one comes to the front, the last one stops first, even if
 * it is only told later that it isn't in front any more. That then changes nothing. So neither of them can turn off
 * what the other has turned on.
 */
class FrontScreen {
    /** The one in front is at the end. Before it are those that are still there, as in a split screen. */
    private val screens = mutableListOf<CardListening>()
    private var hasEnded = false

    /** The one that may [linger][CardListening.linger] once it has left, and whether it does by now. */
    private var staying: CardListening? = null
    private var isLingering = false

    fun isInFront(screen: CardListening): Boolean = screens.lastOrNull() === screen

    fun came(screen: CardListening) {
        if (hasEnded || isInFront(screen)) return
        // First, as both may have the same card.
        endLingering()
        screens.lastOrNull()?.stop()
        screens.remove(screen)
        screens += screen
        screen.start()
    }

    /**
     * Has [screen] [linger][CardListening.linger] when it leaves next, unless another one listens then. That ends with
     * [endLingering], which must follow, or when a screen comes.
     */
    fun letLinger(screen: CardListening) {
        endLingering()
        if (!hasEnded) staying = screen
    }

    /** Ends what [letLinger] allowed, whether or not [screen] has left by now. */
    fun endLingering(screen: CardListening) {
        if (staying === screen) endLingering()
    }

    private fun endLingering() {
        val last = staying.takeIf { isLingering }
        staying = null
        isLingering = false
        last?.stop()
    }

    /** For the end of the app: the one in front stops, and no other starts. */
    fun end() {
        hasEnded = true
        endLingering()
        val last = screens.lastOrNull()
        screens.clear()
        last?.stop()
    }

    fun left(screen: CardListening) {
        val wasInFront = isInFront(screen)
        if (!screens.remove(screen) || !wasInFront) return
        val next = screens.lastOrNull()
        if (screen === staying && next == null) {
            isLingering = true
            return screen.linger()
        }
        endLingering(screen)
        screen.stop()
        next?.start()
    }
}

/** What is plugged into the phone. A [K] is one time that a key was plugged in: afterwards it is another one. */
interface UsbPort<K : Any> {
    fun attached(): List<K>

    /** Whether the user has let the app use it. */
    fun mayUse(key: K): Boolean

    /** Asks the user for that, without waiting for the answer. */
    fun ask(key: K)

    fun connect(key: K): Outcome<CardTransport, CardUnavailable>
}

/**
 * Keeps [slot] in step with the YubiKeys in [port], for one screen.
 *
 * The user is asked once whether the app may use a key, and after a no only when it is plugged in again. The question
 * is a screen of Android, so ours goes away for it and comes back. Therefore [asked] has those that were asked about,
 * for all screens. Otherwise, each no would be followed by the same question.
 *
 * An error over USB can look as if the key was gone. The port knows better: a key that it still has is offered again
 * after a pause, which grows with each failure in a row. When the last of [PAUSES] didn't help either, the key is
 * [CardSlot.notAnswering] until it is plugged in again, or the screen comes back. The connections are used on other
 * threads, and what they tell is dealt with in [scope], which is on the main thread. Nothing here sends a command
 * again: that is up to whoever opens the key.
 */
class PluggedKeys<K : Any>(
    private val slot: CardSlot,
    private val port: UsbPort<K>,
    private val asked: MutableSet<K>,
    private val scope: CoroutineScope,
) {
    /** Those that may be used, in the slot or not. */
    private val plugged = mutableMapOf<K, Plugged>()

    /** To be called when the screen comes, and whenever a key or an answer of the user may have come, or a key gone. */
    fun look() {
        val attached = port.attached()
        asked.retainAll(attached.toSet())
        val [usable, others] = attached.partition(port::mayUse)
        for (key in plugged.keys - usable.toSet()) plugged.remove(key)?.end()
        for (key in usable - plugged.keys) plugged[key] = Plugged(key).also { it.offer() }
        for (key in others) if (asked.add(key)) port.ask(key)
    }

    /** Takes all of them out of the slot. [look] brings them back. */
    fun stop() {
        for (key in plugged.values) key.end()
        plugged.clear()
    }

    /** A key from when it is found until it is gone, or the screen is. */
    private inner class Plugged(private val key: K) {
        private var failures = 0
        private var retry: Job? = null

        fun offer() = slot.arrived(key, ::connect)

        fun end() {
            retry?.cancel()
            slot.removed(key)
        }

        private fun connect(): Outcome<CardTransport, CardUnavailable> = when (val opened = port.connect(key)) {
            is Outcome.Ok -> Connection(opened.value).ok()
            is Outcome.Err -> opened.also { if (it.error.isGone()) tell(hasFailed = true) }
        }

        private fun tell(hasFailed: Boolean) {
            val _ = scope.launch { if (hasFailed) failed() else if (isCurrent()) failures = 0 }
        }

        private fun isCurrent() = plugged[key] === this

        private fun failed() {
            if (!isStillThere()) return
            val pause = PAUSES.getOrNull(failures++) ?: return slot.notAnswering(key)
            slot.tryingAgain(key)
            retry = scope.launch {
                delay(pause)
                if (isStillThere()) offer()
            }
        }

        /** Android may only tell later that it was pulled out. */
        private fun isStillThere(): Boolean {
            if (isCurrent()) look()
            return isCurrent()
        }

        /** Tells how it went when it is closed, as the key can't be connected to again before that. */
        private inner class Connection(private val transport: CardTransport) : CardTransport by transport {
            @Volatile
            private var isLost = false
            private val isClosed = AtomicBoolean()

            override fun transmit(apdu: ByteArray): Outcome<ResponseApdu, CardUnavailable> =
                transport.transmit(apdu).also { if (it is Outcome.Err && it.error.isGone()) isLost = true }

            override fun close() {
                if (!isClosed.compareAndSet(false, true)) return
                try {
                    transport.close()
                } finally {
                    tell(hasFailed = isLost)
                }
            }
        }
    }

    private companion object {
        /** Before each time that a key is offered again. */
        val PAUSES = listOf(500.milliseconds, 1.seconds, 2.seconds)
    }
}
