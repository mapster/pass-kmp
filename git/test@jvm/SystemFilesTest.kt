package no.rosbach.pass.git

import kotlinx.coroutines.runBlocking
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.FilesChangedOutside
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.SyncResult.Synced
import no.rosbach.pass.gitsim.GitTestServer
import no.rosbach.pass.gitsim.commitFiles
import no.rosbach.pass.gitsim.file
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** The files that macOS and Windows put in folders on their own, such as `.DS_Store`. */
class SystemFilesTest {
    @TempDir
    lateinit var directory: Path

    private lateinit var server: GitTestServer
    private lateinit var device: TestDevice

    @BeforeEach
    fun start(): Unit = runBlocking {
        server = GitTestServer(directory.resolve("remote.git"), sshPublicKey(testKey))
        push(ENTRIES)
        device = TestDevice(directory, "device", server, testKey)
    }

    @AfterEach
    fun close() {
        if (::device.isInitialized) device.store.close()
        server.close()
    }

    private val serverFiles get() = server.repository.files().mapValues { it.value.decodeToString() }

    /** Makes the server have exactly [files]. */
    private fun push(files: Map<String, String>) {
        server.repository.commitFiles("main", *files.map { file(it.key, it.value) }.toTypedArray())
    }

    private fun writeAll(content: String) = PATHS.forEach { device.write(it, content) }

    private fun assertNotUncommitted() = assertEquals(false.ok(), device.store.hasUncommittedFiles())

    @Test
    fun `it is no change, and never committed`() = runBlocking {
        writeAll("mine")
        assertNotUncommitted()

        assertEquals(Synced(0, 0).ok(), device.sync())
        device.save("personal/new.gpg", "new")
        assertEquals(Synced(0, 1).ok(), device.sync())
        push(serverFiles + ("work/other.gpg" to "other"))
        assertEquals(Synced(1, 0).ok(), device.sync())

        val entries = ENTRIES + mapOf("personal/new.gpg" to "new", "work/other.gpg" to "other")
        assertEquals(entries, serverFiles)
        assertEquals(entries + PATHS.associateWith { "mine" }, device.files)
    }

    @Test
    fun `it is no change, and never committed, also when one is committed and the system has changed or deleted it`() =
        runBlocking {
            val committed = ENTRIES + PATHS.associateWith { "committed" }
            push(committed)
            assertEquals(Synced(1, 0).ok(), device.sync())
            val ways = listOf<() -> Unit>(
                { writeAll("mine") },
                { PATHS.forEach { device.target.resolve(it).deleteExisting() } },
            )
            for ([i, change] in ways.withIndex()) {
                change()
                assertNotUncommitted()

                assertEquals(Synced(0, 0).ok(), device.sync())
                device.save("personal/new$i.gpg", "new")
                assertEquals(Synced(0, 1).ok(), device.sync())
                push(serverFiles + ("work/other$i.gpg" to "other"))
                assertEquals(Synced(1, 0).ok(), device.sync())
                assertEquals(committed, serverFiles.filterKeys { it in committed })
                assertEquals(serverFiles, device.committed)
                assertEquals(ENTRIES, device.files.filterKeys { it in ENTRIES })
                assertEquals("other", device.files["work/other$i.gpg"])
            }
        }

    @Test
    fun `a sync that brings one replaces the one that is here`() = runBlocking {
        writeAll("mine")
        push(ENTRIES + PATHS.associateWith { "theirs" })
        assertEquals(Synced(1, 0).ok(), device.sync())
        assertEquals(serverFiles, device.files)

        // The same for one that was committed here already.
        writeAll("mine")
        push(ENTRIES + PATHS.associateWith { "theirs 2" })
        assertEquals(Synced(1, 0).ok(), device.sync())
        assertEquals(serverFiles, device.files)
        device.assertClean()

        writeAll("mine")
        push(ENTRIES)
        assertEquals(Synced(1, 0).ok(), device.sync())
        assertEquals(ENTRIES, device.files)
    }

    @Test
    fun `an interrupted sync that brings one replaces the one that is here`() = runBlocking {
        val lock = device.target.resolve(".git/refs/heads/main.lock")
        // At first none is committed, and then all are.
        for (content in listOf("theirs", "theirs 2")) {
            push(ENTRIES + PATHS.associateWith { content })
            server.beforeCommand = { lock.writeText("") }
            assertIs<Outcome.Err<*>>(device.sync())
            server.beforeCommand = {}
            lock.deleteExisting()
            writeAll("mine")
            device.target.resolve(PATHS.first()).deleteExisting()

            assertEquals(Synced(0, 0).ok(), device.sync())

            assertEquals(serverFiles, device.files)
        }
    }

    @Test
    fun `other files with such a name in their path still count`() = runBlocking {
        val inside = "personal/.DS_Store/mine.gpg"
        device.target.resolve(inside).apply { parent.createDirectories() }.writeText("mine")
        device.write("personal/my desktop.ini", "mine")

        val expected = FilesChangedOutside("${device.target}", listOf(inside, "personal/my desktop.ini"))
        assertEquals(expected.err(), device.sync())
    }

    private companion object {
        val testKey = TestKeys.rsa()
        val ENTRIES = mapOf(".gpg-id" to "test@example.invalid\n", "personal/a.gpg" to "a")
        val PATHS = listOf(
            ".DS_Store", "personal/.DS_Store", "personal/deep/.ds_store", "Thumbs.db", "personal/THUMBS.DB",
            "desktop.ini", "personal/deep/Desktop.ini",
        )
    }
}
