package no.rosbach.pass.git

import kotlinx.coroutines.runBlocking
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.errors.FilesChangedOutside
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.FileChange
import no.rosbach.pass.core.sync.SyncResult.Synced
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.gitsim.GitTestServer
import no.rosbach.pass.gitsim.RemoteFile
import no.rosbach.pass.gitsim.commitFiles
import no.rosbach.pass.gitsim.file
import org.eclipse.jgit.lib.FileMode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.createFile
import kotlin.io.path.createSymbolicLinkPointingTo
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.getPosixFilePermissions
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isDirectory
import kotlin.io.path.readText
import kotlin.io.path.relativeTo
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Putting back what something else than the app has changed. */
class SetAsideTest {
    @TempDir
    lateinit var directory: Path

    private lateinit var server: GitTestServer
    private lateinit var device: TestDevice
    private val aside by lazy { directory.resolve("app/set-aside/2026-01-02") }

    @BeforeEach
    fun start(): Unit = runBlocking {
        server = GitTestServer(directory.resolve("remote.git"), sshPublicKey(testKey))
        start(*FILES.map { file(it, "committed") }.toTypedArray())
    }

    private fun start(vararg files: RemoteFile) {
        server.repository.commitFiles("main", *files)
        device = TestDevice(directory, "device", server, testKey)
    }

    /** With other files than [FILES]. */
    private fun startAgain(vararg files: RemoteFile) {
        device.store.close()
        val _ = device.target.toFile().deleteRecursively()
        start(*files)
    }

    @AfterEach
    fun close() {
        if (::device.isInitialized) device.store.close()
        server.close()
    }

    private fun path(name: String): Path = device.target.resolve(name)

    /** What was moved, by path. */
    private val movedFiles: Map<String, String> get() = filesIn(aside)

    private fun filesIn(root: Path): Map<String, String> =
        if (!root.exists()) emptyMap()
        else Files.walk(root).use { it.toList() }.filter { !it.isDirectory(LinkOption.NOFOLLOW_LINKS) }
            .associate { it.relativeTo(root).invariantSeparatorsPathString to it.readText() }

    private suspend fun setAside(): Outcome<SetAside, GitIoFailure> = device.store.setAsideOutsideChanges(aside)

    private fun failure(outcome: Outcome<SetAside, GitIoFailure>): String =
        assertIs<Outcome.Err<GitIoFailure>>(outcome).error.detail

    /** Everything is as committed, and a sync has nothing to do. */
    private suspend fun assertPutBack() {
        assertEquals(FILES.associateWith { "committed" }, device.files)
        device.assertClean()
        val tip = server.repository.resolve("refs/heads/main")
        assertEquals(Synced(pulled = 0, pushed = 0).ok(), device.sync())
        assertEquals(tip, server.repository.resolve("refs/heads/main"))
        assertEquals(tip, device.head)
    }

    /** As [GitStoreRepository.setAsideOutsideChanges], with another way to [rename]. */
    private fun setAsideWith(rename: (Path, Path) -> Unit): Outcome<SetAside, GitIoFailure> = device.inspect {
        OutsideChanges(repository, InterruptedIntegration(repository, caseInsensitive = false), rename).setAside(aside)
    }

    @Test
    fun `changed and added files are moved, deleted ones come back, and a sync works again`() = runBlocking {
        path("a.gpg").writeText("changed")
        path("personal/b.gpg").deleteExisting()
        path("work/new.gpg").apply { parent.createDirectories() }.writeText("added")
        path("notes.txt").writeText("notes")
        assertIs<Outcome.Err<*>>(device.sync())

        val expected = SetAside(aside, listOf("a.gpg", "notes.txt", "work/new.gpg"), listOf("a.gpg", "personal/b.gpg"))
        assertEquals(expected.ok(), setAside())

        assertEquals(mapOf("a.gpg" to "changed", "notes.txt" to "notes", "work/new.gpg" to "added"), movedFiles)
        assertFalse(path("work").exists())
        assertPutBack()
    }

