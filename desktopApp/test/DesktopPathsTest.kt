package no.rosbach.pass

import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS

class DesktopPathsTest {
    private val home = Path.of("/home/me")

    private fun app(os: Os, vararg env: Pair<String, String>) = DesktopPaths.app(env.toMap()::get, os, home).root

    private fun socket(os: Os, vararg env: Pair<String, String>) = DesktopPaths.socket(env.toMap()::get, os, home)

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "The paths of Linux aren't whole ones there")
    fun `the app's directory on Linux`() {
        assertEquals(Path.of("/home/me/.local/share/passkmp"), app(Os.LINUX))
        assertEquals(Path.of("/data/passkmp"), app(Os.LINUX, "XDG_DATA_HOME" to "/data"))
    }

    @Test
    fun `the app's directory on macOS and Windows`() {
        assertEquals(Path.of("/home/me/Library/Application Support/passkmp"), app(Os.MAC, "XDG_DATA_HOME" to "/data"))
        assertEquals(Path.of("/local/passkmp"), app(Os.WINDOWS, "LOCALAPPDATA" to "/local"))
        assertEquals(Path.of("/home/me/AppData/Local/passkmp"), app(Os.WINDOWS))
    }

    @Test
    fun `PASSKMP_HOME goes before everything, and has nothing added`() {
        val own = Path.of("/tmp/app").toAbsolutePath()
        for (os in Os.entries) {
            val env = arrayOf("PASSKMP_HOME" to "$own", "XDG_DATA_HOME" to "/data", "XDG_RUNTIME_DIR" to "/run/me")
            assertEquals(own, app(os, *env))
            assertEquals(own.resolve("passkmp.sock"), socket(os, *env))
        }
        assertEquals(Path.of("app").toAbsolutePath(), app(Os.LINUX, "PASSKMP_HOME" to "app"))
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "The paths of Linux aren't whole ones there")
    fun `the socket on Linux`() {
        assertEquals(Path.of("/run/me/passkmp.sock"), socket(Os.LINUX, "XDG_RUNTIME_DIR" to "/run/me"))
        assertEquals(Path.of("/home/me/.local/share/passkmp/passkmp.sock"), socket(Os.LINUX))
        assertEquals(Path.of("/data/passkmp/passkmp.sock"), socket(Os.LINUX, "XDG_DATA_HOME" to "/data"))
    }

    @Test
    fun `the socket on macOS and Windows is in the app's directory`() {
        val runtime = "XDG_RUNTIME_DIR" to "/run/me"
        assertEquals(
            Path.of("/home/me/Library/Application Support/passkmp/passkmp.sock"), socket(Os.MAC, runtime),
        )
        assertEquals(
            Path.of("/local/passkmp/passkmp.sock"), socket(Os.WINDOWS, runtime, "LOCALAPPDATA" to "/local"),
        )
    }

    @Test
    fun `a variable that is empty counts as not set, and so does an XDG one that isn't absolute`() {
        for (value in listOf("", "data")) {
            assertEquals(Path.of("/home/me/.local/share/passkmp"), app(Os.LINUX, "XDG_DATA_HOME" to value))
            assertEquals(
                Path.of("/home/me/.local/share/passkmp/passkmp.sock"), socket(Os.LINUX, "XDG_RUNTIME_DIR" to value),
            )
        }
        assertEquals(Path.of("/home/me/.local/share/passkmp"), app(Os.LINUX, "PASSKMP_HOME" to ""))
        assertEquals(Path.of("/home/me/AppData/Local/passkmp"), app(Os.WINDOWS, "LOCALAPPDATA" to ""))
    }

    @Test
    fun `the operating systems by their names in Java`() {
        assertEquals(Os.LINUX, Os.named("Linux"))
        assertEquals(Os.MAC, Os.named("Mac OS X"))
        assertEquals(Os.WINDOWS, Os.named("Windows 11"))
    }
}
