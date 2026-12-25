package no.rosbach.pass.hotkey

import no.rosbach.pass.Os
import no.rosbach.pass.app.Hotkey
import no.rosbach.pass.withoutMessage
import org.slf4j.LoggerFactory
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicBoolean

/** A key that the app is told about whatever program has the focus. Only for one that calls it, from any thread. */
interface GlobalHotkey : AutoCloseable {
    /**
     * Replaces the one before. False when another program has it, or the system refuses. There is none then, and none
     * after null. It waits for the system for up to 2 seconds, so don't call it on the UI thread.
     */
    fun register(hotkey: Hotkey?): Boolean
}

/**
 * Null on Linux, where the window manager has the keys. When macOS or Windows lacks something that this needs, that is
 * logged, and every hotkey is refused. [onPressed] is called on a thread that must go on, so it must return at once.
 *
 * **It has never run on macOS or Windows.**
 */
internal fun createGlobalHotkey(os: Os, onPressed: () -> Unit): GlobalHotkey? = try {
    when (os) {
        Os.LINUX -> null
        Os.MAC -> MacHotkey(Carbon(), onPressed)
        Os.WINDOWS -> WindowsHotkey(User32(), onPressed)
    }
} catch (e: Exception) {
    noHotkey(e)
} catch (e: LinkageError) {
    noHotkey(e)
}

/** The one until the user chooses another. Null on Linux. */
internal fun defaultHotkey(os: Os): Hotkey? = when (os) {
    Os.LINUX -> null
    Os.MAC -> Hotkey(ctrl = false, alt = true, shift = false, meta = true, key = "p")
    Os.WINDOWS -> Hotkey(ctrl = true, alt = true, shift = false, meta = false, key = "p")
}

private fun noHotkey(e: Throwable): GlobalHotkey {
    LOG.error("There can't be a hotkey: {}", e.withoutMessage())
    return object : GlobalHotkey {
        override fun register(hotkey: Hotkey?) = hotkey == null
        override fun close() = Unit
    }
}

/** Something to do on the thread that a system wants it on, while another waits for whether it worked. */
internal class Errand(private val action: () -> Boolean) {
    private val isTaken = AtomicBoolean()
    private val result = CompletableFuture<Boolean>()

    /** Does it, unless it was given up. Never throws. */
    fun run() {
        if (!isTaken.compareAndSet(false, true)) return
        val _ = result.complete(neverThrowing(false, action))
    }

    /** Whether it worked. When it hasn't begun after a second, it is given up, and is never done. */
    fun await(): Boolean = awaitOnce() ?: if (isTaken.compareAndSet(false, true)) false else awaitOnce() ?: false

    private fun awaitOnce(): Boolean? = try {
        result.get(1, TimeUnit.SECONDS)
    } catch (_: TimeoutException) {
        null
    }
}

/** For what native code calls, or what must go on: gives [otherwise] when [action] throws anything at all. */
internal inline fun <T> neverThrowing(otherwise: T, action: () -> T): T = try {
    action()
} catch (e: Throwable) {
    LOG.error("Something about the hotkey failed: {}", e.withoutMessage())
    otherwise
}

internal val LOG = LoggerFactory.getLogger(GlobalHotkey::class.java)
