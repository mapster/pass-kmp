package no.rosbach.pass.quick

import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.MemScope
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.alloc
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.ptr
import kotlinx.cinterop.reinterpret
import kotlinx.cinterop.set
import kotlinx.cinterop.sizeOf
import kotlinx.cinterop.usePinned
import platform.linux.sockaddr_un
import platform.posix.AF_UNIX
import platform.posix.EAGAIN
import platform.posix.EINTR
import platform.posix.MSG_NOSIGNAL
import platform.posix.SOCK_CLOEXEC
import platform.posix.SOCK_STREAM
import platform.posix.SOL_SOCKET
import platform.posix.SO_SNDTIMEO
import platform.posix.close
import platform.posix.connect
import platform.posix.errno
import platform.posix.send
import platform.posix.setsockopt
import platform.posix.sockaddr
import platform.posix.socket
import platform.posix.socklen_t
import platform.posix.timeval

/** What the arguments ask for. [wire] is what the app is sent, if anything: `Command` in `desktopApp`. */
enum class Request(val wire: String?) {
    OPEN("open"), QUICK("quick"), BACKGROUND(null);

    companion object {
        /** Returns null for other arguments than those that the app takes. */
        fun of(args: List<String>): Request? = when (args) {
            emptyList<String>() -> OPEN
            listOf("--quick") -> QUICK
            listOf("--background") -> BACKGROUND
            else -> null
        }
    }
}

/** The [path] where the app listens. [decidedBy] is the variable, or else the directory, that it comes from. */
class AppSocket(val path: String, private val decidedBy: String) {
    /** Says what is wrong when the app can't listen there, or returns null. */
    fun problem(): String? {
        val length = path.encodeToByteArray().size
        if (length <= MAX_SOCKET_PATH_BYTES) return null
        return "$decidedBy makes the path of the socket too long: $length bytes, and at most $MAX_SOCKET_PATH_BYTES\n" +
            path
    }
}

/**
 * What the app takes. `ipc/Commands.kt` in `desktopApp` has the same number, and the reason: Java on macOS. Linux
 * itself takes 107, but an app that is started for a path between the two can't listen, and would never get a command.
 */
private const val MAX_SOCKET_PATH_BYTES = 102

/**
 * Where the app listens, by the rules of `DesktopPaths.socket` in `desktopApp` for Linux. [home] is the user's home
 * directory, and [directory] the current one.
 */
fun findSocket(env: (String) -> String?, home: () -> String, directory: () -> String): AppSocket {
    env.path("PASSKMP_HOME")?.let {
        return socketIn(if (it.startsWith("/")) it else "${directory()}/$it", "PASSKMP_HOME")
    }
    env.xdg("XDG_RUNTIME_DIR")?.let { return socketIn(it, "XDG_RUNTIME_DIR") }
    env.xdg("XDG_DATA_HOME")?.let { return socketIn("$it/passkmp", "XDG_DATA_HOME") }
    return socketIn("${home()}/.local/share/passkmp", "The home directory")
}

/** Without the slashes that `Path` in Java leaves out too, so that both find the same length. */
private fun socketIn(directory: String, decidedBy: String): AppSocket {
    val names = "$directory/passkmp.sock".split('/').filter { it.isNotEmpty() }
    return AppSocket(names.joinToString("/", prefix = "/"), decidedBy)
}

/**
 * `$PASSKMP_APP`, or where `scripts/install-local.sh` and `scripts/package-deb.sh` put the app, seen from [executable],
 * which is no link.
 */
fun appPath(env: (String) -> String?, executable: String): String =
    env.path("PASSKMP_APP")
        ?: "${executable.substringBeforeLast("/").substringBeforeLast("/")}/lib/passkmp/bin/passkmp-app"

private fun ((String) -> String?).path(name: String): String? = this(name)?.ifEmpty { null }

private fun ((String) -> String?).xdg(name: String): String? = path(name)?.takeIf { it.startsWith("/") }

/** What became of a command. */
enum class Delivery {
    SENT,
    NOBODY_LISTENS,

    /** Something listens, but takes nothing. */
    NO_ANSWER,
}

/**
 * Sends [command] to the app that listens at [socket], which must be a path that fits in an address. It takes two
 * seconds at most, and makes no file.
 */
@OptIn(ExperimentalForeignApi::class)
fun send(socket: String, command: String): Delivery = memScoped {
    val [address, size] = addressOf(socket)
    val connection = socket(AF_UNIX, SOCK_STREAM or SOCK_CLOEXEC, 0)
    if (connection < 0) return Delivery.NOBODY_LISTENS
    try {
        // It counts for connecting too.
        val limit = alloc<timeval>()
        limit.tv_sec = 1
        limit.tv_usec = 0
        if (setsockopt(connection, SOL_SOCKET, SO_SNDTIMEO, limit.ptr, sizeOf<timeval>().convert()) != 0) {
            return Delivery.NOBODY_LISTENS
        }
        if (untilDone { connect(connection, address, size).toLong() } < 0) return failure()
        val line = "$command\n".encodeToByteArray()
        // So few bytes go at once or not at all. Without the flag, an app that has just closed would end this process.
        val sent = line.usePinned {
            untilDone { send(connection, it.addressOf(0), line.size.convert(), MSG_NOSIGNAL) }
        }
        if (sent < 0) failure() else Delivery.SENT
    } finally {
        close(connection)
    }
}

/** From `errno`. Whatever else is wrong, the app finds it too when it starts, and says it better. */
private fun failure() = if (errno == EAGAIN) Delivery.NO_ANSWER else Delivery.NOBODY_LISTENS

private inline fun untilDone(call: () -> Long): Long {
    while (true) {
        val result = call()
        if (result >= 0 || errno != EINTR) return result
    }
}

@OptIn(ExperimentalForeignApi::class)
internal fun MemScope.addressOf(path: String): Pair<CPointer<sockaddr>, socklen_t> {
    val bytes = path.encodeToByteArray()
    require(bytes.size < SUN_PATH_BYTES) { "No room for a path of ${bytes.size} bytes" }
    val address = alloc<sockaddr_un>()
    address.sun_family = AF_UNIX.convert()
    bytes.forEachIndexed { i, byte -> address.sun_path[i] = byte }
    address.sun_path[bytes.size] = 0
    return address.ptr.reinterpret<sockaddr>() to sizeOf<sockaddr_un>().convert()
}

/** With the zero at the end. */
private const val SUN_PATH_BYTES = 108
