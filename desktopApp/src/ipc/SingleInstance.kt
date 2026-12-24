package no.rosbach.pass.ipc

import no.rosbach.pass.app.AppPaths
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.channels.OverlappingFileLockException
import java.nio.file.StandardOpenOption.CREATE
import java.nio.file.StandardOpenOption.WRITE

/**
 * Held for as long as the app runs. The lock is on [AppPaths.lock]. That file stays when the app ends, since only the
 * lock on it counts, which the system lets go of however the app ends.
 */
class SingleInstance private constructor(private val file: FileChannel) : AutoCloseable {
    /** Lets go of the lock. Doing it again does nothing. */
    override fun close() = file.close()

    companion object {
        /**
         * Takes the lock, or returns null when another process has it. A process that has it must not try again: on
         * some systems, that would let go of it.
         */
        @Throws(IOException::class)
        fun acquire(paths: AppPaths): SingleInstance? {
            paths.root.createOwnDirectory()
            val file = FileChannel.open(paths.lock, setOf(CREATE, WRITE), *paths.lock.ownerOnly("rw-------"))
            var isLocked = false
            try {
                isLocked = file.tryLock() != null
            } catch (_: OverlappingFileLockException) {
                // It is this process that has it.
            } finally {
                if (!isLocked) file.close()
            }
            return if (isLocked) SingleInstance(file) else null
        }
    }
}
