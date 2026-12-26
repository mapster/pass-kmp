package no.rosbach.pass.hotkey

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Deferred
import no.rosbach.pass.Os
import no.rosbach.pass.app.Hotkey
import no.rosbach.pass.app.withoutMessage
import org.slf4j.LoggerFactory

/** A key that the app is told about whatever program has the focus. It can be called from any thread. */
interface GlobalHotkey : AutoCloseable {
    /**
     * Asks for [hotkey] instead of the one before, or for none. Doesn't wait: from now on, the one before does nothing,
     * and the system takes it back when the thread for that gets to it.
     *
     * The answer comes then, however late, and is whether it is as asked for. It is false when another program has the
     * hotkey, the system refuses, or something else was asked for before the system got to it. There is none then.
     */
    fun register(hotkey: Hotkey?): Deferred<Boolean>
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
        override fun register(hotkey: Hotkey?) = CompletableDeferred(hotkey == null)
        override fun close() = Unit
    }
}

/**
 * Sees to it that the hotkey that was asked for last is the one that the system has, on the one thread where the system
 * wants that done. That thread may be busy, so what was asked for only counts if nothing else was since.
 */
internal abstract class LastHotkey(private val onPressed: () -> Unit) : GlobalHotkey {
    private class Request(val hotkey: Hotkey?) {
        val answer = CompletableDeferred<Boolean>()
    }

    /** What was asked for last. */
    @Volatile
    private var last = Request(null)

    @Volatile
    protected var isClosed = false
        private set

    /** This and the two below are only used on the system's thread. It is what the system was told of last. */
    private var handled = last

    /** Each has a new ID, so that a press of one from before can be told from one of the next. */
    private var id = 0
    private var isRegistered = false

    override fun register(hotkey: Hotkey?): Deferred<Boolean> {
        val request = Request(hotkey)
        synchronized(this) {
            if (isClosed) return CompletableDeferred(hotkey == null)
            replaceLast(request)
        }
        // When this fails, what is asked for stays, and is done the next time that the thread is there.
        neverThrowing(Unit, ::wake)
        return request.answer
    }

    private fun replaceLast(request: Request) {
        val before = last
        last = request
        val _ = before.answer.complete(false)
    }

    /** Has the system's thread call [apply] soon. */
    protected abstract fun wake()

    /** Whether the system takes [hotkey], and tells of it with [id]. Only called when it has none. */
    protected abstract fun put(id: Int, hotkey: Hotkey): Boolean

    /** Has the system forget the one that it took with [id]. */
    protected abstract fun takeBack(id: Int)

    /** On the system's thread: does what was asked for last, if that is new. Never throws. */
    protected fun apply() {
        while (handled !== last) {
            val request = last
            handled = request
            unregister()
            if (request.hotkey != null) {
                id = id % MAX_ID + 1
                isRegistered = neverThrowing(false) { put(id, request.hotkey) }
            }
            val _ = request.answer.complete(request.hotkey == null || isRegistered)
        }
    }

    private fun unregister() {
        if (!isRegistered) return
        isRegistered = false
        neverThrowing(Unit) { takeBack(id) }
    }

    /** On the system's thread: the one with [id] was pressed. It may not be wanted any more. Never throws. */
    protected fun pressed(id: Int) {
        if (isRegistered && id == this.id && handled === last) neverThrowing(Unit, onPressed)
    }

    /** From now on there is none, once [apply] has been called. Returns false when that is so already. */
    protected fun end(): Boolean = synchronized(this) {
        if (isClosed) return false
        isClosed = true
        replaceLast(Request(null))
        true
    }

    private companion object {
        /** Windows leaves 0x0000 to 0xBFFF to applications, see `RegisterHotKey`. macOS takes any. */
        const val MAX_ID = 0xBFFF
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
