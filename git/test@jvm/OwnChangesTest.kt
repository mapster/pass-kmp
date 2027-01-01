package no.rosbach.pass.git

import kotlinx.coroutines.runBlocking
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.ChangeError
import no.rosbach.pass.core.errors.FilesChangedOutside
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.NotChanged
import no.rosbach.pass.core.errors.StoreIoFailure
import no.rosbach.pass.core.errors.UnrepresentableNames
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.FileChange
import no.rosbach.pass.core.sync.SyncResult.Synced
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.gitsim.GitTestServer
import no.rosbach.pass.gitsim.RemoteFile
import no.rosbach.pass.gitsim.commitFiles
import no.rosbach.pass.gitsim.file
import org.eclipse.jgit.api.MergeResult
import org.eclipse.jgit.api.ResetCommand
import org.eclipse.jgit.lib.FileMode
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions.assumeFalse
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.io.IOException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import kotlin.io.path.createDirectories
import kotlin.io.path.createDirectory
import kotlin.io.path.createFile
import kotlin.io.path.deleteExisting
import kotlin.io.path.deleteIfExists
import kotlin.io.path.exists
import kotlin.io.path.getPosixFilePermissions
import kotlin.io.path.listDirectoryEntries
import kotlin.io.path.name
import kotlin.io.path.readText
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** What the app itself changes: that is a commit first, and only that is in the commit. */
class OwnChangesTest {
    @TempDir
    lateinit var directory: Path

    private lateinit var server: GitTestServer
    private lateinit var device: TestDevice

    @BeforeEach
    fun start(): Unit = runBlocking {
        server = GitTestServer(directory.resolve("remote.git"), sshPublicKey(testKey))
        server.repository.commitFiles("main", *BASE.map { file(it.key, it.value) }.toTypedArray())
        device = TestDevice(directory, "device", server, testKey)
    }

    @AfterEach
    fun close() {
        if (::device.isInitialized) device.store.close()
        server.close()
    }

    private fun path(name: String): Path = device.target.resolve(name)
    private fun name(name: String) = EntryName.parse(name).throwIfError()
    private val serverFiles get() = server.repository.files().mapValues { it.value.decodeToString() }

    /** Saves a new entry, or the one that is on disk. */
    private suspend fun write(name: String, content: String): Outcome<Unit, *> {
        val entry = Entry.parse(Plaintext(content.encodeToByteArray()))
        val [passwords, entryName] = device.passwords to name(name)
        return if (passwords.exists(entryName)) passwords.edit(entryName, entry, version(name))
        else passwords.create(entryName, entry)
    }

    private fun version(name: String) = device.passwords.versionOf(name(name)).throwIfError()

    private suspend fun change(
        vararg changes: Pair<String, String?>,
        relyingOn: List<String> = emptyList(),
    ): Outcome<Unit, ChangeError> = device.store.exclusive { change("Change", fileChanges(*changes), relyingOn) }

    private fun fileChanges(vararg changes: Pair<String, String?>) =
        changes.map { [path, content] -> FileChange(path, content?.let { Ciphertext(it.encodeToByteArray()) }) }

    /** The paths that the last commit changed. */
    private fun lastChanged(): List<String> = device.inspect {
        val head = headOf(repository)
        val before = repository.parseCommit(head.parents.single()).tree
        changedPaths(repository, before, files(repository, head.tree))
    }

    /** Deletes every file but those in [keep] and `.git`. */
    private fun wipe(vararg keep: String = arrayOf(".gpg-id")) {
        for (path in device.files.keys - keep.toSet()) path(path).deleteExisting()
        for (directory in device.target.listDirectoryEntries().filter { it.name != ".git" && Files.isDirectory(it) }) {
            directory.toFile().deleteRecursively()
        }
    }

    /** What `git restore .` does. */
    private fun restore() {
        val _ = device.inspect { checkout().setAllPaths(true).call() }
    }

