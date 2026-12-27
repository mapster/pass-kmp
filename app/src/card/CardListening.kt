package no.rosbach.pass.app.card

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.crypto.card.CardTransport

// Nothing here is for several threads: on a phone, all of it is called on the main thread.

/** A screen that hears of cards from [start] to [stop]. */
interface CardListening {
    fun start()
    fun stop()
}

/**
 * Has only the screen in front listen for cards. When another one comes to the front, the last one stops first, even if
 * it is only told later that it isn't in front any more. That then changes nothing. So neither of them can turn off
 * what the other has turned on.
 */
class FrontScreen {
    /** The one in front is at the end. Before it are those that are still there, as in a split screen. */
    private val screens = mutableListOf<CardListening>()

    fun isInFront(screen: CardListening): Boolean = screens.lastOrNull() === screen

    fun came(screen: CardListening) {
        if (isInFront(screen)) return
        screens.lastOrNull()?.stop()
        screens.remove(screen)
        screens += screen
        screen.start()
    }

    fun left(screen: CardListening) {
        val wasInFront = isInFront(screen)
        if (!screens.remove(screen) || !wasInFront) return
        screen.stop()
        screens.lastOrNull()?.start()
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
 */
class PluggedKeys<K : Any>(
    private val slot: CardSlot,
    private val port: UsbPort<K>,
    private val asked: MutableSet<K>,
) {
    private var inSlot = emptySet<K>()

    /** To be called when the screen comes, and whenever a key or an answer of the user may have come, or a key gone. */
    fun look() {
        val attached = port.attached()
        asked.retainAll(attached.toSet())
        val [usable, others] = attached.partition(port::mayUse)
        for (key in inSlot - usable.toSet()) slot.removed(key)
        for (key in usable - inSlot) slot.arrived(key) { port.connect(key) }
        inSlot = usable.toSet()
        for (key in others) if (asked.add(key)) port.ask(key)
    }

    /** Takes all of them out of the slot. [look] brings them back. */
    fun stop() {
        for (key in inSlot) slot.removed(key)
        inSlot = emptySet()
    }
}
