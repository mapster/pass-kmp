package no.rosbach.pass.core.files

import java.io.IOException
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.FileAttribute
import java.nio.file.attribute.PosixFilePermissions
import java.util.UUID

/**
 * A small file only its owner can read, replaced atomically and forced to disk.
 *
 * Both functions throw `IOException`, which the caller translates to an error value of its own. Neither is
 * synchronized: a caller that writes what it read has to keep others out in between.
 */
class PrivateFile(val path: Path) {
    /** The content, or null when the file doesn't exist. */
    @Throws(IOException::class)
    fun read(): ByteArray? = try {
        Files.readAllBytes(path)
    } catch (_: NoSuchFileException) {
        null
    }

    /**
     * Replaces the file in one step, so a crash leaves the old content or the new. The file is 0600, also when the one
     * it replaces was more readable. Missing parents are created as 0700, and existing ones keep their mode.
     */
    @Throws(IOException::class)
    fun write(content: ByteArray) {
        val directory = path.toAbsolutePath().parent
        // Some JDK versions refuse an existing directory that is a symlink.
        if (!Files.isDirectory(directory)) Files.createDirectories(directory, *ownerOnly("rwx------"))
        val temp = directory.resolve(".${path.fileName}.tmp-${UUID.randomUUID()}")
        try {
            Files.createFile(temp, *ownerOnly("rw-------"))
            FileChannel.open(temp, StandardOpenOption.WRITE).use { channel ->
                val buffer = ByteBuffer.wrap(content)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            Files.move(temp, path, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
        } finally {
            Files.deleteIfExists(temp)
        }
    }

    /** Creation attributes for these POSIX [permissions]; none on a filesystem without them. */
    private fun ownerOnly(permissions: String): Array<FileAttribute<*>> =
        if ("posix" in path.fileSystem.supportedFileAttributeViews()) {
            arrayOf(PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString(permissions)))
        } else {
            emptyArray()
        }
}
