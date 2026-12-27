package no.rosbach.pass.app.store

import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.exists
import kotlin.io.path.fileSize
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.notExists
import kotlin.io.path.readText
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class CopiedKeysTest {
    @TempDir
    lateinit var root: Path

    private val directory by lazy { root.resolve("keys") }
    private val keys by lazy { CopiedKeys(directory) }

    private fun copy(name: String?, content: String = "key") = keys.copy(name) { content.byteInputStream() }

    @Test
    fun `a copy has the name and the content, and is gone with its folder when it is deleted`() {
        val first = copy("alice.asc", "one")
        val second = copy("alice.asc", "two")
        assertEquals(listOf("alice.asc", "alice.asc"), listOf(first.name, second.name))
        assertEquals(listOf("one", "two"), listOf(first.readText(), second.readText()))

        keys.delete(first)
        assertTrue(first.notExists())
        assertEquals(listOf(second.parent), directory.listDirectoryEntries())
        keys.delete(second)
        assertEquals(emptyList(), directory.listDirectoryEntries())
    }

    @Test
    fun `a name never leads out of the directory`() {
        val names = listOf(null, "", " ", ".", "..", "../../evil", "/etc/passwd", "a/..", "a\u0000b", "x".repeat(500))
        for (name in names) {
            val copy = copy(name)
            assertEquals(directory, copy.normalize().parent.parent, "$name")
            assertTrue(copy.exists(), "$name")
        }
        assertEquals("evil", copy("../../evil").name)
        assertEquals("key", copy("..").name)
    }

    @Test
    fun `no more is copied than tells that a file is too large`() {
        val endless = object : InputStream() {
            override fun read() = 1
        }
        assertEquals(1024L * 1024 + 1, keys.copy("large") { endless }.fileSize())
    }

    @Test
    fun `nothing is left of a file that can't be read`() {
        val broken = object : InputStream() {
            private var count = 0
            override fun read() = if (count++ < 10) 1 else throw IOException("gone")
        }
        val sources = listOf<() -> InputStream?>({ broken }, { null }, { throw IOException("not there") })
        for (open in sources) assertTrue(keys.copy("alice.asc", open).notExists())
        assertTrue(directory.notExists() || directory.listDirectoryEntries().isEmpty())
        // It is still told by its name.
        assertEquals("alice.asc", keys.copy("alice.asc") { null }.name)
    }

    @Test
    fun `those from before are deleted, and nothing that a link leads to`() {
        keys.deleteAll()
        val _ = copy("a.asc")
        val _ = copy("b.asc")
        val elsewhere = root.resolve("elsewhere").createDirectories()
        elsewhere.resolve("file").writeText("stays")
        directory.resolve("link").createSymbolicLinkPointingTo(elsewhere)
        keys.deleteAll()
        assertTrue(Files.notExists(directory))
        assertEquals("stays", elsewhere.resolve("file").readText())
    }
}
