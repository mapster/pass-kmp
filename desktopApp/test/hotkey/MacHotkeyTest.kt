package no.rosbach.pass.hotkey

import kotlinx.coroutines.Deferred
import no.rosbach.pass.app.Hotkey
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import java.lang.foreign.Arena
import java.lang.foreign.Linker
import java.lang.foreign.MemorySegment
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** With a fake in the place of macOS, so it shows the threads and the order of the calls, not that they work. */
@Timeout(30)
class MacHotkeyTest {
    private class FakeCarbon : CarbonCalls {
        val main = Executors.newSingleThreadExecutor { Thread(it, "main").apply { isDaemon = true } }
        val calls = CopyOnWriteArrayList<String>()

        @Volatile
        var taken: Int? = null

        @Volatile
        var handlerStatus = 0

        @Volatile
        var press: (Int) -> Unit = {}
        @Volatile
        var onRegister: () -> Unit = {}
        private var refs = 0L

        private fun call(text: String) {
            check(Thread.currentThread().name == "main") { "Not on the main thread" }
            calls += text
        }

        override fun onMainThread(task: () -> Unit) = main.execute(task)
        override fun installHandler(onHotkey: (Int) -> Unit): Int {
            call("install")
            press = onHotkey
            return handlerStatus
        }

        override fun registerHotkey(key: Int, modifiers: Int, id: Int): CarbonHotkey {
            onRegister()
            call("register ${key.toString(16)} ${modifiers.toString(16)} $id")
            return if (key == taken) CarbonHotkey(-9878, MemorySegment.NULL)
            else CarbonHotkey(0, MemorySegment.ofAddress(++refs))
        }

        override fun unregisterHotkey(ref: MemorySegment): Int {
            call("unregister ${ref.address()}")
            return 0
        }

        /** Waits for what it has to do before this. */
        fun await() {
            main.submit {}.get(5, TimeUnit.SECONDS)
        }
    }

    private val native = FakeCarbon()
    private val presses = AtomicInteger()
    private val hotkey = MacHotkey(native) { presses.incrementAndGet() }

    @AfterEach
    fun close() {
        native.main.shutdownNow()
    }

    private fun register(text: String) = ask(text).answer()
    private fun ask(text: String?) = hotkey.register(text?.let { checkNotNull(Hotkey.parse(it)) })

    @Test
    fun `everything is on the main thread, with one handler, and replaces the one before`() {
        assertTrue(register("alt+meta+p"))
        assertTrue(register("ctrl+space"))
        assertTrue(hotkey.register(null).answer())
        assertTrue(hotkey.register(null).answer())

        val expected = listOf("install", "register 23 900 1", "unregister 1", "register 31 1000 2", "unregister 2")
        assertEquals(expected, native.calls)
    }

    @Test
    fun `one that another program has is refused, and the one before is gone`() {
        assertTrue(register("alt+meta+p"))
        native.taken = 0x31

        assertFalse(register("ctrl+space"))
        assertTrue(hotkey.register(null).answer())

        assertEquals(listOf("install", "register 23 900 1", "unregister 1", "register 31 1000 2"), native.calls)
    }

    @Test
    fun `without a handler there is no hotkey, and it is tried again`() {
        native.handlerStatus = -50
        assertFalse(register("alt+meta+p"))
        native.handlerStatus = 0
        assertTrue(register("alt+meta+p"))

        assertEquals(listOf("install", "install", "register 23 900 2"), native.calls)
    }

    @Test
    fun `only its own hotkey counts`() {
        assertTrue(register("alt+meta+p"))
        native.press(2)
        assertEquals(0, presses.get())
        native.press(1)
        assertEquals(1, presses.get())
    }

    /** Keeps the main thread busy for longer than anyone waited for it once, and then does [last] there. */
    private fun whileBusy(last: () -> Unit = {}, block: () -> Unit) {
        val goOn = CountDownLatch(1)
        native.main.execute {
            goOn.await()
            last()
        }
        block()
        Thread.sleep(1_100)
        goOn.countDown()
        native.await()
    }

