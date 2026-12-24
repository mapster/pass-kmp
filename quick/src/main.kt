package no.rosbach.pass.quick

import kotlinx.cinterop.ByteVar
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.allocArray
import kotlinx.cinterop.allocArrayOf
import kotlinx.cinterop.convert
import kotlinx.cinterop.cstr
import kotlinx.cinterop.memScoped
import kotlinx.cinterop.pointed
import kotlinx.cinterop.toKString
import platform.posix.PATH_MAX
import platform.posix.errno
import platform.posix.execv
import platform.posix.exit
import platform.posix.fputs
import platform.posix.getcwd
import platform.posix.getenv
import platform.posix.getpwuid
import platform.posix.getuid
import platform.posix.realpath
import platform.posix.stderr
import platform.posix.strerror

/**
 * The `passkmp` command: asks the app that runs to open a window, and is done. When none runs, this process becomes the
 * app, with the same arguments, and stays.
 *
 * The arguments and exit codes are those of `main` in `desktopApp`. With `--background` there is nothing to ask, so it
 * always becomes the app, which ends when one runs already.
 */
@OptIn(ExperimentalForeignApi::class)
fun main(args: Array<String>) {
    val request = Request.of(args.toList()) ?: fail(2, "Usage: passkmp [--quick | --background]")
    val env = { name: String -> getenv(name)?.toKString() }
    if (request.wire != null) {
        val socket = socketPath(env, ::homeDirectory, ::currentDirectory)
        when (send(socket, request.wire)) {
            Delivery.SENT -> return
            Delivery.NOBODY_LISTENS -> {}
            Delivery.NO_ANSWER -> fail(1, "The app is running, but doesn't answer on $socket")
            Delivery.PATH_TOO_LONG -> fail(1, "The path is too long for a socket: $socket")
        }
    }
    val executable = resolved("/proc/self/exe") ?: fail(1, "Can't find where this command is: ${error()}")
    become(appPath(env, executable), executable, args)
}

/** Only returns by ending the process. */
@OptIn(ExperimentalForeignApi::class)
private fun become(app: String, executable: String, args: Array<String>): Nothing = memScoped {
    // It would start itself for ever.
    if (resolved(app) == executable) fail(1, "PASSKMP_APP is this command itself, and not the app: $app")
    val line = listOf(app, *args).map { it.cstr.ptr } + null
    execv(app, allocArrayOf(line))
    fail(1, "Can't start the app at $app: ${error()}")
}

/** As Java finds it: that of the account, whatever `HOME` is, unless the account has none. */
@OptIn(ExperimentalForeignApi::class)
private fun homeDirectory(): String =
    getpwuid(getuid())?.pointed?.pw_dir?.toKString()?.takeIf { it.length > 1 } ?: getenv("HOME")?.toKString().orEmpty()

@OptIn(ExperimentalForeignApi::class)
private fun currentDirectory(): String = memScoped {
    getcwd(allocArray<ByteVar>(PATH_MAX), PATH_MAX.convert())?.toKString()
        ?: fail(1, "Can't find the current directory: ${error()}")
}

/** The path without links in it, or null when there is nothing there. */
@OptIn(ExperimentalForeignApi::class)
private fun resolved(path: String): String? = memScoped { realpath(path, allocArray<ByteVar>(PATH_MAX))?.toKString() }

@OptIn(ExperimentalForeignApi::class)
private fun error(): String = strerror(errno)?.toKString() ?: "error $errno"

@OptIn(ExperimentalForeignApi::class)
private fun fail(code: Int, message: String): Nothing {
    fputs("$message\n", stderr)
    exit(code)
    error("exit returned")
}
