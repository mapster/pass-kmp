package no.rosbach.pass.ipc

import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.exists
import kotlin.io.path.getPosixFilePermissions
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.setPosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

@Timeout(20)
class CommandsTest {
    @TempDir
    lateinit var directory: Path

    private val socket by lazy { directory.resolve("passkmp.sock") }
    private val received = LinkedBlockingQueue<Command>()
    private val open = mutableListOf<AutoCloseable>()

    @AfterEach
    fun close() = open.reversed().forEach { it.close() }

    private fun listen() = CommandServer(socket, received::add).also { open += it }

    private fun next(): Command? = received.poll(5, TimeUnit.SECONDS)

    /** Sends [bytes] and stays connected. */
    private fun client(bytes: String) = SocketChannel.open(UnixDomainSocketAddress.of(socket)).also {
        open += it
        it.write(ByteBuffer.wrap(bytes.encodeToByteArray()))
    }

    @Test
    fun `a command arrives`() {
        listen()

        assertTrue(sendCommand(socket, Command.QUICK))
        assertEquals(Command.QUICK, next())
        assertTrue(sendCommand(socket, Command.OPEN))
        assertEquals(Command.OPEN, next())
    }

    @Test
    fun `a command that comes in pieces, and one that isn't ended, arrive`() {
        listen()

        val pieces = client("qu")
        Thread.sleep(50)
        pieces.write(ByteBuffer.wrap("ick\nopen\n".encodeToByteArray()))
        assertEquals(Command.QUICK, next())
        client("open").shutdownOutput()
        assertEquals(Command.OPEN, next())
        assertNull(received.poll())
    }

    @Test
    fun `a socket left by a crash is replaced`() {
        // Closing it leaves the file, as a crash does.
        ServerSocketChannel.open(StandardProtocolFamily.UNIX).bind(UnixDomainSocketAddress.of(socket)).close()
        assertTrue(socket.exists())
        assertFalse(sendCommand(socket, Command.QUICK))

        listen()

        assertTrue(sendCommand(socket, Command.QUICK))
        assertEquals(Command.QUICK, next())
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "Windows has other permissions")
    fun `the socket is 0600`() {
        // So that only the socket itself keeps others out.
        directory.setPosixFilePermissions(PosixFilePermissions.fromString("rwxrwxrwx"))
        listen()

        assertEquals("rw-------", PosixFilePermissions.toString(socket.getPosixFilePermissions()))
        assertEquals(listOf(socket), directory.listDirectoryEntries())
    }

    @Test
    fun `an unknown command, a long line and a silent client are ignored, and the next command still works`() {
        listen()

        client("nonsense\n")
        client("quick" + " ".repeat(5000) + "\n")
        client("QUICK\n")
        client("\n")
        client("")
        client("quick")

        assertTrue(sendCommand(socket, Command.OPEN))
        assertEquals(Command.OPEN, next())
        assertNull(received.poll())
    }

    @Test
    fun `a command that fails doesn't stop the next one`() {
        open += CommandServer(socket) { command ->
            received += command
            if (command == Command.QUICK) error("test")
        }

        assertTrue(sendCommand(socket, Command.QUICK))
        assertTrue(sendCommand(socket, Command.OPEN))

        assertEquals(Command.QUICK, next())
        assertEquals(Command.OPEN, next())
    }

    @Test
    fun `nothing listens after close`() {
        val server = listen()
        // It is being read from then.
        client("")

        server.close()

        assertFalse(socket.exists())
        assertFalse(sendCommand(socket, Command.QUICK))
        assertNull(received.poll(100, TimeUnit.MILLISECONDS))
        server.close()
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "Windows has other permissions")
    fun `the directory of the socket is made for its owner only`() {
        val made = directory.resolve("a/b")
        open += CommandServer(made.resolve("passkmp.sock"), received::add)

        assertEquals("rwx------", PosixFilePermissions.toString(made.getPosixFilePermissions()))
    }

    @Test
    fun `a path that is too long is an error, and leaves nothing behind`() {
        val long = directory.resolve("x".repeat(100)).resolve("passkmp.sock")

        val error = assertFailsWith<IOException> { CommandServer(long, received::add) }

        assertTrue(error.message.orEmpty().contains("too long"), error.message)
        assertEquals(emptyList(), directory.listDirectoryEntries())
        assertFalse(sendCommand(long, Command.QUICK))
    }

    @Test
    fun `the longest path that is taken works`() {
        // `ClientTest` in `quick` has the same number.
        assertEquals(102, MAX_SOCKET_PATH_BYTES)
        val room = MAX_SOCKET_PATH_BYTES - "$directory//passkmp.sock".length
        fun socketIn(length: Int) = directory.resolve("x".repeat(length)).resolve("passkmp.sock")
        open += CommandServer(socketIn(room), received::add)

        assertTrue(sendCommand(socketIn(room), Command.QUICK))
        assertEquals(Command.QUICK, next())
        assertFailsWith<IOException> { CommandServer(socketIn(room + 1), received::add) }
    }
}
