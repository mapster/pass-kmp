package no.rosbach.pass

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.errors.AppFileUnusable
import no.rosbach.pass.core.throwIfError
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.exists
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Everything is in a temp home, and the registry is a fake one. */
class AutostartTest {
    @TempDir
    lateinit var home: Path

    private val desktopFile get() = home.resolve("config/autostart/passkmp.desktop")
    private val plist get() = home.resolve("Library/LaunchAgents/no.rosbach.pass.plist")
    private val registry = FakeRegistry()

    private fun autostart(os: Os, launcher: String): Autostart = assertNotNull(create(os, launcher))

    private fun create(os: Os, launcher: String?, vararg env: Pair<String, String>): Autostart? {
        val all = mapOf("XDG_CONFIG_HOME" to "$home/config", "SystemRoot" to "C:\\Windows") + env
        return Autostart.create(os, all::get, home, launcher?.let(Path::of), registry::run)
    }

    private fun assertRefused(outcome: Outcome<Unit, AppFileUnusable>, file: String, why: String) {
        val error = assertIs<AppFileUnusable>(assertIs<Outcome.Err<*>>(outcome).error)
        assertEquals(file, error.file)
        assertContains(error.detail, why)
    }

    private fun String.exec() = lines().single { it.startsWith("Exec=") }.removePrefix("Exec=")

    @Test
    fun `on, off and on again, for each system`() {
        // On Windows, a path has backslashes, which the files of the other systems can't have.
        for (os in if (OS.WINDOWS.isCurrentOs) listOf(Os.WINDOWS) else Os.entries) {
            val autostart = autostart(os, "/opt/passkmp/bin/passkmp-app")
            assertEquals(false, autostart.isOn(), "$os")
            repeat(2) {
                autostart.set(true).throwIfError()
                assertEquals(true, autostart.isOn(), "$os")
                // Again changes nothing.
                autostart.set(true).throwIfError()
                assertEquals(true, autostart.isOn(), "$os")
                autostart.set(false).throwIfError()
                assertEquals(false, autostart.isOn(), "$os")
            }
        }
        assertFalse(desktopFile.exists() || plist.exists())
        if (!OS.WINDOWS.isCurrentOs) assertEquals(emptyList(), desktopFile.parent.listDirectoryEntries())
        assertNull(registry.value)
    }

    @Test
    fun `turning it off without a file is fine`() {
        for (os in Os.entries) autostart(os, "/opt/passkmp").set(false).throwIfError()
        assertEquals(emptyList(), home.listDirectoryEntries())
    }

    @Test
    @DisabledOnOs(
        OS.WINDOWS,
        disabledReason = "Its paths have backslashes, which the files of the other systems can't have",
    )
    fun `each file is as its system wants it`() {
        autostart(Os.LINUX, "/opt/passkmp").set(true).throwIfError()
        assertEquals(
            """
            [Desktop Entry]
            Type=Application
            Name=passkmp
            Exec="/opt/passkmp" --background
            Terminal=false
            X-passkmp-MadeByApp=true

            """.trimIndent(),
            desktopFile.readText(),
        )
        autostart(Os.MAC, "/opt/passkmp").set(true).throwIfError()
        assertEquals(
            """
            <?xml version="1.0" encoding="UTF-8"?>
            <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
            <!-- Made by passkmp, which changes and deletes it. -->
            <plist version="1.0">
            <dict>
                <key>Label</key>
                <string>no.rosbach.pass</string>
                <key>ProgramArguments</key>
                <array>
                    <string>/opt/passkmp</string>
                    <string>--background</string>
                </array>
                <key>RunAtLoad</key>
                <true/>
            </dict>
            </plist>

            """.trimIndent(),
            plist.readText(),
        )
        autostart(Os.WINDOWS, "C:\\passkmp.exe").set(true).throwIfError()
        assertEquals("REG_SZ" to "\"C:\\passkmp.exe\" --background", registry.value)
        assertTrue(registry.programs.all { it == "C:\\Windows\\System32\\reg.exe" })
    }

