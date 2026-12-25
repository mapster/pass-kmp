package no.rosbach.pass.hotkey

import no.rosbach.pass.app.Hotkey
import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.MemoryLayout
import java.lang.foreign.MemorySegment
import java.lang.foreign.StructLayout
import java.lang.foreign.SymbolLookup
import java.lang.foreign.ValueLayout.ADDRESS
import java.lang.foreign.ValueLayout.JAVA_INT
import java.lang.foreign.ValueLayout.JAVA_LONG
import java.lang.invoke.MethodHandles
import java.lang.invoke.MethodType
import java.util.concurrent.ConcurrentLinkedQueue

/**
 * The hotkey on macOS, with Carbon. That isn't thread safe, so everything is done on the main thread, which is the one
 * where AppKit, and with it AWT, gets its events. The handler for the hotkey stays for as long as the process runs.
 *
 * It takes a hotkey for itself, as macOS otherwise lets several programs have the same one, and tells nobody.
 *
 * **It has never run on macOS.** Its tests have a fake [CarbonCalls].
 */
internal class MacHotkey(private val native: CarbonCalls, private val onPressed: () -> Unit) : GlobalHotkey {
    @Volatile
    private var isClosed = false

    /** This and [registered] are only used on the main thread. */
    private var hasHandler = false
    private var registered: MemorySegment? = null

    @Synchronized
    override fun register(hotkey: Hotkey?): Boolean {
        if (isClosed) return hotkey == null
        val errand = Errand { replace(hotkey) }
        neverThrowing(Unit) { native.onMainThread(errand::run) }
        return errand.await()
    }

    private fun replace(hotkey: Hotkey?): Boolean {
        unregister()
        if (hotkey == null) return true
        // It may have been closed while this waited, and nobody would take it back.
        if (isClosed) return false
        if (!hasHandler) {
            val status = native.installHandler { if (it == ID) onPressed() }
            if (status != NO_ERROR) return false.also { LOG.warn("macOS takes no handler for a hotkey: {}", status) }
            hasHandler = true
        }
        val result = native.registerHotkey(macKeyCode(hotkey), macModifiers(hotkey), ID)
        if (result.status != NO_ERROR) {
            LOG.info("macOS refuses the hotkey: {}", result.status)
            return false
        }
        registered = result.ref
        return true
    }

    private fun unregister() {
        val ref = registered ?: return
        registered = null
        val status = native.unregisterHotkey(ref)
        if (status != NO_ERROR) LOG.warn("macOS didn't take back the hotkey: {}", status)
    }

    /** Doesn't wait for it: the main thread may be waiting for the app to end, and macOS then does it by itself. */
    override fun close() {
        if (isClosed) return
        isClosed = true
        neverThrowing(Unit) { native.onMainThread { neverThrowing(Unit, ::unregister) } }
    }

    private companion object {
        const val ID = 1
    }
}

/**
 * Which key it is on a keyboard, from `HIToolbox/Events.h` in Apple's SDK, where it is called `kVK_ANSI_A` and so on.
 * They are places, named after what a US keyboard has there. So where a keyboard has its letters elsewhere, such as a
 * French one, some hotkeys are on other keys than their letters.
 */
internal fun macKeyCode(hotkey: Hotkey): Int = MAC_KEYS.getValue(hotkey.key)

private val MAC_KEYS = mapOf(
    "a" to 0x00, "s" to 0x01, "d" to 0x02, "f" to 0x03, "h" to 0x04, "g" to 0x05, "z" to 0x06, "x" to 0x07,
    "c" to 0x08, "v" to 0x09, "b" to 0x0B, "q" to 0x0C, "w" to 0x0D, "e" to 0x0E, "r" to 0x0F, "y" to 0x10,
    "t" to 0x11, "o" to 0x1F, "u" to 0x20, "i" to 0x22, "p" to 0x23, "l" to 0x25, "j" to 0x26, "k" to 0x28,
    "n" to 0x2D, "m" to 0x2E,
    "1" to 0x12, "2" to 0x13, "3" to 0x14, "4" to 0x15, "6" to 0x16, "5" to 0x17, "9" to 0x19, "7" to 0x1A,
    "8" to 0x1C, "0" to 0x1D,
    "space" to 0x31, // kVK_Space
    "f1" to 0x7A, "f2" to 0x78, "f3" to 0x63, "f4" to 0x76, "f5" to 0x60, "f6" to 0x61, "f7" to 0x62, "f8" to 0x64,
    "f9" to 0x65, "f10" to 0x6D, "f11" to 0x67, "f12" to 0x6F, // kVK_F1 and so on
)

/** For `inHotKeyModifiers`, from `HIToolbox/Events.h`. */
internal fun macModifiers(hotkey: Hotkey): Int {
    var modifiers = 0
    if (hotkey.meta) modifiers = modifiers or (1 shl 8) // cmdKey
    if (hotkey.shift) modifiers = modifiers or (1 shl 9) // shiftKey
    if (hotkey.alt) modifiers = modifiers or (1 shl 11) // optionKey
    if (hotkey.ctrl) modifiers = modifiers or (1 shl 12) // controlKey
    return modifiers
}