    @Test
    fun `it is registered once a busy main thread gets to it`() {
        lateinit var answer: Deferred<Boolean>
        whileBusy { answer = ask("alt+meta+p").also { assertFalse(it.isCompleted) } }

        assertTrue(answer.answer())
        assertEquals(listOf("install", "register 23 900 1"), native.calls)
    }

    @Test
    fun `turned off while the main thread is busy, it does nothing, and is gone afterwards`() {
        assertTrue(register("alt+meta+p"))
        lateinit var answer: Deferred<Boolean>
        // A press that macOS had for the thread already comes before what was asked for.
        whileBusy(last = { native.press(1) }) { answer = ask(null).also { assertFalse(it.isCompleted) } }

        assertTrue(answer.answer())
        assertEquals(listOf("install", "register 23 900 1", "unregister 1"), native.calls)
        assertEquals(0, presses.get())
    }

    @Test
    fun `replaced while the main thread is busy, only the last one is registered`() {
        assertTrue(register("alt+meta+p"))
        lateinit var skipped: Deferred<Boolean>
        lateinit var last: Deferred<Boolean>
        whileBusy(last = { native.press(1) }) {
            skipped = ask("ctrl+f1")
            last = ask("ctrl+space")
        }

        assertFalse(skipped.answer())
        assertTrue(last.answer())
        val expected = listOf("install", "register 23 900 1", "unregister 1", "register 31 1000 2")
        assertEquals(expected, native.calls)
        assertEquals(0, presses.get())
        native.press(1)
        assertEquals(0, presses.get())
        native.press(2)
        assertEquals(1, presses.get())
    }

    @Test
    fun `one that isn't wanted any more once it is registered is taken back`() {
        lateinit var last: Deferred<Boolean>
        native.onRegister = { last = ask(null) }

        val _ = register("alt+meta+p")
        native.await()

        assertTrue(last.answer())
        assertEquals(listOf("install", "register 23 900 1", "unregister 1"), native.calls)
    }

    @Test
    fun `closing it doesn't wait for the main thread`() {
        assertTrue(register("alt+meta+p"))
        val goOn = CountDownLatch(1)
        native.main.execute { goOn.await() }

        hotkey.close()
        goOn.countDown()
        native.await()

        assertEquals("unregister 1", native.calls.last())
        assertFalse(register("alt+meta+p"))
        assertTrue(hotkey.register(null).answer())
    }

    /** These go through native code, as on macOS, but call back from this thread. */
    @Test
    fun `a failure never gets into native code`() {
        val events = mutableListOf<Int>()
        val event = MemorySegment.ofAddress(42)
        Arena.ofConfined().use { arena ->
            fun handle(callback: EventCallback): Int {
                val handler = Linker.nativeLinker().downcallHandle(callback.stub(arena), EventCallback.SIGNATURE)
                return handler.invokeWithArguments(MemorySegment.NULL, event, MemorySegment.NULL) as Int
            }

            fun id(signature: Int, id: Int) = { it: MemorySegment -> (signature to id).takeIf { _ -> it == event } }
            assertEquals(0, handle(EventCallback(id(SIGNATURE, 1)) { events += it }))
            assertEquals(listOf(1), events)
            // Others may handle these: a hotkey of another part of the process, and one without an ID.
            assertEquals(-9874, handle(EventCallback(id(1, 1)) { events += it }))
            assertEquals(-9874, handle(EventCallback({ null }) { events += it }))
            assertEquals(-9874, handle(EventCallback({ error("example") }) { events += it }))
            assertEquals(listOf(1), events)
            assertEquals(0, handle(EventCallback(id(SIGNATURE, 1)) { throw LinkageError("example") }))

            val tasks = MainThreadTasks()
            val run = Linker.nativeLinker().downcallHandle(tasks.stub(arena), MainThreadTasks.SIGNATURE)
            tasks.add { error("example") }
            tasks.add { events += 2 }
            repeat(3) { val _ = run.invokeWithArguments(MemorySegment.NULL) }
            assertEquals(listOf(1, 2), events)
        }
    }

    private companion object {
        const val SIGNATURE = 0x706B6D70 // pkmp
    }
}