    @Test
    @DisabledOnOs(
        OS.WINDOWS,
        disabledReason = "Its paths have backslashes, which the files of the other systems can't have",
    )
    fun `a launcher with spaces, quotes and percent signs is quoted right, where it can be`() {
        val linux = autostart(Os.LINUX, "/opt/my app; (new) & ~ #1 *?|<> ø")
        linux.set(true).throwIfError()
        assertEquals("\"/opt/my app; (new) & ~ #1 *?|<> ø\" --background", desktopFile.readText().exec())
        assertEquals(true, linux.isOn())

        val mac = autostart(Os.MAC, "/Applications/R&D <\"it's\"> 100%.app/x")
        mac.set(true).throwIfError()
        assertContains(plist.readText(), "<string>/Applications/R&amp;D &lt;\"it's\"&gt; 100%.app/x</string>")
        assertEquals(true, mac.isOn())

        // Windows has no " in a path. REG_SZ is for text without variables to expand, so a % is just that.
        val windows = autostart(Os.WINDOWS, "C:\\My Programs\\100%TEMP%\\passkmp.exe")
        windows.set(true).throwIfError()
        assertEquals("REG_SZ" to "\"C:\\My Programs\\100%TEMP%\\passkmp.exe\" --background", registry.value)
        assertEquals(true, windows.isOn())
    }

    @Test
    fun `arguments for a Windows program are quoted so that it reads the same`() {
        val cases = mapOf(
            "query" to "query",
            "" to "\"\"",
            "a b" to "\"a b\"",
            "a\\b" to "a\\b",
            "a b\\" to "\"a b\\\\\"",
            "\"C:\\a b\\c.exe\" --background" to "\"\\\"C:\\a b\\c.exe\\\" --background\"",
            "a\\\"b" to "\"a\\\\\\\"b\"",
        )
        for ([argument, quoted] in cases) assertEquals(quoted, asWindowsArgument(argument))
    }

    @Test
    @DisabledOnOs(
        OS.WINDOWS,
        disabledReason = "Its paths have backslashes, which the files of the other systems can't have",
    )
    fun `a launcher that can't be written down is refused`() {
        for (sign in listOf("=", "%", "\\", "\"", "'", "$", "`")) {
            val linux = autostart(Os.LINUX, "/opt/a${sign}b")
            assertRefused(linux.set(true), "$desktopFile", "has a $sign, and some desktops can't start it then")
            assertEquals(false, linux.isOn())
            linux.set(false).throwIfError()
        }
        // The last is what Java has for a letter that it couldn't read.
        for (sign in listOf("\n", "\uFFFD")) {
            assertRefused(autostart(Os.LINUX, "/opt/a${sign}b").set(true), "$desktopFile", "can't be in such a file")
        }
        assertRefused(autostart(Os.MAC, "/opt/a\u0001b").set(true), "$plist", "can't be in such a file")
        assertRefused(autostart(Os.WINDOWS, "C:\\a\"b").set(true), VALUE, "can't be in such a value")
        assertRefused(autostart(Os.WINDOWS, "C:\\" + "a".repeat(260)).set(true), VALUE, "too long")
        assertEquals(emptyList(), home.listDirectoryEntries())
        assertNull(registry.value)
    }

    @Test
    fun `a file of that name that the app didn't make is left alone`() {
        for ([os, file] in listOf(Os.LINUX to desktopFile, Os.MAC to plist)) {
            file.parent.createDirectories()
            file.writeText("something else")
            val autostart = autostart(os, "/opt/passkmp")
            assertEquals(false, autostart.isOn())
            for (on in listOf(true, false)) {
                assertRefused(autostart.set(on), "$file", "there is $file, and the app didn't make it")
            }
            assertEquals("something else", file.readText())
        }
        for (other in listOf("REG_SZ" to "C:\\other.exe", "REG_EXPAND_SZ" to "\"C:\\passkmp.exe\" --background")) {
            registry.value = other
            val autostart = autostart(Os.WINDOWS, "C:\\passkmp.exe")
            assertEquals(false, autostart.isOn())
            for (on in listOf(true, false)) assertRefused(autostart.set(on), VALUE, "passkmp in the registry, and")
            assertEquals(other, registry.value)
        }
    }

