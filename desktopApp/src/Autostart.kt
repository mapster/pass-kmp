package no.rosbach.pass

import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.AppFileUnusable
import no.rosbach.pass.core.files.PrivateFile
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.ok
import java.io.IOException
import java.nio.charset.Charset
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit

/**
 * Whether the system starts the app when the user logs in, without a window. It counts from the next login. Neither
 * function may be called on the UI thread, nor two at the same time.
 *
 * What is there under the app's name, but wasn't made by the app, is never changed or deleted.
 *
 * **It has never run on macOS or Windows.**
 */
interface Autostart {
    /** How a program ended, and what it printed. */
    class Ran(val exitCode: Int, val output: String)

    /**
     * Null when it can't be told. Reads the disk, or asks the system. It is only on when it starts this launcher, so it
     * is off after the launcher has moved. Turning it on again fixes that.
     *
     * What the user has turned off in the settings of macOS or Windows still counts as on, as only the system knows it.
     */
    fun isOn(): Boolean?
    fun set(on: Boolean): Outcome<Unit, AppFileUnusable>

    companion object {
        /**
         * Null when there is no [launcher], as when the app wasn't installed, and under Sway, which starts nothing but
         * what its config says. [run] runs a program, for Windows only.
         */
        fun create(
            os: Os,
            env: (String) -> String?,
            home: Path,
            launcher: Path?,
            run: (List<String>) -> Ran,
        ): Autostart? {
            if (launcher == null || isSway(os, env)) return null
            return when (os) {
                Os.LINUX -> {
                    val config = env("XDG_CONFIG_HOME")?.let(Path::of)?.takeIf { it.isAbsolute }
                    DesktopEntry(config ?: home.resolve(".config"), "$launcher")
                }
                Os.MAC -> LaunchAgent(home, "$launcher")
                Os.WINDOWS -> env("SystemRoot")?.ifEmpty { null }?.let { RunValue(it, "$launcher", run) }
            }
        }
    }
}

/** Sway ignores the `autostart` directory. */
internal fun isSway(os: Os, env: (String) -> String?): Boolean =
    os == Os.LINUX && !env("SWAYSOCK").isNullOrEmpty()

private const val ARGUMENT = "--background"
private const val NOT_OURS = "the app didn't make it, so it is left alone"

/** A [file] that the system reads at login. What the app made has [marker] on a line of its own. */
private abstract class AutostartFile(private val file: Path, private val marker: String) : Autostart {
    /** What to write, or null when the launcher can't be written in such a file. */
    protected abstract val content: String?

    /** Whether the system starts this launcher by [text]. */
    protected abstract fun starts(text: String): Boolean

    override fun isOn(): Boolean? = try {
        read()?.let(::starts) ?: false
    } catch (_: IOException) {
        null
    }

    override fun set(on: Boolean): Outcome<Unit, AppFileUnusable> = try {
        val there = read()
        val isOurs = there != null && !Files.isSymbolicLink(file) && marker in there.lines()
        val new = content
        when {
            // Also a link that leads nowhere.
            !isOurs && (there != null || Files.isSymbolicLink(file)) -> unusable(NOT_OURS)
            !on -> Files.deleteIfExists(file).let { Unit.ok() }
            new == null -> unusable("the path of the app has characters that can't be in such a file")
            else -> PrivateFile(file).write(new.encodeToByteArray()).ok()
        }
    } catch (e: IOException) {
        unusable(e.toString())
    }

    private fun read(): String? = PrivateFile(file).read()?.decodeToString()

    private fun unusable(detail: String) = AppFileUnusable(file.toString(), detail).err()
}

/** For Linux desktops, by the Desktop Application Autostart Specification. */
private class DesktopEntry(config: Path, launcher: String) :
    AutostartFile(config.resolve("autostart/passkmp.desktop"), DESKTOP_MARKER) {

    /**
     * By the Desktop Entry Specification, "The Exec key" and "Possible value types". An argument in quotes has a \
     * before each ", `, $ and \, and a % is written twice. Then each \ is written twice, as in any value. The path may
     * not have an =, and a value has no control characters.
     */
    private val exec: String? = launcher.takeIf { path -> path.none { it == '=' || it.isISOControl() } }?.let { path ->
        val quoted = path.replace(QUOTED) { "\\" + it.value }.replace("%", "%%")
        "\"$quoted\" $ARGUMENT".replace("\\", "\\\\")
    }

    override val content = exec?.let {
        """
        [Desktop Entry]
        Type=Application
        Name=passkmp
        Exec=$it
        Terminal=false
        $DESKTOP_MARKER

        """.trimIndent()
    }

    /** Desktops turn it off with `Hidden`, or as GNOME does. */
    override fun starts(text: String): Boolean {
        val values = text.lines().dropWhile { it.trim() != "[Desktop Entry]" }.drop(1)
            .takeWhile { !it.startsWith("[") }
            .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }
        return exec != null && values["Exec"] == exec && values["Hidden"] != "true" &&
            values["X-GNOME-Autostart-enabled"] != "false"
    }

    private companion object {
        val QUOTED = Regex("""["`$\\]""")
    }
}

private const val DESKTOP_MARKER = "X-passkmp-MadeByApp=true"