    private fun assertNothingBegun() = device.inspect {
        assertEquals(emptyList(), repository.refDatabase.getRefsByPrefix("refs/passkmp/"))
    }

    /** Runs [block], and checks that it is refused and changes neither the files, the index nor the history. */
    private suspend fun assertRefused(what: String, block: suspend () -> Outcome<*, *>): String {
        fun state() = listOf(device.files, device.head, path(".git/index").toFile().readBytes().toList())
        val before = state()
        val detail = when (val error = assertIs<Outcome.Err<*>>(block(), what).error) {
            is NotChanged -> error.detail
            is StoreIoFailure -> error.detail.also { assertEquals("save", error.operation) }
            else -> error("$what: $error")
        }
        assertEquals(before, state(), what)
        assertNothingBegun()
        return detail
    }

    @Test
    fun `a save in a wiped clone records that entry and deletes nothing`() = runBlocking {
        wipe()

        write("personal/new", "new\n").throwIfError()

        assertEquals(listOf("personal/new.gpg"), lastChanged())
        assertEquals(BASE + ("personal/new.gpg" to "new\n"), device.committed)
        val missing = (BASE.keys - ".gpg-id").sorted()
        assertEquals(FilesChangedOutside("${device.target}", missing).err(), device.sync())
        assertEquals(BASE, serverFiles)

        restore()
        assertEquals(Synced(pulled = 0, pushed = 1).ok(), device.sync())
        assertEquals(BASE + ("personal/new.gpg" to "new\n"), serverFiles)
    }

    @Test
    fun `an entry that is missing here is never replaced`() = runBlocking {
        val ways = mapOf<String, () -> Unit>(
            "only that one" to { path("work/c.gpg").deleteExisting() },
            "nearly all" to {
                for (path in BASE.keys - ".gpg-id" - "personal/a.gpg") path(path).deleteExisting()
            },
        )
        for ([what, delete] in ways) {
            delete()

            val _ = assertRefused("a new entry, $what") { write("work/c", "new\n") }
            val _ = assertRefused("a rename onto it, $what") {
                device.passwords.move(name("personal/a"), name("work/c"))
            }
            val _ = assertRefused("a deletion, $what") { change("work/c.gpg" to null) }
            val _ = assertRefused("one of several, $what") { change("e.gpg" to "new", "work/c.gpg" to "new") }

            assertIs<FilesChangedOutside>(assertIs<Outcome.Err<*>>(device.sync()).error)
            restore()
            assertEquals(Synced(0, 0).ok(), device.sync())
            assertEquals(BASE, serverFiles)
        }
    }

    @Test
    fun `a file that has the new content already, but isn't committed, is refused`() = runBlocking {
        path("personal/a.gpg").writeText("new")
        path("e.gpg").writeText("new")
        for (path in listOf("personal/a.gpg", "e.gpg")) {
            val _ = assertRefused(path) { change(path to "new") }
        }
    }

    @Test
    fun `a rename in a clone that is wiped right after it loses nothing`() = runBlocking {
        val renamed = BASE - "personal/a.gpg" + ("new/moved.gpg" to "a")
        device.passwords.move(name("personal/a"), name("new/moved")).throwIfError()
        wipe()

        assertEquals(renamed, device.committed)
        device.reopen()
        assertIs<Outcome.Err<*>>(device.sync())
        assertEquals(BASE, serverFiles)
        restore()
        assertEquals(renamed, device.files)
        device.assertClean()
    }

    @Test
    fun `a rename that stops when the clone is wiped loses nothing`() = runBlocking {
        device.reopen { if (it == ChangeStep.CHANGE_FILE) throw Killed() }
        assertFailsWith<Killed> { device.passwords.move(name("personal/a"), name("new/moved")) }
        wipe()

        device.reopen()

        assertEquals(BASE - "personal/a.gpg" + ("new/moved.gpg" to "a"), device.committed)
        assertEquals("a", path("new/moved.gpg").readText())
    }