    @Test
    @DisabledOnOs(
        OS.WINDOWS,
        disabledReason = "Its paths have backslashes, which the files of the other systems can't have",
    )
    fun `a link is left alone, even to a file that the app made`() {
        val autostart = autostart(Os.LINUX, "/opt/passkmp")
        autostart.set(true).throwIfError()
        val target = Files.move(desktopFile, home.resolve("target"))
        val content = target.readText()
        val _ = Files.createSymbolicLink(desktopFile, target)

        assertEquals(true, autostart.isOn())
        for (on in listOf(true, false)) assertRefused(autostart.set(on), "$desktopFile", "didn't make it")

        assertTrue(Files.isSymbolicLink(desktopFile))
        assertEquals(content, target.readText())
    }

    @Test
    @DisabledOnOs(
        OS.WINDOWS,
        disabledReason = "Its paths have backslashes, which the files of the other systems can't have",
    )
    fun `it is off when it starts another launcher, and turning it on again fixes that`() {
        for (os in Os.entries) {
            autostart(os, "/old/passkmp").set(true).throwIfError()
            val moved = autostart(os, "/new/passkmp")
            assertEquals(false, moved.isOn(), "$os")
            moved.set(true).throwIfError()
            assertEquals(true, moved.isOn(), "$os")
            assertEquals(false, autostart(os, "/old/passkmp").isOn(), "$os")
            // One that another launcher turned on can be turned off too.
            autostart(os, "/old/passkmp").set(false).throwIfError()
            assertEquals(false, moved.isOn(), "$os")
        }
    }

    @Test
    @DisabledOnOs(
        OS.WINDOWS,
        disabledReason = "Its paths have backslashes, which the files of the other systems can't have",
    )
    fun `it is off when the desktop has disabled the file, and turning it on enables it`() {
        val autostart = autostart(Os.LINUX, "/opt/passkmp")
        for (line in listOf("Hidden=true", "X-GNOME-Autostart-enabled = false")) {
            autostart.set(true).throwIfError()
            desktopFile.writeText(desktopFile.readText() + line + "\n")
            assertEquals(false, autostart.isOn(), line)
            autostart.set(true).throwIfError()
            assertEquals(true, autostart.isOn(), line)
        }
        // Only the group of the entry itself counts.
        desktopFile.writeText(desktopFile.readText() + "[Desktop Action x]\nHidden=true\n")
        assertEquals(true, autostart.isOn())
    }

    @Test
    fun `what can't be read or written is told`() {
        // A directory in the place of the file.
        desktopFile.createDirectories()
        val linux = autostart(Os.LINUX, "/opt/passkmp")
        assertNull(linux.isOn())
        for (on in listOf(true, false)) assertRefused(linux.set(on), "$desktopFile", "the file")
        assertTrue(Files.isDirectory(desktopFile))

        val windows = autostart(Os.WINDOWS, "C:\\passkmp.exe")
        registry.isReadOnly = true
        assertRefused(windows.set(true), VALUE, "didn't take")
        registry.isReadOnly = false
        windows.set(true).throwIfError()
        registry.isReadOnly = true
        assertRefused(windows.set(false), VALUE, "didn't take")
        registry.isBroken = true
        assertNull(windows.isOn())
        for (on in listOf(true, false)) assertRefused(windows.set(on), VALUE, "can't be read")
    }

    @Test
    fun `on Windows, it is off without the key for it, and turning it on makes that`() {
        registry.hasKey = false
        val windows = autostart(Os.WINDOWS, "C:\\passkmp.exe")
        assertEquals(false, windows.isOn())
        windows.set(false).throwIfError()
        assertFalse(registry.hasKey)

        windows.set(true).throwIfError()

        assertTrue(registry.hasKey)
        assertEquals(true, windows.isOn())
    }

    @Test
    fun `on Windows, a key that is there but can't be read isn't taken for a missing one`() {
        registry.isKeyLocked = true
        val windows = autostart(Os.WINDOWS, "C:\\passkmp.exe")
        assertNull(windows.isOn())
        for (on in listOf(true, false)) assertRefused(windows.set(on), VALUE, "can't be read")
        assertNull(registry.value)
    }