/** An `OSStatus`, and an `EventHotKeyRef` when that is [NO_ERROR]. */
internal data class CarbonHotkey(val status: Int, val ref: MemorySegment)

/** What [MacHotkey] needs of macOS. All but [onMainThread] is only for the main thread, and gives an `OSStatus`. */
internal interface CarbonCalls {
    /** Does it later, in the order that it gets them. */
    fun onMainThread(task: () -> Unit)

    /** [onHotkey] gets the ID of one that is pressed. */
    fun installHandler(onHotkey: (Int) -> Unit): Int
    fun registerHotkey(key: Int, modifiers: Int, id: Int): CarbonHotkey
    fun unregisterHotkey(ref: MemorySegment): Int
}

/**
 * Making one looks everything up, and throws when something isn't there. Only make one, as what macOS calls back stays
 * until the process ends. **It has never run on macOS.**
 *
 * There is no reference for this on Apple's site any more, so it is from the headers in the macOS 11.3 SDK:
 * `CarbonEvents.h`, `CarbonEventsCore.h` and `Events.h` in Carbon's `HIToolbox`, and `dispatch/queue.h`. They can be
 * read at https://github.com/phracker/MacOSX-SDKs/tree/master/MacOSX11.3.sdk.
 */
internal class Carbon : CarbonCalls {
    // By text and not as a Path, since Java wants a file for that. macOS 11 and later have these without a file.
    private val carbon =
        SymbolLookup.libraryLookup("/System/Library/Frameworks/Carbon.framework/Carbon", Arena.global())
    private val system = SymbolLookup.libraryLookup("/usr/lib/libSystem.B.dylib", Arena.global())

    private val dispatchAsync = system.function("dispatch_async_f", DISPATCH_ASYNC)

    /** What `dispatch_get_main_queue` gives. That is only in the header, and is the address of this. */
    private val mainQueue = system.find("_dispatch_main_q").orElseThrow { NoSuchElementException("_dispatch_main_q") }
    private val getEventTarget = carbon.function("GetApplicationEventTarget", GET_EVENT_TARGET)
    private val installEventHandler = carbon.function("InstallEventHandler", INSTALL_EVENT_HANDLER)
    private val getEventParameter = carbon.function("GetEventParameter", GET_EVENT_PARAMETER)
    private val registerEventHotKey = carbon.function("RegisterEventHotKey", REGISTER_HOT_KEY)
    private val unregisterEventHotKey = carbon.function("UnregisterEventHotKey", UNREGISTER_HOT_KEY)

    private val tasks = MainThreadTasks()
    private val runTask = tasks.stub(Arena.global())

    override fun onMainThread(task: () -> Unit) {
        tasks.add(task)
        val _ = dispatchAsync.invokeWithArguments(mainQueue, MemorySegment.NULL, runTask)
    }

    private fun eventTarget() = getEventTarget.invokeWithArguments() as MemorySegment

    override fun installHandler(onHotkey: (Int) -> Unit): Int = Arena.ofConfined().use { arena ->
        val type = arena.allocate(EVENT_TYPE_SPEC)
        type.setAtIndex(JAVA_INT, 0, fourCharCode("keyb")) // kEventClassKeyboard
        type.setAtIndex(JAVA_INT, 1, 5) // kEventHotKeyPressed
        // It is never removed, so it has to be there for good.
        val handler = EventCallback(::readId, onHotkey).stub(Arena.global())
        installEventHandler.invokeWithArguments(
            eventTarget(), handler, 1L, type, MemorySegment.NULL, MemorySegment.NULL,
        ) as Int
    }

    /** The signature and the ID of the hotkey that [event] is about. */
    private fun readId(event: MemorySegment): Pair<Int, Int>? = Arena.ofConfined().use { arena ->
        val id = arena.allocate(EVENT_HOT_KEY_ID)
        val status = getEventParameter.invokeWithArguments(
            event,
            fourCharCode("----"), // kEventParamDirectObject
            fourCharCode("hkid"), // typeEventHotKeyID
            MemorySegment.NULL, id.byteSize(), MemorySegment.NULL, id,
        )
        if (status == NO_ERROR) id.getAtIndex(JAVA_INT, 0) to id.getAtIndex(JAVA_INT, 1) else null
    }

    override fun registerHotkey(key: Int, modifiers: Int, id: Int): CarbonHotkey = Arena.ofConfined().use { arena ->
        val hotkeyId = arena.allocate(EVENT_HOT_KEY_ID)
        hotkeyId.setAtIndex(JAVA_INT, 0, EventCallback.OWN_SIGNATURE)
        hotkeyId.setAtIndex(JAVA_INT, 1, id)
        val ref = arena.allocate(ADDRESS)
        val status = registerEventHotKey.invokeWithArguments(
            key, modifiers, hotkeyId, eventTarget(), EXCLUSIVE, ref,
        ) as Int
        CarbonHotkey(status, ref.get(ADDRESS, 0))
    }

    override fun unregisterHotkey(ref: MemorySegment) = unregisterEventHotKey.invokeWithArguments(ref) as Int

