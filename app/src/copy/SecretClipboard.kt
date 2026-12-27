package no.rosbach.pass.app.copy

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import no.rosbach.pass.app.Deadline
import no.rosbach.pass.app.Settings
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.ClipboardBusy
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.time.TimeSource

/** The clipboard of the system. Implemented for each platform. Can be used from several threads. */
interface SystemClipboard {
    /**
     * Replaces what is on the clipboard with [text], which it copies: the caller wipes its own. With [secret],
     * clipboard managers are asked not to keep it, where there is a way to. An error changes nothing.
     */
    fun put(text: CharArray, secret: Boolean): Outcome<Unit, ClipboardBusy>

    /**
     * Empties it if it still has what [put] put there last. When it doesn't, that is no error. A system that doesn't
     * let this app see what is there, as Android doesn't in the background, empties it in any case.
     */
    fun clearOwn(): Outcome<Unit, ClipboardBusy>
}

/**
 * Copies to [system]. What [copy] put there is cleared when [Settings.clipboardSeconds] have passed, whether or not
 * it was a secret. What another program has copied since is left alone, where the system lets the app see
 * that, see [SystemClipboard.clearOwn]. Can be used from several threads.
 *
 * The time is up when either the [clock] or the [timeSource] says so, or the time that the computer has been awake for.
 * The clock counts the time that the computer slept, and is looked at every second. A clock that is set back doesn't
 * keep the text for longer: only the time asleep is lost, unless the [timeSource] counts it. See [clearIfDue].
 *
 * The clearing runs in [scope]. When that is cancelled, only [clearNow] and [close] clear.
 *
 * With [needsHandOver], what is copied may not get to other programs by itself. Whoever sees to that calls
 * [handedOver] when it has.
 */
class SecretClipboard(
    private val system: SystemClipboard,
    private val settings: StateFlow<Settings>,
    private val scope: CoroutineScope,
    private val clock: Clock = Clock.System,
    private val needsHandOver: Boolean = false,
    private val timeSource: TimeSource = TimeSource.Monotonic,
) : AutoCloseable {
    private val mutableClearsAt = MutableStateFlow<Instant?>(null)

    /** When the clipboard will be cleared, or null when nothing copied here is waiting for that. */
    val clearsAt: StateFlow<Instant?> = mutableClearsAt.asStateFlow()

    /** How many times something was copied here, which numbers the copies. Guarded by this. */
    private var copies = 0
    private val mutableIsHandedOver = MutableStateFlow(false)

    /** Whether other programs can get what was copied last. It says nothing when [clearsAt] is null. */
    val isHandedOver: StateFlow<Boolean> = mutableIsHandedOver.asStateFlow()

    private var timer: Job? = null

    /** That of [timer]. */
    private var deadline: Deadline? = null

    /**
     * Copies [text], which the caller wipes afterwards. The time until it is cleared is read from the settings now, and
     * starts again with each copy. After an error, an earlier copy is still cleared at its own time.
     *
     * Returns the number of this copy, for [isCurrent].
     */
    @Synchronized
    fun copy(text: CharArray, secret: Boolean): Outcome<Int, ClipboardBusy> {
        system.put(text, secret).ifError { return it.err() }
        copies++
        mutableIsHandedOver.value = !needsHandOver
        clearAfter(settings.value.clipboardSeconds.seconds)
        return copies.ok()
    }

    /** Whether nothing was copied here after the copy with this [number], and that wasn't cleared either. */
    @Synchronized
    fun isCurrent(number: Int): Boolean = number == copies && clearsAt.value != null

    /** Tells that other programs can get the copy with this [number]. Returns false when it isn't current any more. */
    @Synchronized
    fun handedOver(number: Int): Boolean = isCurrent(number).also { if (it) mutableIsHandedOver.value = true }

    /** As [clearNow], unless something was copied here after the copy with this [number]. */
    @Synchronized
    fun clear(number: Int) {
        if (isCurrent(number)) clearNow()
    }

    /**
     * Copies [text], which is no secret and isn't cleared later, such as a public key that is pasted minutes from now.
     * It takes the place of an earlier copy, so there is nothing left to clear. After an error, that one is still
     * cleared at its own time.
     */
    @Synchronized
    fun copyToKeep(text: CharArray): Outcome<Unit, ClipboardBusy> {
        system.put(text, secret = false).ifError { return it.err() }
        copies++
        stopTimer()
        return Unit.ok()
    }

    /**
     * Clears what was copied here last, unless that has been done. When another program is using the clipboard, it is
     * tried again every second, in the scope.
     */
    @Synchronized
    fun clearNow() {
        if (clearsAt.value == null) return
        system.clearOwn().ifError { return clearAfter(RETRY_INTERVAL) }
        stopTimer()
    }

    /** Clears what should have been cleared already, for when the computer wakes up. */
    @Synchronized
    fun clearIfDue() {
        if (deadline?.hasCome() == true) clearNow()
    }

    private fun stopTimer() {
        timer?.cancel()
        timer = null
        deadline = null
        mutableClearsAt.value = null
    }

    private fun clearAfter(time: Duration) {
        timer?.cancel()
        val deadline = Deadline(clock, timeSource, time)
        this.deadline = deadline
        mutableClearsAt.value = deadline.end
        timer = scope.launch {
            deadline.await()
            timeIsUp(coroutineContext.job)
        }
    }

    /** Does nothing for a timer that was replaced while it waited for the lock. */
    @Synchronized
    private fun timeIsUp(of: Job) {
        if (timer === of) clearNow()
    }

    /** The same as [clearNow]. Stop everything that copies first, since a later copy may never be cleared. */
    override fun close(): Unit = clearNow()

    private companion object {
        val RETRY_INTERVAL = 1.seconds
    }
}