    @Test
    fun `on Windows, a path that isn't printed right is still found`() {
        // reg prints in the code page of the console, which may lack a letter.
        val windows = autostart(Os.WINDOWS, "C:\\Users\\Zoë\\passkmp.exe")
        windows.set(true).throwIfError()
        assertEquals(true, windows.isOn())
        assertEquals(false, autostart(Os.WINDOWS, "C:\\Users\\Zoé\\passkmp.exe").isOn())
        windows.set(false).throwIfError()
        assertNull(registry.value)
    }

    @Test
    fun `there is none without a launcher, under Sway, or without the path of Windows`() {
        for (os in Os.entries) assertNull(create(os, null))
        assertNull(create(Os.LINUX, "/opt/passkmp", "SWAYSOCK" to "/run/sway.sock"))
        assertNotNull(create(Os.LINUX, "/opt/passkmp", "SWAYSOCK" to ""))
        assertNull(create(Os.WINDOWS, "C:\\passkmp.exe", "SystemRoot" to ""))
    }

    @Test
    @DisabledOnOs(
        OS.WINDOWS,
        disabledReason = "Its paths have backslashes, which the files of the other systems can't have",
    )
    fun `without a usable XDG_CONFIG_HOME, the file is in the config of the home directory`() {
        for (value in listOf("", "relative")) {
            val autostart = assertNotNull(create(Os.LINUX, "/opt/passkmp", "XDG_CONFIG_HOME" to value))
            autostart.set(true).throwIfError()
            assertTrue(Files.deleteIfExists(home.resolve(".config/autostart/passkmp.desktop")))
        }
    }

    @Test
    fun `running a program gives its exit code and output, also when it can't start`() {
        val ran = runWindowsProgram(listOf("cat", "$home/none"))
        assertEquals(1, ran.exitCode)
        assertContains(ran.output, "none")
        assertFalse(runWindowsProgram(listOf("$home/none")).exitCode == 0)
    }

    /** What `reg` does with the one value, by Microsoft's documentation. */
    private class FakeRegistry {
        /** Its type and data. */
        var value: Pair<String, String>? = null
        var hasKey = true
        /** Whether only its name can be read. */
        var isKeyLocked = false
        var isBroken = false
        var isReadOnly = false
        val programs = mutableListOf<String>()

        fun run(command: List<String>): Autostart.Ran {
            programs += command.first()
            if (isBroken) return Autostart.Ran(1, "ERROR: Access is denied.")
            val arguments = command.drop(1)
            fun after(option: String) = arguments[arguments.indexOf(option) + 1]
            if (arguments == listOf("query", PARENT)) {
                val names = listOfNotNull("RunOnce", "Run".takeIf { hasKey })
                return Autostart.Ran(0, names.joinToString("") { "HKEY_CURRENT_USER${PARENT.drop(4)}\\$it\r\n" })
            }
            assertEquals(KEY, arguments[1])
            if (isKeyLocked || !hasKey && arguments.first() != "add") return Autostart.Ran(1, "ERROR: …")
            return when (arguments.first()) {
                "query" -> {
                    val searched = if ("/f" in arguments) after("/f") else null
                    val found = value?.takeIf { searched == null || it.second.equals(searched, ignoreCase = true) }
                    val line = found?.let { [type, data] -> "    passkmp    $type    ${data.printed()}\r\n" }.orEmpty()
                    val other = if (searched == null) "    Other    REG_SZ    passkmp    REG_SZ    x\r\n" else ""
                    val exitCode = if (searched != null && found == null) 1 else 0
                    Autostart.Ran(exitCode, "\r\nHKEY_CURRENT_USER\\…\r\n$other$line")
                }
                "add" -> change {
                    hasKey = true
                    value = after("/t") to after("/d")
                }
                "delete" -> change { value = null }
                else -> error("Not a command: $arguments")
            }.also { if (arguments.first() != "query") assertTrue("/f" in arguments && after("/v") == "passkmp") }
        }

        private fun change(change: () -> Unit): Autostart.Ran {
            if (isReadOnly) return Autostart.Ran(1, "ERROR: Access is denied.")
            change()
            return Autostart.Ran(0, "")
        }

        private fun String.printed() = map { if (it.code < 128) it else '?' }.joinToString("")
    }

    private companion object {
        const val PARENT = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion"
        const val KEY = "$PARENT\\Run"
        const val VALUE = "$KEY\\passkmp"
    }
}