    @Test
    fun `a save next to a file that was changed outside leaves that file out`() = runBlocking {
        path("personal/b.gpg").writeText("mine")
        path("personal/extra.gpg").writeText("mine")
        path("work/c.gpg").deleteExisting()
        device.inspect { val _ = add().setAll(true).call() } // also when it is staged

        write("personal/a", "new\n").throwIfError()
        device.passwords.delete(name("personal/deep/d"), version("personal/deep/d")).throwIfError()

        assertEquals(BASE + ("personal/a.gpg" to "new\n") - "personal/deep/d.gpg", device.committed)
        val files = mapOf(
            ".gpg-id" to BASE.getValue(".gpg-id"), "personal/a.gpg" to "new\n", "personal/b.gpg" to "mine",
            "personal/extra.gpg" to "mine",
        )
        assertEquals(files, device.files)
        val outside = listOf("personal/b.gpg", "personal/extra.gpg", "work/c.gpg")
        assertEquals(FilesChangedOutside("${device.target}", outside).err(), device.sync())
    }

    /** As if the app had been killed. Nothing catches it. */
    private class Killed : Error()

    /** Each kind of change, with the files it gives. */
    private val kinds = mapOf(
        "a new entry" to (arrayOf<Pair<String, String?>>("new/folder/e.gpg" to "new") to
            BASE + ("new/folder/e.gpg" to "new")),
        "an edit" to (arrayOf<Pair<String, String?>>("personal/a.gpg" to "new") to BASE + ("personal/a.gpg" to "new")),
        "a deletion" to (arrayOf<Pair<String, String?>>("personal/deep/d.gpg" to null) to BASE - "personal/deep/d.gpg"),
        "a rename" to (arrayOf("personal/deep/d.gpg" to null, "new/folder/d.gpg" to "d") to
            BASE - "personal/deep/d.gpg" + ("new/folder/d.gpg" to "d")),
    )

    private fun reset() {
        device.inspect {
            val _ = reset().setMode(ResetCommand.ResetType.HARD)
                .setRef("refs/remotes/origin/main").call()
        }
        path("new").toFile().deleteRecursively()
        device.reopen()
        assertEquals(BASE, device.files)
    }

    /** Calls [stop] at the step with number [at], counting from 0, and has the steps that began before in [begun]. */
    private class StopAt(private val at: Int, private val stop: () -> Nothing) : (ChangeStep) -> Unit {
        val begun = mutableListOf<ChangeStep>()
        var stopped: ChangeStep? = null

        override fun invoke(step: ChangeStep) {
            if (stopped != null) return
            if (begun.size == at) {
                stopped = step
                stop()
            }
            begun += step
        }
    }

    /** Checks that the files are those of the last commit, and that this is all of a change or nothing. */
    private fun assertAllOrNothing(what: String, new: Map<String, String>, stopped: StopAt) {
        device.assertClean()
        assertEquals(device.committed, device.files, what)
        assertEquals(if (ChangeStep.RECORD in stopped.begun) new else BASE, device.files, what)
        assertFalse(path("new").exists() && device.files.keys.none { it.startsWith("new/") }, what)
        assertEquals("personal/deep/d.gpg" in device.files, path("personal/deep").exists(), what)
        assertNothingBegun()
    }

    @Test
    fun `stopping anywhere in a save leaves all of it or nothing`() = runBlocking {
        for ([kind, change] in kinds) {
            val [changes, new] = change
            val stoppedAt = mutableListOf<ChangeStep>()
            for (at in 0..20) {
                reset()
                val stopping = StopAt(at) { throw Killed() }
                device.reopen(stopping)
                val killed = runCatching { change(*changes) }.exceptionOrNull()
                val step = stopping.stopped
                if (step == null) {
                    assertNull(killed)
                    assertAllOrNothing(kind, new, stopping)
                    break
                }
                assertIs<Killed>(killed)
                stoppedAt += step
                device.reopen()
                assertAllOrNothing("$kind stopped before $at, $step", new, stopping)
            }
            assertEquals(ChangeStep.entries, stoppedAt.distinct(), kind)
            assertEquals(changes.size, stoppedAt.count { it == ChangeStep.CHANGE_FILE }, kind)
        }
    }