    @Test
    fun `without any change nothing is made`() = runBlocking {
        assertEquals(SetAside(aside, emptyList(), emptyList()).ok(), setAside())
        assertFalse(aside.exists())
        assertPutBack()
    }

    @Test
    fun `a wiped folder comes back, and no deletion is pushed`() = runBlocking {
        for (name in FILES) path(name).deleteExisting()
        path("personal").deleteExisting()
        assertEquals(SetAside(aside, emptyList(), FILES).ok(), setAside())
        assertFalse(aside.exists())
        assertPutBack()
    }

    @Test
    fun `only the user can read what is moved, and what is put back`() = runBlocking {
        assumeTrue("posix" in directory.fileSystem.supportedFileAttributeViews())
        path("work/deep/new.gpg").apply { parent.createDirectories() }.writeText("added")
        path("work/deep/new.gpg").setPosixFilePermissions(PosixFilePermissions.fromString("rw-r--r--"))
        path("personal/b.gpg").deleteExisting()
        path("personal/c.gpg").deleteExisting()
        path("personal").deleteExisting()
        val _ = setAside().throwIfError()

        fun mode(file: Path) = PosixFilePermissions.toString(file.getPosixFilePermissions())
        for (made in listOf(aside.parent, aside, aside.resolve("work/deep"), path("personal"))) {
            assertEquals("rwx------", mode(made), "$made")
        }
        assertEquals("rw-------", mode(aside.resolve("work/deep/new.gpg")))
        assertEquals("rw-------", mode(path("personal/b.gpg")))
    }

    @Test
    fun `a change of the app that was interrupted is finished first, and isn't moved`() = runBlocking {
        device.reopen { step -> if (step == ChangeStep.REPLACE_INDEX && isStopping) throw IOException("stop") }
        isStopping = true
        assertIs<Outcome.Err<*>>(saveInterrupted())
        isStopping = false
        path("a.gpg").writeText("changed")

        assertEquals(SetAside(aside, listOf("a.gpg"), listOf("a.gpg")).ok(), setAside())

        assertEquals("saved", path("personal/new.gpg").readText())
        assertEquals("saved", device.committed["personal/new.gpg"])
        assertEquals("committed", path("a.gpg").readText())
        assertEquals(Synced(pulled = 0, pushed = 1).ok(), device.sync())
    }

    @Test
    fun `when an interrupted change can't be finished, nothing is moved`() = runBlocking {
        device.reopen { step -> if (step == ChangeStep.REPLACE_INDEX && isStopping) throw IOException("stop") }
        isStopping = true
        assertIs<Outcome.Err<*>>(saveInterrupted())
        path("a.gpg").writeText("changed")
        path("personal/b.gpg").deleteExisting()
        val before = device.files

        assertContains(failure(setAside()), "stop")

        assertEquals(before, device.files)
        assertFalse(aside.exists())
        isStopping = false
        assertEquals(SetAside(aside, listOf("a.gpg"), listOf("a.gpg", "personal/b.gpg")).ok(), setAside())
    }

    @Volatile
    private var isStopping = false

    private suspend fun saveInterrupted() = device.store.exclusive {
        change("Save it", listOf(FileChange("personal/new.gpg", Ciphertext("saved".encodeToByteArray()))))
    }

    @Test
    fun `nothing is replaced in the directory`() = runBlocking {
        aside.resolve("personal").createDirectories().resolve("b.gpg").writeText("earlier")
        path("a.gpg").writeText("changed")
        path("personal/b.gpg").writeText("changed too")

        val detail = failure(setAside())

        assertContains(detail, "The file personal/b.gpg can't be moved")
        assertContains(detail, "What was moved is in $aside")
        assertEquals(mapOf("a.gpg" to "changed", "personal/b.gpg" to "earlier"), movedFiles)
        assertEquals("changed too", path("personal/b.gpg").readText())
        assertEquals("committed", path("a.gpg").readText())
    }

