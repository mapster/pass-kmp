package no.rosbach.pass.hotkey

import no.rosbach.pass.app.Hotkey
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemoryLayout.PathElement.groupElement
import java.lang.foreign.MemorySegment
import java.lang.foreign.StructLayout
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.concurrent.thread

/**
 * The hotkey on Windows. A hotkey belongs to the thread that registers it, and only that one is told when it is pressed.
 * So there is a thread that does all of it, and waits for messages from Windows. Others give it an [Errand], and wake
 * it with a message of the app's own.
 *
 * Windows keeps F12 for debuggers, and combinations with the Windows key for itself, so those may be refused.
 *
 * **It has never run on Windows.** Its tests have a fake [User32Calls].
 */
internal class WindowsHotkey(private val native: User32Calls, private val onPressed: () -> Unit) : GlobalHotkey {
    private val errands = ConcurrentLinkedQueue<Errand>()

    @Volatile
    private var isClosed = false

    /** Null until the thread has a message queue, without which it can't be woken. */
    @Volatile
    private var threadId: Int? = null

    /** Only used on [thread]. */
    private var isRegistered = false

    private val thread = thread(name = "hotkey", isDaemon = true) {
        neverThrowing(Unit) {
            try {
                handleMessages()
            } finally {
                unregister()
            }
        }
    }

    private fun handleMessages() {
        native.makeQueue()
        threadId = native.currentThreadId()
        while (true) {
            // Before it waits, too, as nobody could wake it until now.
            while (true) (errands.poll() ?: break).run()
            if (isClosed) return
            val message = native.nextMessage() ?: return LOG.error("Windows has no more messages for the hotkey")
            if (message.type == WM_HOTKEY && message.parameter == ID.toLong()) neverThrowing(Unit, onPressed)
        }
    }

    private fun unregister() {
        if (!isRegistered) return
        isRegistered = false
        if (!native.unregisterHotkey(ID)) LOG.warn("Windows didn't take back the hotkey")
    }

    @Synchronized
    override fun register(hotkey: Hotkey?): Boolean {
        if (isClosed || !thread.isAlive) return hotkey == null
        val errand = Errand {
            // Windows would keep both.
            unregister()
            if (hotkey == null) return@Errand true
            isRegistered = native.registerHotkey(ID, windowsModifiers(hotkey), windowsKeyCode(hotkey))
            isRegistered
        }
        errands.add(errand)
        wake()
        return errand.await()
    }

    private fun wake() {
        // Without an ID, the thread looks before it waits.
        val id = threadId ?: return
        if (!native.post(id, WAKE)) LOG.warn("The thread for the hotkey can't be reached")
    }

    /** Waits for up to a second. */
    override fun close() {
        if (isClosed || !thread.isAlive) return
        isClosed = true
        neverThrowing(Unit, ::wake)
        thread.join(1_000)
    }

    private companion object {
        /** An application has 0x0000 to 0xBFFF to choose from. What the system registers has negative ones. */
        const val ID = 1

        /** https://learn.microsoft.com/en-us/windows/win32/inputdev/wm-hotkey */
        const val WM_HOTKEY = 0x0312

        /** `WM_APP`, the first one for an app itself: https://learn.microsoft.com/en-us/windows/win32/winmsg/wm-app */
        const val WAKE = 0x8000
    }
}

/** The virtual-key code: https://learn.microsoft.com/en-us/windows/win32/inputdev/virtual-key-codes */
internal fun windowsKeyCode(hotkey: Hotkey): Int {
    val key = hotkey.key
    return when {
        key == "space" -> 0x20 // VK_SPACE
        key.length > 1 -> 0x70 - 1 + key.drop(1).toInt() // VK_F1 is 0x70, and the others follow.
        else -> key.uppercase().single().code // 0x30 to 0x39 for digits, and 0x41 to 0x5A for letters.
    }
}

/** For `fsModifiers`: https://learn.microsoft.com/en-us/windows/win32/api/winuser/nf-winuser-registerhotkey */
internal fun windowsModifiers(hotkey: Hotkey): Int {
    var modifiers = 0x4000 // MOD_NOREPEAT
    if (hotkey.alt) modifiers = modifiers or 0x0001 // MOD_ALT
    if (hotkey.ctrl) modifiers = modifiers or 0x0002 // MOD_CONTROL
    if (hotkey.shift) modifiers = modifiers or 0x0004 // MOD_SHIFT
    if (hotkey.meta) modifiers = modifiers or 0x0008 // MOD_WIN
    return modifiers
}

/** `message` and `wParam` of a `MSG`. */
internal data class WindowsMessage(val type: Int, val parameter: Long)

/** What [WindowsHotkey] needs of Windows, always without a window. All but [post] is about the thread that calls. */
internal interface User32Calls {
    fun currentThreadId(): Int

    /** From then on, others can [post] to this thread. */
    fun makeQueue()
    fun registerHotkey(id: Int, modifiers: Int, key: Int): Boolean
    fun unregisterHotkey(id: Int): Boolean

