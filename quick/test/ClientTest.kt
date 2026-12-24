package no.rosbach.pass.quick

import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.toKString
import kotlinx.cinterop.usePinned
import platform.posix.AF_UNIX
import platform.posix.SOCK_CLOEXEC
import platform.posix.SOCK_STREAM
import platform.posix.accept
import platform.posix.access
import platform.posix.bind
import platform.posix.close
import platform.posix.listen
import platform.posix.mkdtemp
import platform.posix.read
import platform.posix.remove
import platform.posix.socket
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds
import kotlin.time.measureTimedValue

/**
 * The cases of the socket's path are those of `DesktopPathsTest` in `desktopApp`, by the same names, without the commas
 * that native code can't have in a name.
 */
@OptIn(ExperimentalForeignApi::class)
class ClientTest {
    private val directory = "/tmp/passkmp-quick.XXXXXX".encodeToByteArray(0, 25).copyOf(26).usePinned {
        checkNotNull(mkdtemp(it.addressOf(0))).toKString()
    }
    private val socket = "$directory/passkmp.sock"
    private val open = mutableListOf<Int>()

    @AfterTest
    fun close() {
        open.forEach { close(it) }
        remove(socket)
        assertEquals(0, remove(directory), "Something is left in $directory")
    }

    private fun socket(vararg env: Pair<String, String>) =
        find(*env).path

    private fun find(vararg env: Pair<String, String>) =
        findSocket(env.toMap()::get, home = { "/home/me" }, directory = { "/work" })

    /** A server at [socket] with room for [backlog] + 1 clients that it hasn't accepted. */
    private fun listen(backlog: Int = 10): Int {
        val server = socket(AF_UNIX, SOCK_STREAM or SOCK_CLOEXEC, 0)
        open += server
        memScoped {
            val [address, size] = addressOf(socket)
            assertEquals(0, bind(server, address, size))
        }
        assertEquals(0, listen(server, backlog))
        return server
    }

    /** All that the next client of this server sends. */
    private fun Int.received(): String {
        val client = accept(this, null, null)
        val bytes = ByteArray(100)
        var length = 0
        bytes.usePinned {
            while (true) {
                val count = read(client, it.addressOf(length), (bytes.size - length).convert()).toInt()
                if (count <= 0) break
                length += count
            }
        }
        close(client)
        return bytes.decodeToString(0, length)
    }

    @Test
    fun `PASSKMP_HOME goes before everything and has nothing added`() {
        val others = arrayOf("XDG_DATA_HOME" to "/data", "XDG_RUNTIME_DIR" to "/run/me")
        assertEquals("/tmp/app/passkmp.sock", socket("PASSKMP_HOME" to "/tmp/app", *others))
        assertEquals("/tmp/app/passkmp.sock", socket("PASSKMP_HOME" to "//tmp//app/", *others))
        assertEquals("/work/app/passkmp.sock", socket("PASSKMP_HOME" to "app", *others))
    }

    @Test
    fun `the socket on Linux`() {
        assertEquals("/run/me/passkmp.sock", socket("XDG_RUNTIME_DIR" to "/run/me"))
        assertEquals("/run/me/passkmp.sock", socket("XDG_RUNTIME_DIR" to "/run/me", "XDG_DATA_HOME" to "/data"))
        assertEquals("/home/me/.local/share/passkmp/passkmp.sock", socket())
        assertEquals("/data/passkmp/passkmp.sock", socket("XDG_DATA_HOME" to "/data"))
    }

    @Test
    fun `a variable that is empty counts as not set and so does an XDG one that isn't absolute`() {
        for (value in listOf("", "data")) {
            assertEquals("/home/me/.local/share/passkmp/passkmp.sock", socket("XDG_DATA_HOME" to value))
            assertEquals("/home/me/.local/share/passkmp/passkmp.sock", socket("XDG_RUNTIME_DIR" to value))
        }
        assertEquals("/run/me/passkmp.sock", socket("PASSKMP_HOME" to "", "XDG_RUNTIME_DIR" to "/run/me"))
    }

    @Test
    fun `the longest path that is taken works`() {
        // The letter takes two bytes.
        val longest = "/" + "x".repeat(86) + "ø" + "/passkmp.sock"
        assertEquals(102, longest.encodeToByteArray().size)

        assertNull(AppSocket(longest, "PASSKMP_HOME").problem())
        assertEquals(Delivery.NOBODY_LISTENS, send(longest, "quick"))
    }

    @Test
    fun `a path too long for a socket is an error not cut off`() {
        // 103 bytes, with what is added to each.
        val own = "/" + "x".repeat(89)
        val data = own.dropLast("/passkmp".length)

        for ([variable, socket] in listOf(
            "PASSKMP_HOME" to find("PASSKMP_HOME" to own),
            "XDG_RUNTIME_DIR" to find("XDG_RUNTIME_DIR" to own),
            "XDG_DATA_HOME" to find("XDG_DATA_HOME" to data),
            "The home directory" to findSocket({ null }, { data.dropLast("/.local/share".length) }, { "/work" }),
        )) {
            assertEquals(103, socket.path.length)
            val problem = socket.problem().orEmpty()
            assertTrue(problem.startsWith("$variable makes the path of the socket too long: 103 bytes"), problem)
            assertTrue("at most 102" in problem, problem)
        }
        assertFailsWith<IllegalArgumentException> { send("/" + "x".repeat(107), "quick") }
    }

    @Test
    fun `a command is sent as one line`() {
        val server = listen()

        assertEquals(Delivery.SENT, send(socket, "quick"))

        assertEquals("quick\n", server.received())
    }

    @Test
    fun `nothing is made where nobody listens`() {
        assertEquals(Delivery.NOBODY_LISTENS, send(socket, "quick"))

        assertFalse(access(socket, 0) == 0)
    }

    @Test
    fun `a socket left by a crash stays and nobody listens`() {
        close(listen())
        open.clear()

        assertEquals(Delivery.NOBODY_LISTENS, send(socket, "quick"))

        assertTrue(access(socket, 0) == 0)
    }

    @Test
    fun `an app that hangs is given up after a second`() {
        val _ = listen(backlog = 0)
        assertEquals(Delivery.SENT, send(socket, "quick"))

        val [delivery, time] = measureTimedValue { send(socket, "quick") }

        assertEquals(Delivery.NO_ANSWER, delivery)
        assertTrue(time in 900.milliseconds..3.seconds, "$time")
    }

    @Test
    fun `the arguments are those of the app`() {
        assertEquals(Request.OPEN, Request.of(emptyList()))
        assertEquals(Request.QUICK, Request.of(listOf("--quick")))
        assertEquals(Request.BACKGROUND, Request.of(listOf("--background")))
        for (args in listOf(listOf("quick"), listOf("--quick", "--quick"), listOf("--help"), listOf(""))) {
            assertNull(Request.of(args))
        }
    }

    @Test
    fun `the app is next to the command or where PASSKMP_APP says`() {
        val own = "/opt/a b/bin/passkmp"
        assertEquals("/opt/a b/lib/passkmp/bin/passkmp-app", appPath({ null }, own))
        assertEquals("/opt/a b/lib/passkmp/bin/passkmp-app", appPath({ "" }, own))
        assertEquals("/lib/passkmp/bin/passkmp-app", appPath({ null }, "/bin/passkmp"))
        assertEquals("/other/app", appPath(mapOf("PASSKMP_APP" to "/other/app")::get, own))
    }
}
