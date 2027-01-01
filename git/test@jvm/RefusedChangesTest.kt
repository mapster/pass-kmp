package no.rosbach.pass.git

import kotlinx.coroutines.runBlocking
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.FilesChangedOutside
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.SyncResult.Synced
import no.rosbach.pass.gitsim.GitTestServer
import no.rosbach.pass.gitsim.RemoteFile
import no.rosbach.pass.gitsim.commitFiles
import no.rosbach.pass.gitsim.file
import org.eclipse.jgit.lib.FileMode
import org.eclipse.jgit.lib.ObjectId
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.nio.file.attribute.FileTime
import java.time.Instant
import kotlin.io.path.appendText
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.setLastModifiedTime
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Files that something else than the app has changed. */
class RefusedChangesTest {
    @TempDir
    lateinit var directory: Path

    private lateinit var server: GitTestServer
    private lateinit var device: TestDevice

    @BeforeEach
    fun start(): Unit = runBlocking {
        server = GitTestServer(directory.resolve("remote.git"), sshPublicKey(testKey))
        start(*FILES.map { file(it, "committed") }.toTypedArray())
    }

    private fun start(vararg files: RemoteFile) {
        server.repository.commitFiles("main", *files)
        device = TestDevice(directory, "device", server, testKey)
        server.commands.clear()
    }

    @AfterEach
    fun close() {
        if (::device.isInitialized) device.store.close()
        server.close()
    }

    private val serverTip: ObjectId get() = server.repository.resolve("refs/heads/main")
    private fun path(name: String): Path = device.target.resolve(name)
    private fun index() = path(".git/index").readBytes()

    private fun refused(vararg paths: String) = FilesChangedOutside("${device.target}", paths.toList()).err()

    /** Adds [added] on the server, as if another device had pushed it. */
    private fun pushedByOther(added: String) {
        val files = server.repository.files() + (added to "other".encodeToByteArray())
        val _ = server.repository.commitFiles("main", *files.map { RemoteFile(it.key, it.value) }.toTypedArray())
    }

    /**
     * After [change], a sync names [paths], and changes nothing anywhere. After [undo], it syncs again. Another device
     * has pushed something, which would be integrated.
     */
    private suspend fun assertRefused(vararg paths: String, undo: () -> Unit = ::restore, change: () -> Unit) {
        pushedByOther("personal/other.gpg")
        val [tip, head] = serverTip to device.head
        change()
        val [files, index] = device.files to index()

        repeat(2) { assertEquals(refused(*paths), device.sync()) }

        assertEquals(tip, serverTip)
        assertEquals(emptyList(), server.commands.toList(), "the server needn't be asked")
        assertEquals(0, device.pinRequests.get())
        assertEquals(head, device.head)
        assertEquals(files, device.files)
        assertContentEquals(index, index(), "git restore goes by the index")

        undo()
        assertEquals(Synced(pulled = 1, pushed = 0).ok(), device.sync())
        assertEquals(serverTip, device.head)
        assertEquals(FILES.toSet() + "personal/other.gpg", device.files.keys)
        device.assertClean()
    }

    /** What `git restore .` does. */
    private fun restore() {
        val _ = device.inspect { checkout().setAllPaths(true).call() }
    }

    @Test
    fun `a deleted file`() = runBlocking { assertRefused("a.gpg") { path("a.gpg").deleteExisting() } }

    @Test
    fun `a changed file`() = runBlocking { assertRefused("personal/b.gpg") { path("personal/b.gpg").writeText("new") } }

    @Test
    fun `a file whose content was changed, but neither its size nor its time`() = runBlocking {
        val file = path("a.gpg")
        // Old enough for git to trust the time.
        val time = FileTime.from(Instant.now().minusSeconds(1000))
        file.setLastModifiedTime(time)
        device.inspect { val _ = status().call() }
        assertRefused("a.gpg", undo = { file.writeText("committed") }) {
            file.writeText("COMMITTED")
            file.setLastModifiedTime(time)
        }
    }

    @Test
    fun `an added file`() = runBlocking {
        assertRefused("notes.txt", undo = { path("notes.txt").deleteExisting() }) { path("notes.txt").writeText("mine") }
    }

    @Test
    fun `an entry that the ignore rules leave out`() = runBlocking {
        path(".git/info/exclude").appendText("*\n")
        assertRefused("personal/new.gpg", undo = { path("personal/new.gpg").deleteExisting() }) {
            path("personal/new.gpg").writeText("mine")
        }
    }

    @Test
    fun `all files deleted`() = runBlocking {
        assertRefused(*FILES.sorted().toTypedArray()) {
            for (name in FILES) path(name).deleteExisting()
            path("personal").deleteExisting()
        }
    }