/** For macOS, by `launchd.plist(5)`. `launchctl` isn't told, so it counts from the next login. */
private class LaunchAgent(home: Path, launcher: String) :
    AutostartFile(home.resolve("Library/LaunchAgents/no.rosbach.pass.plist"), PLIST_MARKER) {

    /** XML 1.0 has no control characters but white space, which a parser may change. */
    override val content = launcher.takeIf { path -> path.none { it.isISOControl() } }?.let { path ->
        val escaped = path.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
        """
        <?xml version="1.0" encoding="UTF-8"?>
        <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
        $PLIST_MARKER
        <plist version="1.0">
        <dict>
            <key>Label</key>
            <string>no.rosbach.pass</string>
            <key>ProgramArguments</key>
            <array>
                <string>$escaped</string>
                <string>$ARGUMENT</string>
            </array>
            <key>RunAtLoad</key>
            <true/>
        </dict>
        </plist>

        """.trimIndent()
    }

    override fun starts(text: String) = text == content
}

private const val PLIST_MARKER = "<!-- Made by passkmp, which changes and deletes it. -->"

/**
 * For Windows: a value in the key `Run`, whose data is a command line. The path is in quotes, as otherwise Windows may
 * run another program when it has a space. The type is `REG_SZ`, in which a % is only that. See "Run and RunOnce
 * Registry Keys", `CreateProcessW` and "Registry Value Types" by Microsoft.
 *
 * There is no room for a mark in it. So what the app made is told by its form: one path in quotes, and [ARGUMENT].
 */
private class RunValue(
    systemRoot: String,
    launcher: String,
    private val run: (List<String>) -> Autostart.Ran,
) : Autostart {
    private class Value(val type: String, val data: String)

    private val reg = "$systemRoot\\System32\\reg.exe"
    private val isValid = launcher.none { it == '"' || it.isISOControl() }
    private val command = "\"$launcher\" $ARGUMENT"

    override fun isOn(): Boolean? {
        val value = find().ifError { return null }
        // reg prints in a code page that may lack a letter of the path. But it can compare the text itself.
        return value != null && value.isOurs() &&
            (value.data == command || valueIn(reg("query", KEY, "/f", command, "/d", "/e")) != null)
    }

    override fun set(on: Boolean): Outcome<Unit, AppFileUnusable> {
        val value = find().ifError { return it.err() }
        if (value != null && !value.isOurs()) return unusable(NOT_OURS)
        if (!on && value == null) return Unit.ok()
        if (on && !isValid) return unusable("the path of the app has characters that can't be in such a value")
        if (on && command.length > MAX_LENGTH) return unusable("the path of the app is too long for Windows")
        val ran = if (on) reg("add", KEY, "/v", NAME, "/t", TYPE, "/d", command, "/f")
        else reg("delete", KEY, "/v", NAME, "/f")
        return if (ran.exitCode == 0) Unit.ok() else unusable("Windows didn't take the change to the registry")
    }

    /** Null when there is none. Lists the whole key, since `reg` fails in the same way for no value as for an error. */
    private fun find(): Outcome<Value?, AppFileUnusable> {
        val ran = reg("query", KEY)
        return if (ran.exitCode == 0) valueIn(ran).ok() else unusable("the registry can't be read")
    }

    private fun valueIn(ran: Autostart.Ran): Value? = ran.output.lines().firstNotNullOfOrNull(LINE::matchEntire)
        ?.let { Value(it.groupValues[1], it.groupValues[2].trimEnd()) }

    private fun Value.isOurs() = type == TYPE && OURS.matches(data)

    private fun reg(vararg arguments: String) = run(listOf(reg, *arguments))

    private fun unusable(detail: String) = AppFileUnusable("$KEY\\$NAME", detail).err()

    private companion object {
        const val KEY = "HKCU\\Software\\Microsoft\\Windows\\CurrentVersion\\Run"
        const val NAME = "passkmp"
        const val TYPE = "REG_SZ"

        /** For the command line, by Microsoft's page about the key. */
        const val MAX_LENGTH = 260

        /** Name, type and data. */
        val LINE = Regex("""\s+$NAME\s+(REG_\w+)(?:\s+(.*))?""", RegexOption.IGNORE_CASE)
        val OURS = Regex(""""[^"]+" $ARGUMENT""")
    }
}

/**
 * Runs [command] on Windows, and waits for it, but not for long. When it can't start, that is an exit code too, which
 * isn't 0.
 */
internal fun runWindowsProgram(command: List<String>): Autostart.Ran = try {
    val process = ProcessBuilder(command.map(::asWindowsArgument)).redirectErrorStream(true).start()
    process.outputStream.close()
    CompletableFuture.delayedExecutor(10, TimeUnit.SECONDS).execute { val _ = process.destroyForcibly() }
    val output = process.inputStream.readBytes().toString(Charset.defaultCharset())
    Autostart.Ran(process.waitFor(), output)
} catch (e: IOException) {
    Autostart.Ran(-1, e.toString())
}

/**
 * By Microsoft's "Parsing C command-line arguments": in quotes, a \ is before each ", and any \ right before a " is
 * written twice. Java doesn't do that for a " inside an argument, and leaves one that is in quotes already as it is.
 */
internal fun asWindowsArgument(argument: String): String {
    if (argument.isNotEmpty() && argument.none { it.isWhitespace() || it == '"' }) return argument
    val escaped = argument.replace(Regex("""(\\*)("|$)""")) {
        val [slashes, quote] = it.destructured
        slashes + slashes + if (quote.isEmpty()) "" else "\\\""
    }
    return "\"$escaped\""
}
