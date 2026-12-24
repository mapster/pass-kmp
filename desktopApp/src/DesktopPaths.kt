package no.rosbach.pass

import no.rosbach.pass.app.AppPaths
import java.nio.file.Path

/** What isn't macOS or Windows is treated as Linux. */
enum class Os {
    LINUX, MAC, WINDOWS;

    companion object {
        val current: Os get() = named(System.getProperty("os.name"))

        /** From the system property `os.name`. */
        internal fun named(name: String): Os = when {
            name.startsWith("Mac") -> MAC
            name.startsWith("Windows") -> WINDOWS
            else -> LINUX
        }
    }
}

/**
 * Where the app keeps its files. An empty variable counts as not set, and so does an `XDG` one that isn't an absolute
 * path. The `passkmp` command finds [socket] by the same rules.
 */
object DesktopPaths {
    /**
     * `PASSKMP_HOME`, or Linux `$XDG_DATA_HOME` or `~/.local/share`, macOS `~/Library/Application Support`, Windows
     * `%LOCALAPPDATA%`, with `passkmp` in it.
     */
    fun app(env: (String) -> String?, os: Os, home: Path): AppPaths {
        env.own()?.let { return AppPaths(it) }
        val data = when (os) {
            Os.LINUX -> env.xdg("XDG_DATA_HOME") ?: home.resolve(".local/share")
            Os.MAC -> home.resolve("Library/Application Support")
            Os.WINDOWS -> env.path("LOCALAPPDATA") ?: home.resolve("AppData/Local")
        }
        return AppPaths(data.resolve("passkmp"))
    }

    /**
     * `$PASSKMP_HOME/passkmp.sock`; else on Linux `$XDG_RUNTIME_DIR/passkmp.sock`; else `passkmp.sock` in the app's
     * directory.
     */
    fun socket(env: (String) -> String?, os: Os, home: Path): Path {
        val runtime = if (os == Os.LINUX && env.own() == null) env.xdg("XDG_RUNTIME_DIR") else null
        return (runtime ?: app(env, os, home).root).resolve("passkmp.sock")
    }

    private fun ((String) -> String?).path(name: String): Path? = this(name)?.ifEmpty { null }?.let(Path::of)

    private fun ((String) -> String?).own(): Path? = path("PASSKMP_HOME")?.toAbsolutePath()

    private fun ((String) -> String?).xdg(name: String): Path? = path(name)?.takeIf { it.isAbsolute }
}
