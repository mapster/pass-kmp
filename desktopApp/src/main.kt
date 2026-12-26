package no.rosbach.pass

import androidx.compose.ui.window.application
import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.app.withoutMessage
import no.rosbach.pass.card.PcscCardConnector
import no.rosbach.pass.hotkey.createGlobalHotkey
import no.rosbach.pass.hotkey.defaultHotkey
import no.rosbach.pass.ipc.Command
import no.rosbach.pass.ipc.SingleInstance
import no.rosbach.pass.ipc.sendCommand
import no.rosbach.pass.tray.createTray
import org.slf4j.LoggerFactory
import java.awt.Desktop
import java.io.IOException
import java.nio.file.Path
import kotlin.concurrent.thread
import kotlin.system.exitProcess
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.TimeSource

/**
 * Starts the app, or asks the one that runs to open a window: the popup with `--quick`, and the main window without
 * arguments. With `--background`, it opens none.
 *
 * Ends with 0 when the app runs already, or has ended as asked. Ends with 1 when it can't start, or the one that runs
 * doesn't answer, and with 2 for other arguments.
 */
fun main(args: Array<String>) {
    val command = when (args.toList()) {
        emptyList<String>() -> Command.OPEN
        listOf("--quick") -> Command.QUICK
        listOf("--background") -> null
        else -> fail(2, "Usage: passkmp [--quick | --background]")
    }
    val home = Path.of(System.getProperty("user.home"))
    val paths = DesktopPaths.app(System::getenv, Os.current, home)
    val socket = DesktopPaths.socket(System::getenv, Os.current, home)
    val instance = try {
        start(paths, socket, command)
    } catch (e: IOException) {
        fail(1, "The app can't use its directory ${paths.root}: $e")
    }
    // Only what jpackage made has it.
    val launcher = System.getProperty("jpackage.app-path")?.let(Path::of)
    val autostart = Autostart.create(Os.current, System::getenv, home, launcher, ::runWindowsProgram)
    if (instance != null) run(instance, paths, socket, command, autostart)
    exitProcess(0)
}

/** How long an app that has the lock may take until it listens. */
private val STARTING_TIME = 15.seconds

/** More than [DesktopApp.close] takes. */
private val EXIT_TIME = 12.seconds

/**
 * Takes the lock, or returns null when that isn't needed: the app runs already, and has got the [command] if there is
 * one. Another process that has the lock may be about to listen, or about to end.
 */
private fun start(paths: AppPaths, socket: Path, command: Command?): SingleInstance? {
    if (command == null) return SingleInstance.acquire(paths)
    val begin = TimeSource.Monotonic.markNow()
    while (begin.elapsedNow() < STARTING_TIME) {
        if (sendCommand(socket, command)) return null
        SingleInstance.acquire(paths)?.let { return it }
        Thread.sleep(100)
    }
    fail(1, "The app is running, but doesn't answer on $socket")
}

private fun run(
    instance: SingleInstance,
    paths: AppPaths,
    socket: Path,
    command: Command?,
    autostart: Autostart?,
) {
    prepareWindows()
    val log = LoggerFactory.getLogger("no.rosbach.pass.Main")
    Thread.setDefaultUncaughtExceptionHandler { thread, e ->
        log.error("The thread {} failed: {}", thread.name, e.withoutMessage())
    }
    val isWayland = Os.current == Os.LINUX && !System.getenv("WAYLAND_DISPLAY").isNullOrEmpty()
    val desktop = DesktopApp(
        paths, socket, PcscCardConnector(), AwtClipboard(),
        copiesNeedFocus = isWayland,
        onQuit = { haltAfter(EXIT_TIME) },
        createTray = { onAction -> createTray(Os.current, System::getenv, onAction) },
        defaultHotkey = defaultHotkey(Os.current),
        createHotkey = { onPressed ->
            createGlobalHotkey(Os.current) {
                onPressed()
                if (Os.current == Os.MAC) comeForward()
            }
        },
        autostart = autostart,
        isSway = isSway(Os.current, System::getenv),
    )
    if (Os.current == Os.LINUX) {
        // Until the process ends.
        val _ = DbusSleepWatcher(systemBusAddress(System::getenv), System.getenv("XDG_SESSION_ID"), desktop::onAway)
    } else {
        AppEvents.ofSystem()?.let { watchAway(it, desktop::onAway) }
    }
    // For the end by a signal, or by the system. It does nothing more when the app was closed below.
    Runtime.getRuntime().addShutdownHook(
        thread(start = false) {
            haltAfter(EXIT_TIME)
            val _ = desktop.closeInHurry()
        },
    )
    handleSystemQuit(desktop)
    if (command != null) desktop.handle(command)
    application(exitProcessOnExit = false) { DesktopWindows(desktop) }
    // When it isn't done, the lock goes with the process, and until then no other app can use the store.
    if (desktop.close()) instance.close()
}

/**
 * On macOS, Quit in the menu of the app, which has ⌘Q, comes from the system, as does the end of the session. Without
 * this, that would end the process at once, whatever is in a draft.
 *
 * When there is nothing to ask, the system is told that the app quits, so that a logout goes on. That runs the shutdown
 * hook, which clears the clipboard, forgets the PIN and locks the card, as [DesktopApp.close] does. Otherwise a logout
 * is cancelled, and the user has to choose it again.
 *
 * It hasn't been tried on a Mac.
 */
private fun handleSystemQuit(desktop: DesktopApp) {
    if (Os.current != Os.MAC || !Desktop.isDesktopSupported()) return
    val system = Desktop.getDesktop()
    if (!system.isSupported(Desktop.Action.APP_QUIT_HANDLER)) return
    system.setQuitHandler { _, response ->
        if (desktop.askToQuit()) {
            response.cancelQuit()
        } else {
            // It ends the process, and waits for the hook, which must not wait for this thread, the one for the UI.
            val _ = thread(name = "quit", isDaemon = true) { response.performQuit() }
        }
    }
}

/**
 * On macOS, only the program that is in front gets keys, and a hotkey doesn't make the app that. It doesn't wait.
 *
 * It hasn't been tried on a Mac.
 */
private fun comeForward() {
    if (!Desktop.isDesktopSupported()) return
    val system = Desktop.getDesktop()
    if (system.isSupported(Desktop.Action.APP_REQUEST_FOREGROUND)) system.requestForeground(false)
}

/** Ends the process after [time], whatever hangs. */
private fun haltAfter(time: Duration) {
    val _ = thread(name = "exit", isDaemon = true) {
        Thread.sleep(time.inWholeMilliseconds)
        Runtime.getRuntime().halt(1)
    }
}

private fun fail(code: Int, message: String): Nothing {
    System.err.println(message)
    exitProcess(code)
}