    companion object {
        /** `kEventHotKeyExclusive`. It is refused when another program has the hotkey, with `eventHotKeyExistsErr`. */
        private const val EXCLUSIVE = 1

        /** Two `UInt32`s, so the header's `pragma pack(2)` changes nothing about where they are. */
        val EVENT_HOT_KEY_ID: StructLayout =
            MemoryLayout.structLayout(JAVA_INT.withName("signature"), JAVA_INT.withName("id"))
        val EVENT_TYPE_SPEC: StructLayout =
            MemoryLayout.structLayout(JAVA_INT.withName("eventClass"), JAVA_INT.withName("eventKind"))

        // OSStatus, OSType, UInt32 and OptionBits have 4 bytes, and ItemCount and ByteCount 8. Refs are addresses.
        private val DISPATCH_ASYNC = FunctionDescriptor.ofVoid(ADDRESS, ADDRESS, ADDRESS)
        private val GET_EVENT_TARGET = FunctionDescriptor.of(ADDRESS)
        private val INSTALL_EVENT_HANDLER =
            FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, JAVA_LONG, ADDRESS, ADDRESS, ADDRESS)
        private val GET_EVENT_PARAMETER =
            FunctionDescriptor.of(JAVA_INT, ADDRESS, JAVA_INT, JAVA_INT, ADDRESS, JAVA_LONG, ADDRESS, ADDRESS)
        private val REGISTER_HOT_KEY =
            FunctionDescriptor.of(JAVA_INT, JAVA_INT, JAVA_INT, EVENT_HOT_KEY_ID, ADDRESS, JAVA_INT, ADDRESS)
        private val UNREGISTER_HOT_KEY = FunctionDescriptor.of(JAVA_INT, ADDRESS)

        val SIGNATURES = listOf(
            DISPATCH_ASYNC, GET_EVENT_TARGET, INSTALL_EVENT_HANDLER, GET_EVENT_PARAMETER, REGISTER_HOT_KEY,
            UNREGISTER_HOT_KEY,
        )
    }
}

/**
 * What macOS calls for a hotkey, as an `EventHandlerProcPtr`. [readId] gives the signature and the ID in an event, and
 * [onHotkey] gets the ID when the signature is the app's.
 */
internal class EventCallback(
    private val readId: (event: MemorySegment) -> Pair<Int, Int>?,
    private val onHotkey: (Int) -> Unit,
) {
    /** Never throws, as that would end the process. What isn't for the app is left to others. */
    @Suppress("unused", "UNUSED_PARAMETER") // It is found by its name, and called as macOS does.
    private fun call(next: MemorySegment, event: MemorySegment, data: MemorySegment): Int {
        val [signature, id] = neverThrowing(null) { readId(event) } ?: return NOT_HANDLED
        if (signature != OWN_SIGNATURE) return NOT_HANDLED
        neverThrowing(Unit) { onHotkey(id) }
        return NO_ERROR
    }

    /** It can be called for as long as [arena] is open. */
    fun stub(arena: Arena): MemorySegment {
        val address = MemorySegment::class.java
        val type = MethodType.methodType(Int::class.javaPrimitiveType, address, address, address)
        val method = MethodHandles.lookup().bind(this, "call", type)
        return Linker.nativeLinker().upcallStub(method, SIGNATURE, arena)
    }

    companion object {
        /** Tells the app's hotkeys from others in the same process. Any four letters will do. */
        val OWN_SIGNATURE = fourCharCode("pkmp")

        val SIGNATURE: FunctionDescriptor = FunctionDescriptor.of(JAVA_INT, ADDRESS, ADDRESS, ADDRESS)

        /** `eventNotHandledErr` */
        private const val NOT_HANDLED = -9874
    }
}

/** What waits for the main thread, which calls the [stub] once for each, as a `dispatch_function_t`. */
internal class MainThreadTasks {
    private val waiting = ConcurrentLinkedQueue<() -> Unit>()

    fun add(task: () -> Unit) {
        waiting.add(task)
    }

    /** Never throws, as that would end the process. */
    @Suppress("unused", "UNUSED_PARAMETER") // It is found by its name, and called as macOS does.
    private fun runNext(context: MemorySegment) = neverThrowing(Unit) { waiting.poll()?.invoke() ?: Unit }

    /** It can be called for as long as [arena] is open. */
    fun stub(arena: Arena): MemorySegment {
        val type = MethodType.methodType(Void.TYPE, MemorySegment::class.java)
        val method = MethodHandles.lookup().bind(this, "runNext", type)
        return Linker.nativeLinker().upcallStub(method, SIGNATURE, arena)
    }

    companion object {
        val SIGNATURE: FunctionDescriptor = FunctionDescriptor.ofVoid(ADDRESS)
    }
}

/** `noErr` */
internal const val NO_ERROR = 0

/** An `OSType`, which the headers write as `'keyb'`: the first letter is the highest byte. */
internal fun fourCharCode(text: String): Int {
    require(text.length == 4)
    return text.fold(0) { code, letter -> (code shl 8) or letter.code }
}