    @Test
    fun `when a file can't be moved, nothing is put back over it`() = runBlocking<Unit> {
        path("a.gpg").writeText("changed")
        path("personal/b.gpg").writeText("changed too")
        path("personal/c.gpg").deleteExisting()

        val detail = failure(setAsideWith { from, to ->
            if (from.endsWith("b.gpg")) throw AccessDeniedException("$from")
            Files.move(from, to, StandardCopyOption.ATOMIC_MOVE)
        })

        assertContains(detail, "The file personal/b.gpg can't be moved (AccessDeniedException")
        assertEquals("changed too", path("personal/b.gpg").readText())
        assertEquals(mapOf("a.gpg" to "changed"), movedFiles)
        assertEquals("committed", path("a.gpg").readText())
        assertEquals("committed", path("personal/c.gpg").readText())
        // It is still refused, and never pushed.
        val refused = FilesChangedOutside("${device.target}", listOf("personal/b.gpg"))
        assertEquals(refused, assertIs<Outcome.Err<*>>(device.sync()).error)
    }

    @Test
    fun `a file that is written again meanwhile isn't replaced`() = runBlocking {
        path("a.gpg").writeText("changed")
        val outcome = setAsideWith { from, to ->
            val _ = Files.move(from, to, StandardCopyOption.ATOMIC_MOVE)
            from.writeText("again")
        }
        assertContains(failure(outcome), "The file a.gpg can't be moved (FileAlreadyExistsException")
        assertEquals("again", path("a.gpg").readText())
        assertEquals(mapOf("a.gpg" to "changed"), movedFiles)
    }

    private val otherSystem: (Path, Path) -> Unit =
        { from, to -> throw AtomicMoveNotSupportedException("$from", "$to", "another device") }

    @Test
    fun `to another file system it is copied, and then deleted`() = runBlocking {
        path("a.gpg").writeText("changed")
        path("work/new.gpg").apply { parent.createDirectories() }.writeText("added")
        val _ = path("link").createSymbolicLinkPointingTo(Path.of("a.gpg"))

        val expected = SetAside(aside, listOf("a.gpg", "link", "work/new.gpg"), listOf("a.gpg"))
        assertEquals(expected.ok(), setAsideWith(otherSystem))

        assertEquals("changed", aside.resolve("a.gpg").readText())
        assertEquals("added", aside.resolve("work/new.gpg").readText())
        assertEquals(Path.of("a.gpg"), Files.readSymbolicLink(aside.resolve("link")))
        if ("posix" in directory.fileSystem.supportedFileAttributeViews()) {
            assertEquals("rw-------", PosixFilePermissions.toString(aside.resolve("a.gpg").getPosixFilePermissions()))
        }
        assertPutBack()
    }

    @Test
    fun `when only the copy could be made, it says where that is`() = runBlocking {
        assumeTrue("posix" in directory.fileSystem.supportedFileAttributeViews())
        path("personal/b.gpg").writeText("changed")
        val folder = path("personal")
        folder.setPosixFilePermissions(PosixFilePermissions.fromString("r-x------"))
        try {
            assumeFalse(Files.isWritable(folder), "root can delete from it")
            val detail = failure(setAsideWith(otherSystem))
            assertContains(detail, "The file personal/b.gpg can't be moved")
            assertContains(detail, "$aside")
            assertFalse("No file was moved" in detail, detail)
        } finally {
            folder.setPosixFilePermissions(PosixFilePermissions.fromString("rwx------"))
        }
        assertEquals(mapOf("personal/b.gpg" to "changed"), movedFiles)
        assertEquals("changed", path("personal/b.gpg").readText())
    }

    @Test
    fun `to a real other file system`() = runBlocking {
        val shared = Path.of("/dev/shm")
        assumeTrue(shared.isDirectory() && Files.getFileStore(shared) != Files.getFileStore(directory))
        val other = Files.createTempDirectory(shared, "passkmp-test")
        try {
            path("a.gpg").writeText("changed")
            val target = other.resolve("aside")
            assertEquals(
                SetAside(target, listOf("a.gpg"), listOf("a.gpg")).ok(), device.store.setAsideOutsideChanges(target),
            )
            assertEquals(mapOf("a.gpg" to "changed"), filesIn(target))
            assertPutBack()
        } finally {
            val _ = other.toFile().deleteRecursively()
        }
    }