    @Test
    fun `finishing a save can be stopped anywhere too`() = runBlocking {
        val [changes, new] = kinds.getValue("a rename")
        for (at in 0..20) {
            reset()
            val first = StopAt(2) { throw Killed() }
            device.reopen(first)
            assertFailsWith<Killed> { change(*changes) }
            assertEquals(ChangeStep.CHANGE_FILE, first.stopped)

            device.store.close()
            val again = StopAt(at) { throw Killed() }
            val opened = runCatching { device.tryOpen(again).throwIfError().close() }
            if (opened.isFailure) assertIs<Killed>(opened.exceptionOrNull())
            device.reopen()

            assertAllOrNothing("stopped before $at", new, first)
            if (again.stopped == null) break
        }
    }

    @Test
    fun `a step that fails is NotChanged up to when it is recorded, and GitIoFailure after that`() = runBlocking {
        for ([kind, change] in kinds) {
            val [changes, new] = change
            for (at in 0..20) {
                reset()
                val stopping = StopAt(at) { throw IOException("the disk is full") }
                device.reopen(stopping)

                val result = change(*changes)

                val step = stopping.stopped ?: break
                val what = "$kind failed at $step"
                val error = assertIs<Outcome.Err<*>>(result, what).error
                val isRecorded = step > ChangeStep.RECORD
                if (isRecorded) assertIs<GitIoFailure>(error, what) else assertIs<NotChanged>(error, what)
                // The next block finishes it, before it looks at the files.
                assertEquals(if (isRecorded) new else BASE, device.store.exclusive { device.files }, what)
                assertAllOrNothing(what, new, stopping)
            }
        }
    }

    @Test
    fun `a second save after one that couldn't finish is refused until that is finished`() = runBlocking {
        val lock = path(".git/refs/heads/main.lock").createFile()
        val base = device.head

        assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(write("personal/a", "first\n")).error)
        repeat(2) {
            assertIs<StoreIoFailure>(assertIs<Outcome.Err<*>>(write("personal/b", "second\n")).error)
        }
        assertEquals(base, device.head)
        assertEquals("b", path("personal/b.gpg").readText())
        lock.deleteExisting()

        write("personal/b", "second\n").throwIfError()

