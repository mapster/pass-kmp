package no.rosbach.pass.ipc

import no.rosbach.pass.app.AppPaths
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Timeout
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.exists
import kotlin.io.path.getPosixFilePermissions
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** Takes the lock in the directory that is its argument, and keeps it until its input ends. */
object LockHolder {
    @JvmStatic
    fun main(args: Array<String>) {
        val lock = SingleInstance.acquire(AppPaths(Path.of(args.single())))
        println(if (lock == null) "taken" else "locked")
        val _ = System.`in`.readAllBytes()
    }
}

@Timeout(30)
class SingleInstanceTest {
    @TempDir
    lateinit var directory: Path

    private val paths by lazy { AppPaths(directory.resolve("app")) }
    private val processes = mutableListOf<Process>()

    @AfterEach
    fun stop() = processes.forEach { it.destroyForcibly().waitFor() }

    /** Another JVM, and what it says about the lock. */
    private fun holder(): Pair<Process, String?> {
        val java = Path.of(System.getProperty("java.home"), "bin", "java").toString()
        val process = ProcessBuilder(
            java, "-cp", System.getProperty("java.class.path"), LockHolder::class.java.name, paths.root.toString(),
        ).redirectError(ProcessBuilder.Redirect.INHERIT).start().also { processes += it }
        return process to process.inputReader().readLine()
    }

    @Test
    fun `a second process doesn't get the lock`() {
        assertNotNull(SingleInstance.acquire(paths)).use {
            assertEquals("taken", holder().second)
        }
        assertEquals("locked", holder().second)
        assertNull(SingleInstance.acquire(paths))
    }

    @Test
    fun `the lock is free after a kill`() {
        val [process, answer] = holder()
        assertEquals("locked", answer)
        assertNull(SingleInstance.acquire(paths))

        // Only the JVM that was started here.
        process.destroyForcibly().waitFor()

        assertNotNull(SingleInstance.acquire(paths)).close()
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "Windows has other permissions")
    fun `the file stays, and only its owner can read what the app makes`() {
        assertNotNull(SingleInstance.acquire(paths)).close()

        assertEquals(true, paths.lock.exists())
        assertEquals("rw-------", PosixFilePermissions.toString(paths.lock.getPosixFilePermissions()))
        assertEquals("rwx------", PosixFilePermissions.toString(paths.root.getPosixFilePermissions()))
    }
}