    @Test
    fun `a file in the place of a directory, and the other way around, also with ignored files`() = runBlocking {
        path(".git/info/exclude").writeText("*.txt\n")
        path("a.gpg").deleteExisting()
        path("a.gpg/deep").createDirectories().resolve("inside.gpg").writeText("inside")
        path("a.gpg/ignored.txt").writeText("ignored")
        path("personal/b.gpg").deleteExisting()
        path("personal/c.gpg").deleteExisting()
        path("personal").deleteExisting()
        path("personal").writeText("a file")

        assertEquals(
            SetAside(aside, listOf("a.gpg/deep/inside.gpg", "a.gpg/ignored.txt", "personal"), FILES).ok(), setAside(),
        )

        assertEquals(
            mapOf("a.gpg/deep/inside.gpg" to "inside", "a.gpg/ignored.txt" to "ignored", "personal" to "a file"),
            movedFiles,
        )
        assertPutBack()
    }

    @Test
    fun `a link in the place of a directory is moved, and what it leads to stays`() = runBlocking {
        val elsewhere = directory.resolve("elsewhere").createDirectories()
        elsewhere.resolve("b.gpg").writeText("not the store's")
        path("personal/b.gpg").deleteExisting()
        path("personal/c.gpg").deleteExisting()
        path("personal").deleteExisting()
        val _ = path("personal").createSymbolicLinkPointingTo(elsewhere)

        assertEquals(SetAside(aside, listOf("personal"), FILES.drop(1)).ok(), setAside())

        assertEquals(mapOf("b.gpg" to "not the store's"), filesIn(elsewhere))
        assertPutBack()
    }

    @Test
    fun `ignored files and those of the system stay`() = runBlocking {
        path(".git/info/exclude").writeText("*.txt\n")
        path("notes.txt").writeText("mine")
        path(".DS_Store").createFile()
        assertEquals(SetAside(aside, emptyList(), emptyList()).ok(), setAside())
        assertTrue(path("notes.txt").exists() && path(".DS_Store").exists())
    }

    @Test
    fun `entries in the directories of submodules are moved`() = runBlocking {
        val any = "any".encodeToByteArray()
        startAgain(
            file("a.gpg", "committed"), RemoteFile("one", any, FileMode.GITLINK), RemoteFile("two", any, FileMode.GITLINK),
        )
        path("one/deep").createDirectories().resolve("mine.gpg").writeText("mine")
        path("two").createDirectories().resolve(".gpg-id").writeText("me")
        assertIs<Outcome.Err<*>>(device.sync())

        assertEquals(SetAside(aside, listOf("one/deep/mine.gpg", "two/.gpg-id"), emptyList()).ok(), setAside())
        assertEquals(Synced(0, 0).ok(), device.sync())
    }

    @Test
    fun `rules for git that were changed count no more once they are back`() = runBlocking {
        startAgain(file(".gitattributes", "* -text\n"), file("a.gpg", "committed"), file("notes.md", "one\r\ntwo\r\n"))
        path(".gitattributes").writeText("* text\n")
        val moved = setAside().throwIfError()
        assertContains(moved.moved, ".gitattributes")
        assertEquals("one\r\ntwo\r\n", path("notes.md").readText())
        assertEquals(Synced(0, 0).ok(), device.sync())
    }

    @Test
    fun `what was staged doesn't matter`() = runBlocking {
        path("a.gpg").writeText("changed")
        path("personal/b.gpg").deleteExisting()
        device.inspect { val _ = add().setAll(true).call() }
        assertEquals(SetAside(aside, listOf("a.gpg"), listOf("a.gpg", "personal/b.gpg")).ok(), setAside())
        assertPutBack()
    }

    private companion object {
        val testKey = TestKeys.rsa()
        val FILES = listOf("a.gpg", "personal/b.gpg", "personal/c.gpg")
    }
}
