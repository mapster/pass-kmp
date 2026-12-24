package no.rosbach.pass

import no.rosbach.pass.tray.TrayStatus
import no.rosbach.pass.tray.createTray
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.io.TempDir
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.file.Path
import kotlin.io.path.createFile
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTime

/** Without a bus. */
@Timeout(10)
class BusConnectionTest {
    @TempDir
    lateinit var directory: Path

    private fun address(vararg env: Pair<String, String>) = sessionBusAddress(mapOf(*env)::get)

    @Test
    fun `the session bus is the one that is given, or that of the runtime directory`() {
        assertEquals("unix:path=/a", address("DBUS_SESSION_BUS_ADDRESS" to "unix:path=/a"))
        assertNull(address())
        assertNull(address("DBUS_SESSION_BUS_ADDRESS" to "", "XDG_RUNTIME_DIR" to "$directory"))
        val socket = directory.resolve("bus").createFile()
        assertEquals("unix:path=$socket", address("XDG_RUNTIME_DIR" to "$directory"))
    }

    @Test
    fun `without a session bus there is no tray`() {
        assertNull(createTray(Os.LINUX, { null }) {})
    }

    /** Neither starting nor ending takes long, whatever the bus does. */
    private fun assertHarmless(address: String) {
        val starting = measureTime {
            val tray = assertNotNull(createTray(Os.LINUX, mapOf("DBUS_SESSION_BUS_ADDRESS" to address)::get) {})
            tray.show(TrayStatus("", pinCached = true, attention = true))
            Thread.sleep(200)
            val closing = measureTime { tray.close() }
            assertTrue(closing < 1.5.seconds, "$closing")
        }
        assertTrue(starting < 2.seconds, "$starting")
    }

    @Test
    fun `a bus that isn't there or can't be understood is harmless`() {
        assertHarmless("unix:path=${directory.resolve("none")}")
        assertHarmless("nonsense")
        assertHarmless("tcp:host")
    }

    @Test
    fun `a bus that never answers is harmless`() {
        val socket = directory.resolve("silent")
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).use {
            it.bind(UnixDomainSocketAddress.of(socket))
            assertHarmless("unix:path=$socket")
        }
    }

    @Test
    fun `making a connection doesn't wait for it`() {
        val socket = directory.resolve("silent")
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).use {
            it.bind(UnixDomainSocketAddress.of(socket))
            lateinit var bus: BusConnection
            val time = measureTime { bus = BusConnection("test bus", "unix:path=$socket") {} }
            assertTrue(time < 500.milliseconds, "$time")
            bus.close()
        }
    }
}