    /** Waits for one. Null when there won't be any more. */
    fun nextMessage(): WindowsMessage?
    fun post(threadId: Int, message: Int): Boolean
}

/**
 * Making one looks everything up, and throws when something isn't there. **It has never run on Windows.**
 *
 * Every function is described at https://learn.microsoft.com/en-us/windows/win32/api/winuser/, except for
 * `GetCurrentThreadId`, which is in `processthreadsapi`.
 */
internal class User32 : User32Calls {
    // Neither is ever unloaded, nor is what is found in them.
    private val user32 = SymbolLookup.libraryLookup("user32", Arena.global())
    private val kernel32 = SymbolLookup.libraryLookup("kernel32", Arena.global())

    private val getCurrentThreadId = kernel32.function("GetCurrentThreadId", GET_CURRENT_THREAD_ID)
    private val peekMessage = user32.function("PeekMessageW", PEEK_MESSAGE)
    private val getMessage = user32.function("GetMessageW", GET_MESSAGE)
    private val postThreadMessage = user32.function("PostThreadMessageW", POST_THREAD_MESSAGE)
    private val registerHotKey = user32.function("RegisterHotKey", REGISTER_HOT_KEY)
    private val unregisterHotKey = user32.function("UnregisterHotKey", UNREGISTER_HOT_KEY)

    override fun currentThreadId() = getCurrentThreadId.invokeWithArguments() as Int

    /** As the page about `PostThreadMessageW` says. */
    override fun makeQueue() = Arena.ofConfined().use { arena ->
        val _ = peekMessage.invokeWithArguments(
            arena.allocate(MSG), MemorySegment.NULL, WM_USER, WM_USER, PM_NOREMOVE,
        )
    }

    override fun registerHotkey(id: Int, modifiers: Int, key: Int) =
        registerHotKey.invokeWithArguments(MemorySegment.NULL, id, modifiers, key) != 0

    override fun unregisterHotkey(id: Int) = unregisterHotKey.invokeWithArguments(MemorySegment.NULL, id) != 0

    override fun nextMessage(): WindowsMessage? = Arena.ofConfined().use { arena ->
        val message = arena.allocate(MSG)
        // 0 is for WM_QUIT, and -1 for an error.
        val result = getMessage.invokeWithArguments(message, MemorySegment.NULL, 0, 0) as Int
        if (result == 0 || result == -1) null
        else WindowsMessage(message.get(JAVA_INT, MESSAGE_OFFSET), message.get(JAVA_LONG, PARAMETER_OFFSET))
    }

    override fun post(threadId: Int, message: Int) =
        postThreadMessage.invokeWithArguments(threadId, message, 0L, 0L) != 0

    companion object {
        /**
         * https://learn.microsoft.com/en-us/windows/win32/api/winuser/ns-winuser-msg, with the types of
         * https://learn.microsoft.com/en-us/windows/win32/winprog/windows-data-types on a 64-bit system. `pt` is a
         * `POINT`, which has two `LONG`s.
         */
        val MSG: StructLayout = MemoryLayout.structLayout(
            ADDRESS.withName("hwnd"),
            JAVA_INT.withName("message"),
            MemoryLayout.paddingLayout(4),
            JAVA_LONG.withName("wParam"),
            JAVA_LONG.withName("lParam"),
            JAVA_INT.withName("time"),
            MemoryLayout.structLayout(JAVA_INT.withName("x"), JAVA_INT.withName("y")).withName("pt"),
            JAVA_INT.withName("lPrivate"),
        )
        private val MESSAGE_OFFSET = MSG.byteOffset(groupElement("message"))
        private val PARAMETER_OFFSET = MSG.byteOffset(groupElement("wParam"))

        /** https://learn.microsoft.com/en-us/windows/win32/winmsg/wm-user */
        private const val WM_USER = 0x0400
        private const val PM_NOREMOVE = 0x0000

        // BOOL, DWORD, UINT and int have 4 bytes. WPARAM and LPARAM are as long as an address.
        private val GET_CURRENT_THREAD_ID = FunctionDescriptor.of(JAVA_INT)
        private val PEEK_MESSAGE = FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT)
        private val GET_MESSAGE = FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_INT, JAVA_INT)
        private val POST_THREAD_MESSAGE = FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, JAVA_LONG, JAVA_LONG)
        private val REGISTER_HOT_KEY = FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, JAVA_INT)
        private val UNREGISTER_HOT_KEY = FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT)

        val SIGNATURES = listOf(
            GET_CURRENT_THREAD_ID, PEEK_MESSAGE, GET_MESSAGE, POST_THREAD_MESSAGE, REGISTER_HOT_KEY, UNREGISTER_HOT_KEY,
        )
    }
}

/** Throws when it isn't there. */
internal fun SymbolLookup.function(name: String, signature: FunctionDescriptor) =
    Linker.nativeLinker().downcallHandle(find(name).orElseThrow { NoSuchElementException(name) }, signature)
