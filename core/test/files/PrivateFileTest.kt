package no.rosbach.pass.core.files

import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.createDirectory
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull

class PrivateFileTest {
    @TempDir
    lateinit var directory: Path

    private val path get() = directory.resolve("a/b/file")

    private fun assumePosix() = assumeTrue("posix" in directory.fileSystem.supportedFileAttributeViews())

    private fun setPermissions(path: Path, permissions: String) {
        Files.setPosixFilePermissions(path, PosixFilePermissions.fromString(permissions))
    }

    private fun permissions(path: Path) = PosixFilePermissions.toString(Files.getPosixFilePermissions(path))

    @Test
    fun `what was written is read back`() {
        PrivateFile(path).write("old, and longer".encodeToByteArray())
        PrivateFile(path).write("new".encodeToByteArray())

        assertContentEquals("new".encodeToByteArray(), PrivateFile(path).read())
        assertEquals(listOf("file"), path.parent.listDirectoryEntries().map { it.name }, "no temp file is left")
    }

    @Test
    fun `only a missing file reads as null`() {
        assertNull(PrivateFile(path).read())

        path.createDirectories()
        assertFailsWith<IOException> { PrivateFile(path).read() }
    }

    @Test
    fun `is 0600 in a 0700 directory`() {
        assumePosix()
        PrivateFile(path).write("content".encodeToByteArray())

        assertEquals("rw-------", permissions(path))
        assertEquals("rwx------", permissions(directory.resolve("a/b")))
        assertEquals("rwx------", permissions(directory.resolve("a")))
    }

    @Test
    fun `replacing a readable file makes it private, and its directory keeps its mode`() {
        assumePosix()
        path.parent.createDirectories()
        path.writeText("old")
        setPermissions(path, "rw-r--r--")
        setPermissions(path.parent, "rwxr-xr-x")

        PrivateFile(path).write("new".encodeToByteArray())

        assertEquals("rw-------", permissions(path))
        assertEquals("rwxr-xr-x", permissions(path.parent))
    }

    @Test
    fun `a failed write keeps the old content`() {
        assumePosix()
        val file = PrivateFile(path)
        file.write("old".encodeToByteArray())
        setPermissions(path.parent, "r-x------")
        try {
            assumeTrue(!Files.isWritable(path.parent), "root can write anywhere")
            assertFailsWith<IOException> { file.write("new".encodeToByteArray()) }

            assertContentEquals("old".encodeToByteArray(), file.read())
        } finally {
            setPermissions(path.parent, "rwx------")
        }
    }

    @Test
    fun `a failed write leaves no temp file`() {
        // A file can't replace a directory, so the last step fails.
        path.parent.createDirectories()
        path.createDirectory()

        assertFailsWith<IOException> { PrivateFile(path).write("new".encodeToByteArray()) }

        assertEquals(listOf("file"), path.parent.listDirectoryEntries().map { it.name })
    }
}