    @Test
    fun `a file in the place of a directory, and the other way around`() = runBlocking {
        assertRefused("a.gpg", "a.gpg/inside", "personal", "personal/b.gpg", "personal/c.gpg", undo = {
            path("a.gpg/inside").deleteExisting()
            path("a.gpg").deleteExisting()
            path("personal").deleteExisting()
            restore()
        }) {
            path("a.gpg").deleteExisting()
            path("a.gpg").createDirectories().resolve("inside").writeText("mine")
            path("personal/b.gpg").deleteExisting()
            path("personal/c.gpg").deleteExisting()
            path("personal").deleteExisting()
            path("personal").writeText("mine")
        }
    }

    @Test
    fun `what was staged but is as committed is no change`() = runBlocking {
        pushedByOther("personal/other.gpg")
        path("a.gpg").writeText("new")
        path("personal/b.gpg").deleteExisting()
        device.inspect { val _ = add().setAll(true).call() }
        path("a.gpg").writeText("committed")
        path("personal/b.gpg").writeText("committed")

        assertEquals(Synced(pulled = 1, pushed = 0).ok(), device.sync())

        assertEquals(serverTip, device.head)
        device.assertClean()
    }

    @Test
    fun `a change while the server is asked is found before anything is integrated`() = runBlocking<Unit> {
        pushedByOther("personal/other.gpg")
        val [tip, head] = serverTip to device.head
        server.beforeCommand = { path("a.gpg").writeText("new") }

        assertEquals(refused("a.gpg"), device.sync())

        assertEquals(tip, serverTip)
        assertEquals(head, device.head)
        assertEquals("new", path("a.gpg").readText())
        assertFalse(path("personal/other.gpg").exists())
    }

    @Test
    fun `an entry in the directory of a submodule`() = runBlocking {
        device.store.close()
        val _ = device.target.toFile().deleteRecursively()
        start(file("a.gpg", "committed"), RemoteFile("sub", "any".encodeToByteArray(), FileMode.GITLINK))
        assertEquals(Synced(0, 0).ok(), device.sync())
        path("sub").createDirectories().resolve("mine.gpg").writeText("mine")

        assertEquals(refused("sub"), device.sync())
    }

    @Test
    fun `an integration that was interrupted is finished, and is no change`() = runBlocking {
        pushedByOther("personal/other.gpg")
        // The files are there, and the branch hasn't moved yet.
        val lock = path(".git/refs/heads/main.lock")
        server.beforeCommand = { lock.writeText("") }
        assertIs<Outcome.Err<*>>(device.sync())
        assertTrue(path("personal/other.gpg").exists())
        server.beforeCommand = {}
        lock.deleteExisting()

        assertEquals(Synced(pulled = 0, pushed = 0).ok(), device.sync())

        assertEquals(serverTip, device.head)
        device.assertClean()
    }

    @Test
    fun `what a commit wouldn't have is no change`() = runBlocking {
        device.store.close()
        val _ = device.target.toFile().deleteRecursively()
        fun content(text: String) = text.encodeToByteArray()
        val odd = listOf(
            RemoteFile("run.sh", content("#!/bin/sh\n"), FileMode.EXECUTABLE_FILE),
            RemoteFile("link.gpg", content("elsewhere"), FileMode.SYMLINK),
            RemoteFile("sub", content("any"), FileMode.GITLINK),
            file(".gitattributes", "* text eol=crlf\n"),
            file(".gitignore", "*\n"),
            file(".gpg-id", "one\ntwo\n"),
            // On macOS, Java gives this name in another form than git has it.
            file(if (OS.MAC.isCurrentOs) "personal/cafe.gpg" else "personal/cafe\u0301.gpg", "entry\n"),
            file("personal/empty.gpg", ""),
        )
        start(*odd.toTypedArray())
        assertTrue("\r\n" in path(".gpg-id").readText())
        path("ignored").writeText("mine")
        path(".example.com.tmp-00000000-0000-0000-0000-000000000000").writeText("partial")
        path("link.gpg").writeText("elsewhere") // the same content, with a new time

        repeat(4) { round ->
            // Only two of them bring something.
            val pulled = (round + 1) % 2
            if (pulled == 1) {
                server.repository.commitFiles("main", *odd.toTypedArray(), file("new$round.gpg", "new"))
            }
            val tip = serverTip
            assertEquals(Synced(pulled, pushed = 0).ok(), device.sync(), "Round $round")
            assertEquals(tip, serverTip)
            assertEquals(tip, device.head)
        }
        assertTrue(server.commands.none { it.startsWith("git-receive-pack") })
    }

    @Test
    fun `what the app saves is no such change`() = runBlocking {
        device.save("personal/new.gpg", "new")
        assertEquals(Synced(pulled = 0, pushed = 1).ok(), device.sync())
    }

    private companion object {
        val testKey = TestKeys.rsa()
        val FILES = listOf("a.gpg", "personal/b.gpg", "personal/c.gpg")
    }
}
