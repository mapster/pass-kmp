package no.rosbach.pass.hotkey

import no.rosbach.pass.DesktopFixture.Companion.until
import no.rosbach.pass.app.Hotkey
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** With a fake in the place of Windows, so it shows the threads and the order of the calls, not that they work. */
@Timeout(30)
class WindowsHotkeyTest {
    /** A thread has a queue only once it has asked for one, and hotkeys belong to the thread, as on Windows. */
    private class FakeUser32 : User32Calls {
        val messages = LinkedBlockingQueue<WindowsMessage>()
        val calls = CopyOnWriteArrayList<String>()
        val threads = CopyOnWriteArrayList<Thread>()

        @Volatile
        var hasQueue = false

        @Volatile
        var taken: Int? = null

        @Volatile
        var failure: Throwable? = null

        @Volatile
        var onRegister: () -> Unit = {}

        private fun call(text: String) {
            calls += text
            threads += Thread.currentThread()
            failure?.let { throw it }
        }

        override fun currentThreadId() = 7
        override fun makeQueue() {
            hasQueue = true
        }

        override fun registerHotkey(id: Int, modifiers: Int, key: Int): Boolean {
            onRegister()
            call("register $id ${modifiers.toString(16)} ${key.toString(16)}")
            return key != taken
        }

        override fun unregisterHotkey(id: Int): Boolean {
            call("unregister $id")
            return true
        }

        override fun nextMessage(): WindowsMessage? = messages.take().takeIf { it != END }
        override fun post(threadId: Int, message: Int): Boolean {
            if (threadId != 7 || !hasQueue) return false
            messages.add(WindowsMessage(message, 0))
            return true
        }
    }

    private val native = FakeUser32()
    private val presses = AtomicInteger()

    @Volatile
    private var onPressed: () -> Unit = {}
    private val hotkey by lazy {
        WindowsHotkey(native) {
            presses.incrementAndGet()
            onPressed()
        }
    }

    @AfterEach
    fun close() = hotkey.close()

    private fun register(text: String) = ask(text).answer()
    private fun ask(text: String?) = hotkey.register(text?.let { checkNotNull(Hotkey.parse(it)) })

    @Test
    fun `it registers on one thread of its own, and replaces the one before`() {
        assertTrue(register("ctrl+alt+p"))
        assertTrue(register("meta+space"))
        assertTrue(hotkey.register(null).answer())
        assertTrue(hotkey.register(null).answer())

        assertEquals(listOf("register 1 4003 50", "unregister 1", "register 2 4008 20", "unregister 2"), native.calls)
        val thread = native.threads.distinct().single()
        assertTrue(thread != Thread.currentThread() && thread.isDaemon)
    }

    @Test
    fun `one that another program has is refused, and the one before is gone`() {
        assertTrue(register("ctrl+alt+p"))
        native.taken = 0x20

        assertFalse(register("meta+space"))
        assertTrue(hotkey.register(null).answer())

        assertEquals(listOf("register 1 4003 50", "unregister 1", "register 2 4008 20"), native.calls)
        assertTrue(register("ctrl+alt+p"))
    }

    @Test
    fun `it is only told about its own hotkey`() {
        assertTrue(register("ctrl+alt+p"))
        // A message for others, and a hotkey of the system.
        native.messages.add(WindowsMessage(0x0113, 1))
        native.messages.add(WindowsMessage(0x0312, -1))
        native.messages.add(WindowsMessage(0x0312, 1))
        native.messages.add(WindowsMessage(0x0312, 1))

        until("it is pressed") { presses.get() == 2 }
        assertTrue(hotkey.register(null).answer())
        assertEquals(2, presses.get())
    }

    @Test
    fun `a press from before a change does nothing after it`() {
        assertTrue(register("ctrl+alt+p"))
        assertTrue(register("meta+space"))
        native.messages.add(WindowsMessage(0x0312, 1))
        // The thread is done with that once it has taken this one, which means nothing to it.
        native.messages.add(WindowsMessage(0x0113, 0))
        until("it is handled") { native.messages.isEmpty() }
        assertEquals(0, presses.get())
        native.messages.add(WindowsMessage(0x0312, 2))
        until("it is pressed") { presses.get() == 1 }
    }

    @Test
    fun `what was asked for last counts, however long the thread takes`() {
        assertTrue(register("ctrl+alt+p"))
        val [reached, goOn] = CountDownLatch(1) to CountDownLatch(1)
        native.onRegister = {
            reached.countDown()
            goOn.await()
        }
        val late = ask("ctrl+f1")
        reached.await()
        val skipped = ask("ctrl+f2")
        val last = ask(null)
        native.messages.add(WindowsMessage(0x0312, 2))
        // Longer than anyone waited for it once.
        Thread.sleep(1_100)
        assertFalse(last.isCompleted)
        goOn.countDown()

        assertTrue(last.answer())
        assertFalse(skipped.answer())
        assertTrue(late.isCompleted)
        assertEquals(listOf("register 1 4003 50", "unregister 1", "register 2 4002 70", "unregister 2"), native.calls)
        assertEquals(0, presses.get())
    }

    @Test
    fun `a failure when it is pressed doesn't end it`() {
        assertTrue(register("ctrl+alt+p"))
        onPressed = { error("example") }

        repeat(2) { native.messages.add(WindowsMessage(0x0312, 1)) }

        until("it is pressed again") { presses.get() == 2 }
        assertTrue(register("meta+space"))
    }

    @Test
    fun `a failure of a call is a refusal`() {
        native.failure = UnsatisfiedLinkError("example")

        assertFalse(register("ctrl+alt+p"))

        native.failure = null
        assertTrue(register("ctrl+alt+p"))
    }

    @Test
    fun `closing it unregisters on the same thread, and ends that`() {
        assertTrue(register("ctrl+alt+p"))

        hotkey.close()
        hotkey.close()

        assertEquals("unregister 1", native.calls.last())
        assertFalse(native.threads.distinct().single().isAlive)
        assertFalse(register("ctrl+alt+p"))
        assertTrue(hotkey.register(null).answer())
    }

    @Test
    fun `when Windows gives no more messages, there is no hotkey`() {
        assertTrue(register("ctrl+alt+p"))
        native.messages.add(END)

        until("it has ended") { !native.threads.first().isAlive }
        assertEquals("unregister 1", native.calls.last())
        assertFalse(register("ctrl+alt+p"))
    }

    private companion object {
        val END = WindowsMessage(0x0012, 0)
    }
}
