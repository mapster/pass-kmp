package no.rosbach.pass

import no.rosbach.pass.DesktopFixture.Companion.until
import org.freedesktop.dbus.DBusPath
import org.freedesktop.dbus.connections.impl.DBusConnection
import org.freedesktop.dbus.connections.impl.DBusConnectionBuilder
import org.freedesktop.dbus.exceptions.DBusExecutionException
import org.freedesktop.dbus.types.UInt32
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Tag
import org.junit.jupiter.api.Timeout
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals

@Timeout(20)
class DbusSleepWatcherTest {
    private val away = AtomicInteger()

    @Test
    fun `it counts when logind says that the computer will sleep or the session locks`() {
        val signals = SleepSignals({ ":1.1" }) { away.incrementAndGet() }
        signals.onSleep(":1.1", begins = true)
        assertEquals(1, away.get())
        signals.onSleep(":1.1", begins = false)
        assertEquals(1, away.get())
        signals.onLock(":1.1")
        assertEquals(2, away.get())
    }

    @Test
    fun `signals from others don't count`() {
        val signals = SleepSignals({ ":1.1" }) { away.incrementAndGet() }
        signals.onSleep(":1.2", begins = true)
        signals.onLock(":1.2")
        signals.onLock(null)
        assertEquals(0, away.get())
    }

    @Test
    fun `once logind was looked up, its signals count without asking the bus`() {
        var lookups = 0
        val signals = SleepSignals({ ":1.1".also { lookups++ } }) { away.incrementAndGet() }
        signals.lookUp()
        signals.onSleep(":1.1", begins = true)
        signals.onLock(":1.1")
        assertEquals(2, away.get())
        assertEquals(1, lookups)
    }

    @Test
    fun `when logind can't be looked up, a signal counts to be safe`() {
        val signals = SleepSignals({ null }) { away.incrementAndGet() }
        signals.lookUp()
        signals.onSleep(":1.2", begins = true)
        assertEquals(1, away.get())
        signals.onLock(null)
        assertEquals(2, away.get())
        signals.onSleep(":1.2", begins = false)
        assertEquals(2, away.get())
    }

    @Test
    fun `logind may be restarted`() {
        var logind = ":1.1"
        val signals = SleepSignals({ logind }) { away.incrementAndGet() }
        signals.onLock(":1.1")
        logind = ":1.7"
        signals.onLock(":1.7")
        assertEquals(2, away.get())
        signals.onLock(":1.1")
        assertEquals(2, away.get())
    }

    private class FakeLogind : LogindManager {
        override fun getObjectPath() = "/org/freedesktop/login1"
        override fun GetSession(id: String) =
            if (id == "7") DBusPath("/session/_7") else throw DBusExecutionException("No session '$id' known")
        override fun GetSessionByPID(pid: UInt32) =
            if (pid.toLong() == ProcessHandle.current().pid()) DBusPath("/session/_8")
            else throw DBusExecutionException("Not this process")
    }

    /** With a logind of its own, on the private session's bus. Never on the system bus. */
    private fun withLogind(sessionId: String?, block: (logind: DBusConnection, other: DBusConnection) -> Unit) {
        assumeTrue(System.getenv("PASSKMP_UI_SESSION") == "1")
        val address = System.getenv("DBUS_SESSION_BUS_ADDRESS")
        fun connect() = DBusConnectionBuilder.forAddress(address).withShared(false).build()
        connect().use { logind ->
            logind.exportObject(FakeLogind())
            logind.requestBusName("org.freedesktop.login1")
            connect().use { other ->
                DbusSleepWatcher(address, sessionId) { away.incrementAndGet() }.use {
                    // It has no other sign of being ready.
                    until("it listens") {
                        logind.sendMessage(LogindManager.PrepareForSleep("/org/freedesktop/login1", true))
                        Thread.sleep(50)
                        away.get() > 0
                    }
                    Thread.sleep(300)
                    away.set(0)
                    block(logind, other)
                }
            }
        }
    }

    @Test
    @Tag("sway")
    fun `it hears logind on the bus, and nobody else`() = withLogind("7") { logind, other ->
        other.sendMessage(LogindManager.PrepareForSleep("/org/freedesktop/login1", true))
        other.sendMessage(LogindSession.Lock("/session/_7"))
        logind.sendMessage(LogindSession.Lock("/session/_8"))
        logind.sendMessage(LogindManager.PrepareForSleep("/org/freedesktop/login1", false))
        Thread.sleep(300)
        assertEquals(0, away.get())

        logind.sendMessage(LogindSession.Lock("/session/_7"))
        until("the session is locked") { away.get() == 1 }
        logind.sendMessage(LogindManager.PrepareForSleep("/org/freedesktop/login1", true))
        until("the computer sleeps") { away.get() == 2 }
    }

    @Test
    @Tag("sway")
    fun `without a session that is known, the one of the process counts`() = withLogind("gone") { logind, _ ->
        logind.sendMessage(LogindSession.Lock("/session/_8"))
        until("the session is locked") { away.get() == 1 }
    }
}
