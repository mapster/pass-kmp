package no.rosbach.pass.ipc

import no.rosbach.pass.app.withoutMessage
import org.slf4j.LoggerFactory
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SelectionKey
import java.nio.channels.Selector
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import kotlin.concurrent.thread
import kotlin.random.Random

/** What another process can ask of the app. It only opens windows. */
enum class Command(val wire: String) { QUICK("quick"), OPEN("open") }

/**
 * Listens for commands, one line each. They are given to [onCommand] one at a time, on a thread of this class. What
 * isn't a command is ignored, and so is a client that doesn't send one within a second.
 *
 * Only the owner can connect, from the first moment on. Whatever is at [socket] is replaced, so only do this while
 * holding the lock of [SingleInstance]. The constructor throws an [IOException] when it can't listen there.
 */
class CommandServer(private val socket: Path, private val onCommand: (Command) -> Unit) : AutoCloseable {
    private val server = listen(socket)

    init {
        val _ = thread(name = "commands", isDaemon = true) { run() }
    }

    private fun run() {
        while (server.isOpen) {
            try {
                val command = server.accept().use(::read)
                if (command == null) LOG.info("Ignored something on the socket that is no command")
                else onCommand(command)
            } catch (e: IOException) {
                // The client is gone, or this was closed. When it is neither, trying again at once would keep it busy.
                if (server.isOpen) {
                    LOG.debug("A client failed: {}", e::class.simpleName)
                    Thread.sleep(FAILURE_PAUSE_MILLIS)
                }
            } catch (e: RuntimeException) {
                LOG.error("A command failed: {}", e.withoutMessage())
            }
        }
    }

    /** Stops listening. A command that is being carried out goes on. Doing it again does nothing. */
    override fun close() {
        if (!server.isOpen) return
        server.close()
        try {
            val _ = Files.deleteIfExists(socket)
        } catch (e: IOException) {
            // Nothing answers there, and the next start replaces it.
            LOG.info("The socket is left behind: {}", e::class.simpleName)
        }
    }
}

/** Returns false when nobody listens at [socket]. */
fun sendCommand(socket: Path, command: Command): Boolean = try {
    SocketChannel.open(UnixDomainSocketAddress.of(socket)).use { channel ->
        val line = ByteBuffer.wrap("${command.wire}\n".encodeToByteArray())
        while (line.hasRemaining()) channel.write(line)
    }
    true
} catch (_: IOException) {
    false
}

private val LOG = LoggerFactory.getLogger(CommandServer::class.java)

private const val MAX_LINE_BYTES = 16
private const val READ_NANOS = 1_000_000_000L
private const val FAILURE_PAUSE_MILLIS = 100L

/**
 * What Java takes on the system with the least room: macOS has 104 bytes for it, and Java leaves two of them. It is the
 * same everywhere, so that a path that works on one system works on all. `quick` has the same number in `Client.kt`,
 * or the `passkmp` command would start an app that can't listen, again and again.
 */
internal const val MAX_SOCKET_PATH_BYTES = 102

/**
 * Java can't set the mode of a socket when it makes one. So it is made in a directory that is closed to others, and
 * moved into place when its own mode is right.
 */
private fun listen(socket: Path): ServerSocketChannel {
    // Checked here, as the path that it is made at can be a shorter one.
    val length = socket.toString().encodeToByteArray().size
    if (length > MAX_SOCKET_PATH_BYTES) {
        throw IOException("The path is too long for a socket: $length bytes, and at most $MAX_SOCKET_PATH_BYTES")
    }
    val directory = socket.toAbsolutePath().parent
    directory.createOwnDirectory()
    val server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
    var isListening = false
    try {
        if (socket.hasPosix()) server.bindUnseen(directory, socket)
        else {
            // On Windows, where the user's own directories are closed to others.
            val _ = Files.deleteIfExists(socket)
            server.bind(UnixDomainSocketAddress.of(socket))
        }
        isListening = true
        return server
    } finally {
        if (!isListening) server.close()
    }
}

private fun ServerSocketChannel.bindUnseen(directory: Path, socket: Path) {
    // With a name of its own, since one from Java would make the path longer than that of the socket, and maybe too
    // long.
    val name = Random.nextInt().toHexString()
    val hidden = Files.createDirectory(directory.resolve(".$name"), *directory.ownerOnly("rwx------"))
    val made = hidden.resolve("s")
    try {
        bind(UnixDomainSocketAddress.of(made))
        val _ = Files.setPosixFilePermissions(made, PosixFilePermissions.fromString("rw-------"))
        val _ = Files.move(made, socket, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    } finally {
        Files.deleteIfExists(made)
        Files.deleteIfExists(hidden)
    }
}

/** The command in the first line, or null when it isn't one, is too long, or takes too long. */
private fun read(client: SocketChannel): Command? {
    val end = System.nanoTime() + READ_NANOS
    val bytes = ByteBuffer.allocate(MAX_LINE_BYTES)
    Selector.open().use { selector ->
        client.configureBlocking(false)
        val _ = client.register(selector, SelectionKey.OP_READ)
        while (true) {
            val left = (end - System.nanoTime()) / 1_000_000
            if (left <= 0) return null
            selector.select(left)
            selector.selectedKeys().clear()
            val isEnded = client.read(bytes) < 0
            val text = String(bytes.array(), 0, bytes.position(), Charsets.US_ASCII)
            if (isEnded || '\n' in text) {
                val line = text.substringBefore('\n')
                return Command.entries.find { it.wire == line }
            }
            if (!bytes.hasRemaining()) return null
        }
    }
}
