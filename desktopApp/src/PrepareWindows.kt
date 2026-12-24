package no.rosbach.pass

import java.lang.foreign.Arena
import java.lang.foreign.FunctionDescriptor
import java.lang.foreign.Linker
import java.lang.foreign.ValueLayout

/**
 * What must be set before AWT and Compose start, for windows to work. Call it first.
 *
 * - Without `skiko.vsync.enabled=false`, a window that was hidden and is shown again sometimes never draws again.
 * - AWT waits for the window manager to put its own frame around a window, and ignores its size until then. Sway never
 *   does, so the main window would keep its first size whatever room it gets. AWT only believes an environment variable
 *   about that, which many Sway users don't have. Java can't set one, so this asks the C library to.
 */
internal fun prepareWindows() {
    System.setProperty("skiko.vsync.enabled", "false")
    if (Os.current == Os.LINUX && System.getenv("SWAYSOCK") != null) setEnvironment("_JAVA_AWT_WM_NONREPARENTING", "1")
}

/** For native code in this process, and for its children. Java itself doesn't see it. Keeps a value that is there. */
private fun setEnvironment(name: String, value: String) {
    val linker = Linker.nativeLinker()
    val signature = FunctionDescriptor.of(
        ValueLayout.JAVA_INT, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_INT,
    )
    val setenv = linker.downcallHandle(linker.defaultLookup().find("setenv").orElseThrow(), signature)
    Arena.ofConfined().use { arena ->
        val overwrite = 0
        val _ = setenv.invokeWithArguments(arena.allocateFrom(name), arena.allocateFrom(value), overwrite)
    }
}