        val expected = listOf("b", "a").map { "Edit password for personal/$it using passkmp." }
        assertEquals(expected, device.messages.take(2))
        assertEquals(BASE + mapOf("personal/a.gpg" to "first\n", "personal/b.gpg" to "second\n"), device.files)
        device.assertClean()
        assertEquals(Synced(0, 2).ok(), device.sync())
    }

    @Test
    fun `a second change in the same block is refused too`() = runBlocking {
        val lock = path(".git/refs/heads/main.lock").createFile()
        val [first, second] = device.store.exclusive {
            val first = change("1", fileChanges("personal/a.gpg" to "1"))
            lock.deleteExisting()
            first to change("2", fileChanges("personal/a.gpg" to "2"))
        }
        assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(first).error)
        assertIs<NotChanged>(assertIs<Outcome.Err<*>>(second).error)
        assertEquals("1", device.store.exclusive { device.committed["personal/a.gpg"] })
    }

    @Test
    fun `an interrupted sync that can't be finished refuses a save`() = runBlocking {
        val theirs = BASE + ("personal/a.gpg" to "theirs")
        val tip = server.repository.commitFiles("main", *theirs.map { file(it.key, it.value) }.toTypedArray())
        val lock = path(".git/refs/heads/main.lock")
        server.beforeCommand = { lock.writeText("") }
        assertIs<Outcome.Err<*>>(device.sync())
        server.beforeCommand = {}

        assertIs<StoreIoFailure>(assertIs<Outcome.Err<*>>(write("personal/a", "mine\n")).error)
        val inBlock = device.store.exclusive {
            lock.deleteExisting()
            change("Not now", fileChanges("personal/a.gpg" to "mine")) // it could be finished now, but this has looked
        }
        assertIs<NotChanged>(assertIs<Outcome.Err<*>>(inBlock).error)

        assertEquals(Synced(0, 0).ok(), device.sync())
        assertEquals(tip, device.head)
        assertEquals(theirs, device.files)
        assertEquals(theirs, serverFiles)
    }

    @Test
    fun `a gpg-id that was changed or deleted outside refuses a save below it`() = runBlocking {
        device.save("work/.gpg-id", "work@example.invalid\n")
        val outside = mapOf<String, () -> Unit>(
            "deleted" to { path("work/.gpg-id").deleteExisting() },
            "changed" to { path("work/.gpg-id").writeText("other@example.invalid\n") },
            "added in between" to { path("work/deep").createDirectories().resolve(".gpg-id").writeText("other\n") },
            "the one of the store" to { path(".gpg-id").writeText("other@example.invalid\n") },
        )
        for ([what, change] in outside) {
            change()
            val detail = assertRefused(what) { write("work/deep/new", "new\n") }
            assertTrue(".gpg-id" in detail, detail)
            if (what != "the one of the store") change("personal/$what.gpg" to "new").throwIfError()
            path("work/deep").toFile().deleteRecursively()
            restore()
        }
        write("work/deep/new", "new\n").throwIfError()
    }

    @Test
    fun `a change in the directory of a submodule is refused`() = runBlocking {
        val submodule = RemoteFile("team", "any".encodeToByteArray(), FileMode.GITLINK)
        server.repository.commitFiles("main", *BASE.map { file(it.key, it.value) }.toTypedArray(), submodule)
        device.syncAll()
        val reason = "entries can't be saved in team, because it belongs to another repository"

        assertEquals(reason, assertRefused("a new entry") { write("team/deep/new", "new\n") })
        assertEquals(reason, assertRefused("a rename") {
            device.passwords.move(name("personal/a"), name("team/new"))
        })
        path("team/mine.gpg").writeText("mine")
        assertEquals(reason, assertRefused("a deletion") {
            device.passwords.delete(name("team/mine"), version("team/mine"))
        })

        write("personal/new", "new\n").throwIfError()
        assertEquals(listOf("personal/new.gpg"), lastChanged())
        assertTrue(path("team/mine.gpg").exists())
    }

    @Test
    fun `what was changed outside is never replaced or deleted`() = runBlocking {
        path("personal/b.gpg").writeText("mine")
        path("extra.gpg").writeText("mine")
        path("folder.gpg").createDirectory().resolve("notes").writeText("mine")
        path("empty.gpg").createDirectory()
        path("blocked").writeText("mine")
        val link = Files.createSymbolicLink(path("link"), path("work"))

        val refused = listOf(
            "personal/b.gpg" to "new", "personal/b.gpg" to null, "extra.gpg" to "new", "extra.gpg" to null,
            "folder.gpg" to "new", "empty.gpg" to "new", "blocked/new.gpg" to "new", "link/c.gpg" to "new",
        )
        for (change in refused) {
            val _ = assertRefused("$change") { change("personal/a.gpg" to "new", change) }
        }
        assertTrue(Files.isSymbolicLink(link))
    }

    @Test
    fun `a name that this system or git can't have is refused`() = runBlocking {
        device.inspect {
            repository.config.setBoolean("core", null, "protectNTFS", true)
            repository.config.save()
        }
        device.reopen()
        val names = listOf(
            "a:b.gpg", ".git/config", "../outside.gpg", "personal/a.gpg/inside.gpg", "personal",
            "x".repeat(300) + ".gpg", "new/${"x".repeat(300)}/a.gpg", "new/${"x".repeat(240)}.gpg",
        )
        for (path in names) {
            val _ = assertRefused(path) { change(path to "new") }
        }
        assertFalse(path("new").exists())
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "Windows can't have such a name")
    fun `a name that the store already has, and this system can't, is in no one's way`() = runBlocking {
        change("a:b.gpg" to "old").throwIfError()
        device.inspect {
            repository.config.setBoolean("core", null, "protectNTFS", true)
            repository.config.save()
        }
        device.reopen()

        write("personal/a", "new\n").throwIfError()
        change("a:b.gpg" to null).throwIfError()
    }

    @Test
    fun `a folder that can't be written to refuses a change in it`() = runBlocking {
        assumeTrue("posix" in directory.fileSystem.supportedFileAttributeViews())
        val folder = path("personal")
        folder.setPosixFilePermissions(PosixFilePermissions.fromString("r-x------"))
        try {
            assumeFalse(Files.isWritable(folder))
            for (change in listOf("personal/a.gpg" to "new", "personal/a.gpg" to null, "personal/new/e.gpg" to "new")) {
                val _ = assertRefused("$change") { change(change) }
            }
            write("work/c", "new\n").throwIfError()
        } finally {
            folder.setPosixFilePermissions(PosixFilePermissions.fromString("rwx------"))
        }
    }

    /** Runs [block] while [path] has only these POSIX [permissions]. Skips the test where they don't keep us out. */
    private suspend fun withPermissions(path: Path, permissions: String, block: suspend () -> Unit) {
        assumeTrue("posix" in directory.fileSystem.supportedFileAttributeViews())
        val original = path.getPosixFilePermissions()
        path.setPosixFilePermissions(PosixFilePermissions.fromString(permissions))
        try {
            assumeFalse(Files.isWritable(path))
            block()
        } finally {
            path.setPosixFilePermissions(original)
        }
    }

    @Test
    fun `a folder that is empty but can't be deleted stops nothing`() = runBlocking {
        withPermissions(path("personal"), "r-x------") {
            device.passwords.delete(name("personal/deep/d"), version("personal/deep/d")).throwIfError()
            assertTrue(path("personal/deep").exists())
            assertNothingBegun()

            write("personal/deep/d", "again\n").throwIfError()
            device.passwords.move(name("personal/deep/d"), name("work/d")).throwIfError()
            write("work/c", "new\n").throwIfError()
            assertEquals(Synced(0, 4).ok(), device.sync())
            device.reopen()
        }
        assertEquals(serverFiles, device.files)
    }

    @Test
    fun `a sync isn't stopped by it either, when it is finished later`() = runBlocking {
        val theirs = BASE - "personal/deep/d.gpg" + ("work/c.gpg" to "theirs")
        val tip = server.repository.commitFiles("main", *theirs.map { file(it.key, it.value) }.toTypedArray())
        val lock = path(".git/refs/heads/main.lock")
        server.beforeCommand = { lock.writeText("") }
        withPermissions(path("personal"), "r-x------") {
            assertIs<Outcome.Err<*>>(device.sync())
            device.reopen()
            assertEquals(tip, device.head)
        }
        assertEquals(theirs, device.files)
    }

    @Test
    fun `a file that can't be written to refuses a change to it`() = runBlocking {
        withPermissions(path("personal/a.gpg"), "r--------") {
            for (content in listOf("new", null)) {
                val detail = assertRefused("$content") { change("personal/a.gpg" to content) }
                assertEquals("the app can't write to personal/a.gpg", detail)
            }
        }
    }

    @Test
    fun `a repository in which the branch can't be moved refuses a change`() = runBlocking {
        for ([path, permissions] in listOf(
            ".git/refs/heads" to "r-x------", ".git/logs/HEAD" to "r--------",
            ".git/logs/refs/heads/main" to "r--------",
        )) {
            withPermissions(path(path), permissions) {
                val _ = assertRefused(path) { change("personal/a.gpg" to "new") }
            }
        }
        change("personal/a.gpg" to "new").throwIfError()
    }

    @Test
    fun `an entry with a name too long to be edited can be deleted`() = runBlocking {
        val long = "work/${"x".repeat(240)}.gpg"
        val files = BASE + (long to "theirs")
        server.repository.commitFiles("main", *files.map { file(it.key, it.value) }.toTypedArray())
        device.syncAll()

        val _ = assertRefused("an edit") { change(long to "new") }
        change(long to null).throwIfError()

        assertEquals(BASE, device.files)
    }

    @Test
    fun `a name from the remote that is too long is refused before anything is changed`() = runBlocking {
        val long = "work/${"x".repeat(300)}.gpg"
        val files = BASE + (long to "theirs")
        server.repository.commitFiles("main", *files.map { file(it.key, it.value) }.toTypedArray())

        assertEquals(UnrepresentableNames(listOf(long)).err(), device.sync())

        assertNothingBegun()
        write("personal/a", "new\n").throwIfError()
        device.reopen()
    }

    @Test
    fun `the files that the app writes are private`() = runBlocking {
        assumeTrue("posix" in directory.fileSystem.supportedFileAttributeViews())
        val ordinary = directory.resolve("ordinary").createFile().getPosixFilePermissions()
        fun mode(path: String) = PosixFilePermissions.toString(path(path).getPosixFilePermissions())

        write("new/folder/e", "new\n").throwIfError()
        write("personal/a", "new\n").throwIfError()
        device.passwords.move(name("personal/b"), name("moved/b")).throwIfError()

        for (file in listOf("new/folder/e.gpg", "personal/a.gpg", "moved/b.gpg")) assertEquals("rw-------", mode(file))
        for (folder in listOf("new", "new/folder", "moved")) assertEquals("rwx------", mode(folder))
        // Those from a clone or a sync are as git makes them, in a directory that only its owner can open.
        assertEquals(ordinary, path("work/c.gpg").getPosixFilePermissions())
        assertEquals("rwx------", mode(""))
    }

    @Test
    fun `a change to what is there already makes no commit`() = runBlocking {
        val head = device.head

        assertEquals(Unit.ok(), change("personal/a.gpg" to "a"))
        assertEquals(Unit.ok(), change("missing.gpg" to null))
        assertEquals(Unit.ok(), change())

        assertEquals(head, device.head)
        assertEquals(BASE, device.files)
        device.assertClean()
        assertNothingBegun()
    }

    /** Stops [changes] when they are recorded, but no file has changed. */
    private suspend fun recordOnly(vararg changes: Pair<String, String?>) {
        device.reopen { if (it == ChangeStep.CHANGE_FILE) throw Killed() }
        assertFailsWith<Killed> { change(*changes) }
    }

    @Test
    fun `what was changed before a save was finished is kept`() = runBlocking {
        recordOnly("personal/a.gpg" to "new", "personal/b.gpg" to null, "work/c.gpg" to "new", "e.gpg" to "new")
        path("personal/a.gpg").writeText("mine")
        path("personal/b.gpg").writeText("mine")
        path("work/c.gpg").deleteExisting()
        path("e.gpg").writeText("mine")

        device.reopen()

        val saved = BASE - "personal/b.gpg" + mapOf("personal/a.gpg" to "new", "work/c.gpg" to "new", "e.gpg" to "new")
        assertEquals(saved, device.committed)
        val mine = listOf("personal/a.gpg", "personal/b.gpg", "e.gpg").associateWith { "mine" }
        assertEquals(saved + mine, device.files, "one that is missing is written, as nothing is lost by that")
        assertNothingBegun()
    }

    @Test
    fun `a commit that was made with git before a save was finished isn't dropped`() = runBlocking {
        recordOnly("personal/a.gpg" to "new")
        path("work/c.gpg").writeText("mine")
        device.inspect {
            val _ = add().addFilepattern("work/c.gpg").call()
            val _ = commit().setMessage("Mine").setAuthor("test", "test@example.invalid")
                .setCommitter("test", "test@example.invalid").call()
        }
        val [mine, files] = device.head to device.files

        device.store.close()
        val unfinished = device.tryOpen().throwIfError().use { checkNotNull(it.unfinished) }

        assertTrue(unfinished.isChange)
        assertEquals(mine, device.head)
        assertEquals(files, device.files)
        // GitCliCompatibilityTest runs the commands that this tells of.
        val merge = "git merge --no-ff --no-edit -X no-renames refs/passkmp/changing"
        assertTrue(merge in unfinished.why.detail, unfinished.why.detail)
        device.inspect {
            val merged = merge().include(repository.exactRef("refs/passkmp/changing")).call()
            assertEquals(MergeResult.MergeStatus.MERGED, merged.mergeStatus)
        }
        device.reopen()
        assertEquals(BASE + mapOf("personal/a.gpg" to "new", "work/c.gpg" to "mine"), device.committed)
        assertEquals(device.committed, device.files)
        assertNothingBegun()
    }

    @Test
    fun `a save that can't be finished when opening is finished later, without opening again`() = runBlocking {
        recordOnly("personal/a.gpg" to "new", "personal/b.gpg" to null, "moved.gpg" to "b")
        withPermissions(path("personal"), "r-x------") {
            device.store.close()
            device.tryOpen().throwIfError().use { store ->
                assertTrue(checkNotNull(store.unfinished).isChange)
                val waiting = setOf("moved.gpg", "personal/a.gpg", "personal/b.gpg")
                assertEquals(waiting.ok(), store.waitingFiles())
                val refused = store.exclusive { change("Change", fileChanges("work/c.gpg" to "new")) }
                assertIs<NotChanged>(assertIs<Outcome.Err<*>>(refused).error)

                path("personal").setPosixFilePermissions(PosixFilePermissions.fromString("rwx------"))
                assertEquals(Unit.ok(), store.finishInterrupted())

                assertEquals(emptySet<String>().ok(), store.waitingFiles())
                store.exclusive { change("Change", fileChanges("work/c.gpg" to "new")) }.throwIfError()
            }
        }
        val expected = BASE - "personal/b.gpg" +
            mapOf("personal/a.gpg" to "new", "moved.gpg" to "b", "work/c.gpg" to "new")
        assertEquals(expected, device.files)
        assertEquals(expected, device.committed)
        assertNothingBegun()
    }

    @Test
    fun `a sync that was interrupted by an older version is finished before a save`() = runBlocking {
        val theirs = BASE + ("personal/a.gpg" to "theirs")
        val tip = server.repository.commitFiles("main", *theirs.map { file(it.key, it.value) }.toTypedArray())
        val lock = path(".git/refs/heads/main.lock")
        server.beforeCommand = { lock.writeText("") }
        assertIs<Outcome.Err<*>>(device.sync())
        server.beforeCommand = {}
        device.inspect { assertEquals(tip, repository.exactRef("refs/passkmp/integrating")?.objectId) }

        device.reopen() // removes the lock

        assertEquals(tip, device.head)
        write("personal/a", "mine\n").throwIfError()
        assertEquals(listOf("personal/a.gpg"), lastChanged())
        assertNothingBegun()
    }

    @Test
    fun `leftovers of a stopped save are no change`() = runBlocking {
        path("personal/.a.gpg.tmp-00000000-0000-0000-0000-000000000000").writeText("partial")
        write("personal/a", "new\n").throwIfError()
        assertEquals(Synced(0, 1).ok(), device.sync())
        assertEquals(BASE.keys, serverFiles.keys)
    }

    private companion object {
        val testKey = TestKeys.rsa()
        val BASE = mapOf(
            ".gpg-id" to "test@example.invalid\n", "personal/a.gpg" to "a", "personal/b.gpg" to "b",
            "personal/deep/d.gpg" to "d", "work/c.gpg" to "c",
        )
    }
}
