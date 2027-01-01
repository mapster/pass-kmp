package no.rosbach.pass.git

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.RemoteUnreachable
import no.rosbach.pass.core.errors.SyncError
import no.rosbach.pass.core.errors.UnrepresentableNames
import no.rosbach.pass.core.map
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.ConflictSide
import no.rosbach.pass.core.sync.ConflictSide.LOCAL
import no.rosbach.pass.core.sync.ConflictSide.REMOTE
import no.rosbach.pass.core.sync.ConflictVersion
import no.rosbach.pass.core.sync.ConflictedFile
import no.rosbach.pass.core.sync.FileChange
import no.rosbach.pass.core.sync.SyncResult
import no.rosbach.pass.core.sync.SyncResult.Synced
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.PassCrypto
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.gitsim.GitTestServer
import no.rosbach.pass.gitsim.commitFiles
import no.rosbach.pass.gitsim.file
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.revwalk.RevCommit
import org.eclipse.jgit.treewalk.TreeWalk
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.condition.DisabledOnOs
import org.junit.jupiter.api.condition.OS
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import kotlin.io.path.createFile
import kotlin.io.path.deleteExisting
import kotlin.io.path.writeBytes
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** [mine] is the device where conflicts are resolved. [theirs] is how the changes of others come to the server. */
class ConflictResolutionTest {
    @TempDir
    lateinit var directory: Path

    private lateinit var server: GitTestServer
    private lateinit var mine: TestDevice
    private lateinit var theirs: TestDevice

    @BeforeEach
    fun startServer(): Unit = runBlocking {
        server = GitTestServer(directory.resolve("remote.git"), sshPublicKey(testKey))
        val base = listOf(ID, A, B, C).map { file(it, "base") }
        server.repository.commitFiles("main", *base.toTypedArray())
        mine = TestDevice(directory, "mine", server, testKey)
        theirs = TestDevice(directory, "theirs", server, testKey)
    }

    @AfterEach
    fun close() {
        if (::mine.isInitialized) mine.store.close()
        if (::theirs.isInitialized) theirs.store.close()
        server.close()
    }

    private val serverTip: ObjectId get() = server.repository.resolve("refs/heads/main")
    private val serverFiles: Map<String, String>
        get() = server.repository.files().mapValues { it.value.decodeToString() }

    /** Commits [changes] on this device. Null deletes the file, and the directories that leaves empty. */
    private suspend fun TestDevice.change(vararg changes: Pair<String, String?>) = store.exclusive {
        for ([path, content] in changes) {
            if (content != null) {
                write(path, content)
                continue
            }
            val file = target.resolve(path)
            file.deleteExisting()
            generateSequence(file.parent) { it.parent }.takeWhile { it != target }
                .takeWhile { parent -> Files.list(parent).use { it.count() } == 0L }
                .forEach { it.deleteExisting() }
        }
        commitWithGit(target, "Change files") // the app itself doesn't put a file in the place of a directory
    }

    /** Commits [changes] on the server. */
    private suspend fun pushed(vararg changes: Pair<String, String?>) {
        theirs.syncAll()
        theirs.change(*changes)
        theirs.syncAll()
    }

    @IgnorableReturnValue
    private suspend fun conflict(): List<ConflictedFile> = assertConflict(mine.sync())

    @IgnorableReturnValue
    private fun assertConflict(result: Outcome<SyncResult, SyncError>, vararg paths: String): List<ConflictedFile> {
        val files = assertIs<SyncResult.Conflicted>(result.throwIfError()).files
        if (paths.isNotEmpty()) assertEquals(paths.toList(), files.map { it.path })
        return files
    }

    /** Runs [block], and checks that it changes nothing on the device or the server. */
    @IgnorableReturnValue
    private suspend fun <T> unchanged(block: suspend () -> T): T {
        val before = Triple(mine.head, mine.files, serverTip)
        val result = block()
        assertEquals(before, Triple(mine.head, mine.files, serverTip))
        mine.assertClean()
        return result
    }

    private fun assertStore(vararg expected: Pair<String, String>) {
        assertEquals(mapOf(*expected).toSortedMap(), mine.files.toSortedMap())
        assertEquals(mapOf(*expected).toSortedMap(), serverFiles.toSortedMap())
        assertEquals(mine.head, serverTip)
        mine.assertClean()
        assertNull(mine.inspect { repository.exactRef("refs/passkmp/integrating") })
    }

    private fun commit(): RevCommit =
        mine.inspect { log().setMaxCount(1).call().single() }

    /** The content of [path] in [commit], or null if it isn't there. */
    private fun contentIn(commit: ObjectId, path: String): String? = mine.inspect {
        TreeWalk.forPath(repository, path, repository.parseCommit(commit).tree)
            ?.use { repository.open(it.getObjectId(0)).bytes.decodeToString() }
    }

    private fun version(path: String, side: ConflictSide): Outcome<String?, GitIoFailure> =
        mine.store.conflictVersion(mine.seen(path), side).map { it?.bytes?.decodeToString() }

    @IgnorableReturnValue
    private fun assertFailure(result: Outcome<*, *>) = assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(result).error)

    @Test
    fun `keeping local`() = runBlocking<Unit> {
        pushed(A to "remote", B to "b remote")
        mine.change(A to "local", C to "c local")
        val [local, remote] = mine.head to serverTip
        assertConflict(mine.sync(), A)

        assertEquals(Synced(pulled = 1, pushed = 2).ok(), mine.resolve(A to LOCAL))

        assertStore(ID to "base", A to "local", B to "b remote", C to "c local")
        val merge = commit()
        assertEquals("Resolve sync conflict.\n\nKeep local personal/a.", merge.fullMessage)
        assertEquals(listOf(local, remote), merge.parents.map { it.id })
        assertEquals("remote", contentIn(merge.getParent(1), A))
    }

    @Test
    fun `keeping remote`() = runBlocking<Unit> {
        pushed(A to "remote", B to "b remote")
        mine.change(A to "local", C to "c local")
        val [local, remote] = mine.head to serverTip
        assertConflict(mine.sync(), A)

        assertEquals(Synced(pulled = 1, pushed = 2).ok(), mine.resolve(A to REMOTE))

        assertStore(ID to "base", A to "remote", B to "b remote", C to "c local")
        val merge = commit()
        assertEquals("Resolve sync conflict.\n\nKeep remote personal/a.", merge.fullMessage)
        assertEquals(listOf(local, remote), merge.parents.map { it.id })
        assertEquals("local", contentIn(merge.getParent(0), A))
        theirs.syncAll()
        assertEquals(mine.files, theirs.files)
    }

    @Test
    fun `keeping remote is a merge also when nothing else changed here`() = runBlocking<Unit> {
        pushed(A to "remote")
        mine.change(A to "local")
        conflict()

        assertEquals(Synced(pulled = 1, pushed = 2).ok(), mine.resolve(A to REMOTE))

        assertStore(ID to "base", A to "remote", B to "base", C to "base")
        assertEquals("local", contentIn(commit().getParent(0), A))
    }

    @Test
    fun `keeping a deletion`() = runBlocking<Unit> {
        pushed(A to "remote", B to null)
        mine.change(A to null, B to "local")
        assertConflict(mine.sync(), A, B)

        assertEquals(Synced(1, 2).ok(), mine.resolve(A to LOCAL, B to REMOTE))

        assertStore(ID to "base", C to "base")
        assertEquals("remote", contentIn(commit().getParent(1), A))
        assertEquals("local", contentIn(commit().getParent(0), B))
    }

    /** Where [conflict] finds that the entry [A] was renamed to: here, and on the other device. */
    private suspend fun renamed(): Pair<String?, String?> =
        conflict().single().let { it.local.renamedTo to it.remote.renamedTo }

    @Test
    fun `an entry renamed here and changed elsewhere says where it is now`() = runBlocking<Unit> {
        pushed(A to "new password")
        mine.change(A to null, "moved/a.gpg" to "base", "moved/other.gpg" to "other")

        assertEquals("moved/a.gpg" to null, renamed())
        assertEquals(mine.store.conflicts().throwIfError().single().local.renamedTo, "moved/a.gpg")

        // As the app says: the other side keeps both.
        assertEquals(Synced(1, 2).ok(), mine.resolve(A to REMOTE))
        assertEquals(listOf("new password", "base"), listOf(A, "moved/a.gpg").map { mine.files[it] })
    }

    @Test
    fun `an entry changed here and renamed elsewhere says where it is now`() = runBlocking<Unit> {
        pushed(A to null, "moved/a.gpg" to "base")
        mine.change(A to "new password")

        assertEquals(null to "moved/a.gpg", renamed())

        // As the app says: the renamed one has the old password, and the newer one is only in the history.
        assertEquals(Synced(1, 2).ok(), mine.resolve(A to REMOTE))
        assertEquals(listOf(null, "base"), listOf(A, "moved/a.gpg").map { mine.files[it] })
        assertEquals("new password", contentIn(commit().getParent(0), A))
    }

    @Test
    fun `only an entry that has exactly the old content under a new name was renamed`() = runBlocking<Unit> {
        pushed(A to "new password", ID to "new id")
        // B has the same content, but was there before. The new one was changed after the renaming.
        mine.change(A to null, "moved/a.gpg" to "edited", "base.txt" to "base", ID to null, "moved/.gpg-id" to "base")

        val files = conflict()

        assertEquals(listOf(ID, A), files.map { it.path })
        assertEquals(emptyList(), files.flatMap { listOfNotNull(it.local.renamedTo, it.remote.renamedTo) })
    }

    @Test
    fun `keeping an edit over a deletion`() = runBlocking<Unit> {
        pushed(A to "remote", B to null)
        mine.change(A to null, B to "local")
        conflict()

        assertEquals(Synced(1, 2).ok(), mine.resolve(A to REMOTE, B to LOCAL))

        assertStore(ID to "base", A to "remote", B to "local", C to "base")
    }

    @Test
    fun `several files with different choices`() = runBlocking<Unit> {
        pushed(ID to "remote", A to "remote", B to "remote", C to "remote")
        mine.change(ID to "local", A to "local", B to "local", C to "local")
        assertConflict(mine.sync(), ID, A, B, C)

        assertEquals(Synced(1, 2).ok(), mine.resolve(C to LOCAL, B to REMOTE, ID to REMOTE, A to LOCAL))

        assertStore(ID to "remote", A to "local", B to "remote", C to "local")
        val expected = "Resolve sync conflict.\n\n" +
            "Keep remote .gpg-id.\nKeep local personal/a.\nKeep remote personal/b.\nKeep local work/c."
        assertEquals(expected, commit().fullMessage)
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "Windows can't have such a name")
    fun `names in the message are printable and on one line`() = runBlocking<Unit> {
        val path = "bad\nKeep local \u001B[31mx\u202E.gpg"
        pushed(path to "remote")
        mine.change(path to "local")
        conflict()

        assertEquals(Synced(1, 2).ok(), mine.resolve(path to REMOTE))

        assertEquals("Resolve sync conflict.\n\nKeep remote bad Keep local [31mx .gpg.", commit().fullMessage)
        assertEquals("remote", mine.files[path])
    }

    @Test
    fun `a choice missing, or new conflicts since`() = runBlocking<Unit> {
        pushed(A to "remote", B to "remote")
        mine.change(A to "local", B to "local")
        conflict()

        unchanged { assertConflict(mine.resolve(A to LOCAL), A, B) }
        unchanged { assertConflict(mine.resolve(), A, B) }

        mine.change(C to "local")
        pushed(C to "remote")
        unchanged { assertConflict(mine.resolve(A to LOCAL, B to REMOTE), A, B, C) }

        // That was a new result to choose from.
        assertEquals(Synced(2, 3).ok(), mine.resolve(A to LOCAL, B to REMOTE, C to REMOTE))
        assertStore(ID to "base", A to "local", B to "remote", C to "remote")
    }

    @Test
    fun `a choice for a file that is in conflict no more is ignored`() = runBlocking<Unit> {
        pushed(A to "remote", B to "remote")
        mine.change(A to "local", B to "local")
        conflict()
        pushed(A to "local")

        assertEquals(Synced(2, 2).ok(), mine.resolve(A to REMOTE, B to LOCAL))

        assertStore(ID to "base", A to "local", B to "local", C to "base")
        assertEquals("Resolve sync conflict.\n\nKeep local personal/b.", commit().fullMessage)
    }

    @Test
    fun `without a conflict it is an ordinary sync`() = runBlocking<Unit> {
        pushed(A to "remote")
        mine.change(B to "local")

        assertEquals(Synced(1, 1).ok(), mine.resolve(A to LOCAL))

        assertStore(ID to "base", A to "remote", B to "local", C to "base")
        assertEquals("Change files" to 1, commit().fullMessage to commit().parentCount)
    }

    @Test
    fun `a choice is not for what the remote changed since`() = runBlocking<Unit> {
        pushed(A to "remote")
        mine.change(A to "local")
        conflict()

        for ([content, side] in listOf("remote 2" to REMOTE, "remote 3" to LOCAL, null to REMOTE)) {
            pushed(A to content)
            unchanged { assertConflict(mine.resolve(A to side), A) }
            assertEquals(content.ok(), version(A, REMOTE))
        }

        assertIs<Synced>(mine.resolve(A to REMOTE).throwIfError())
        assertStore(ID to "base", B to "base", C to "base")
    }

    @Test
    fun `a choice is not for what was changed here since`() = runBlocking<Unit> {
        pushed(A to "remote")
        mine.change(A to "local")
        conflict()

        for ([content, side] in listOf("local 2" to LOCAL, "local 3" to REMOTE, null to LOCAL)) {
            mine.change(A to content)
            unchanged { assertConflict(mine.resolve(A to side), A) }
            assertEquals(content.ok(), version(A, LOCAL))
        }

        assertIs<Synced>(mine.resolve(A to LOCAL).throwIfError())
        assertStore(ID to "base", B to "base", C to "base")
    }

    @Test
    fun `a choice is not for what another sync found while it waited`() = runBlocking<Unit> {
        pushed(A to "remote")
        mine.change(A to "local")
        conflict()
        pushed(A to "remote 2")
        val asked = CompletableDeferred<Unit>()
        val pin = CompletableDeferred<Unit>()
        mine.requestPin = {
            asked.complete(Unit)
            pin.await()
            rightPin()
        }

        val sync = async(Dispatchers.Default) { mine.sync() }
        withTimeout(5.seconds) { asked.await() }
        // Undispatched up to where it waits for the sync.
        val resolve = async(Dispatchers.Unconfined) { mine.resolve(A to REMOTE) }
        pin.complete(Unit)

        unchanged {
            assertConflict(sync.await(), A)
            assertConflict(resolve.await(), A)
        }
    }

    @Test
    fun `a choice for a conflict that was never seen is not used`() = runBlocking<Unit> {
        pushed(A to "remote")
        mine.change(A to "local")

        unchanged { assertConflict(mine.resolve(A to REMOTE), A) }

        assertEquals(Synced(1, 2).ok(), mine.resolve(A to REMOTE))
    }

    @Test
    fun `a choice counts whenever the versions were changed`() = runBlocking<Unit> {
        pushed(A to "remote")
        mine.change(A to "local")
        val file = conflict().single()
        val [local, remote] = listOf(file.local, file.remote).map { it.copy(changedAt = Instant.fromEpochSeconds(0)) }
        val same = file.copy(local = local, remote = remote)

        assertEquals(Synced(1, 2).ok(), mine.store.resolve(mapOf(same to REMOTE)))
    }

    @Test
    fun `contradicting choices for the same versions are not used`() = runBlocking<Unit> {
        pushed(A to "remote")
        mine.change(A to "local")
        val file = conflict().single()
        val same = file.copy(local = file.local.copy(changedAt = Instant.fromEpochSeconds(0)))

        unchanged { assertConflict(mine.store.resolve(mapOf(file to LOCAL, same to REMOTE)), A) }
    }

    @Test
    fun `conflicts are what the last fetch found, without the network`() = runBlocking<Unit> {
        assertEquals(emptyList<ConflictedFile>().ok(), mine.store.conflicts())
        mine.change(A to "local", B to "local", C to "local")
        pushed(A to "remote", B to null)
        assertEquals(emptyList<ConflictedFile>().ok(), mine.store.conflicts(), "not fetched yet")
        val files = conflict()
        assertEquals(listOf(A, B), files.map { it.path })
        server.dropConnections()
        val connections = server.connections

        assertEquals(files.ok(), unchanged { mine.store.conflicts() })
        mine.change(A to "local 2")
        val now = mine.store.conflicts().throwIfError()
        assertEquals(files.map { it.path to it.remote }, now.map { it.path to it.remote })
        assertNotEquals(files.first().local.id, now.first().local.id)
        assertEquals(connections, server.connections)

        conflict()
        assertIs<Synced>(mine.resolve(A to LOCAL, B to REMOTE).throwIfError())
        assertEquals(emptyList<ConflictedFile>().ok(), mine.store.conflicts())
    }

    @Test
    fun `a file here and a directory there`() = runBlocking<Unit> {
        val [one, two] = "name.gpg/deep/one.gpg" to "name.gpg/two.gpg"
        pushed(one to "1", two to "2", B to "remote")
        mine.change("name.gpg" to "file", C to "local")
        assertConflict(mine.sync(), "name.gpg", one, two)

        val contradictions = listOf(
            listOf(LOCAL, REMOTE, REMOTE), listOf(REMOTE, LOCAL, LOCAL), listOf(REMOTE, REMOTE, LOCAL),
        )
        for ([file, first, second] in contradictions) {
            unchanged {
                assertConflict(mine.resolve("name.gpg" to file, one to first, two to second), "name.gpg", one, two)
            }
        }

        assertEquals(Synced(1, 2).ok(), mine.resolve("name.gpg" to REMOTE, one to REMOTE, two to REMOTE))
        assertStore(ID to "base", A to "base", B to "remote", C to "local", one to "1", two to "2")
        assertEquals("file", contentIn(commit().getParent(0), "name.gpg"))
    }

    @Test
    fun `a directory here and a file there`() = runBlocking<Unit> {
        // One was a file before, the other a directory.
        pushed(A to "base 2", "dir/x.gpg" to "x", "dir/y.gpg" to "y")
        mine.syncAll()
        pushed(A to "remote", "dir/x.gpg" to null, "dir/y.gpg" to null, "dir" to "file")
        mine.change(A to null, "$A/in.gpg" to "in", "dir/x.gpg" to "x local")
        val paths = arrayOf("dir", "dir/x.gpg", "dir/y.gpg", A, "$A/in.gpg")
        assertConflict(mine.sync(), *paths)

        assertEquals(
            Synced(1, 2).ok(),
            mine.resolve(
                "dir" to LOCAL, "dir/x.gpg" to LOCAL, "dir/y.gpg" to LOCAL, A to REMOTE, "$A/in.gpg" to REMOTE,
            ),
        )

        assertStore(
            ID to "base", A to "remote", B to "base", C to "base", "dir/x.gpg" to "x local", "dir/y.gpg" to "y",
        )
    }

    @Test
    fun `a choice is not for a directory there that has lost a file since`() = runBlocking<Unit> {
        val [one, two] = "$A/one.gpg" to "$A/two.gpg"
        pushed(A to null, one to "1", two to "2")
        mine.change(A to "local")
        assertConflict(mine.sync(), A, one, two)

        pushed(two to null)
        unchanged { assertConflict(mine.resolve(A to REMOTE, one to REMOTE, two to REMOTE), A, one) }
        pushed(one to null)
        unchanged { assertConflict(mine.resolve(A to REMOTE, one to REMOTE), A) }

        assertIs<Synced>(mine.resolve(A to LOCAL).throwIfError())
        assertStore(ID to "base", A to "local", B to "base", C to "base")
    }

    @Test
    fun `a choice is not for a directory here that has lost a file since`() = runBlocking<Unit> {
        val [one, two] = "$A/one.gpg" to "$A/two.gpg"
        pushed(A to "remote")
        mine.change(A to null, one to "1", two to "2")
        assertConflict(mine.sync(), A, one, two)

        mine.change(two to null)
        unchanged { assertConflict(mine.resolve(A to LOCAL, one to LOCAL, two to LOCAL), A, one) }
        mine.change(one to null)
        unchanged { assertConflict(mine.resolve(A to LOCAL, one to LOCAL), A) }

        assertIs<Synced>(mine.resolve(A to REMOTE).throwIfError())
        assertStore(ID to "base", A to "remote", B to "base", C to "base")
    }

    @Test
    fun `a choice is not for a file there that has gone since, when its directory here is left`() = runBlocking<Unit> {
        pushed("dir/x.gpg" to "x")
        mine.syncAll()
        pushed("dir/x.gpg" to null, "dir" to "file")
        mine.change("dir/x.gpg" to "x local")
        assertConflict(mine.sync(), "dir", "dir/x.gpg")

        // The remote has no version of x, as before, but the file that was chosen instead is gone.
        pushed("dir" to null)
        unchanged { assertConflict(mine.resolve("dir" to REMOTE, "dir/x.gpg" to REMOTE), "dir/x.gpg") }

        assertIs<Synced>(mine.resolve("dir/x.gpg" to LOCAL).throwIfError())
        assertStore(ID to "base", A to "base", B to "base", C to "base", "dir/x.gpg" to "x local")
    }

    @Test
    fun `a choice is not for a file here that has gone since, when its directory there is left`() = runBlocking<Unit> {
        pushed("dir/x.gpg" to "x")
        mine.syncAll()
        pushed("dir/x.gpg" to "x remote")
        mine.change("dir/x.gpg" to null, "dir" to "file")
        assertConflict(mine.sync(), "dir", "dir/x.gpg")

        mine.change("dir" to null)
        unchanged { assertConflict(mine.resolve("dir" to LOCAL, "dir/x.gpg" to LOCAL), "dir/x.gpg") }

        assertIs<Synced>(mine.resolve("dir/x.gpg" to REMOTE).throwIfError())
        assertStore(ID to "base", A to "base", B to "base", C to "base", "dir/x.gpg" to "x remote")
    }

    @Test
    @DisabledOnOs(OS.WINDOWS, disabledReason = "Windows can't have such a name")
    fun `a resolved tree with names this system can't have is refused`() = runBlocking<Unit> {
        pushed(A to "remote")
        mine.change(A to "local", "personal/com1.gpg" to "device")
        conflict()
        // Stricter than when it was written, as if this were Windows. JGit reads the settings again when they change.
        mine.inspect {
            repository.config.setBoolean("core", null, "protectNTFS", true)
            repository.config.save()
        }

        val result = unchanged { mine.resolve(A to LOCAL) }

        assertEquals(UnrepresentableNames(listOf("personal/com1.gpg")).err(), result)
    }

    @Test
    fun `resolved while offline is pushed by the next sync`() = runBlocking<Unit> {
        for ([side, kept] in listOf(LOCAL to "local", REMOTE to "remote")) {
            pushed(A to "remote", B to "before $side")
            mine.change(A to "local")
            conflict()
            // The connection is lost before the push.
            server.beforeCommand = { if (it.startsWith("git-receive-pack")) server.dropConnections() }
            assertIs<Outcome.Err<*>>(mine.resolve(A to side))
            assertEquals(kept, mine.files[A])
            assertEquals(2, mine.unpushed)
            mine.assertClean()
            val merge = mine.head
            server.beforeCommand = {}

            if (side == LOCAL) {
                assertEquals(Synced(0, 2).ok(), mine.sync())
                assertEquals(merge, serverTip)
            } else {
                // The remote has moved on, without new conflicts.
                pushed(B to "after")
                assertEquals(Synced(1, 3).ok(), mine.sync())
                assertEquals(listOf(merge, theirs.head), commit().parents.map { it.id })
                assertEquals("after", mine.files[B])
            }
            assertEquals(kept, mine.files[A])
            assertEquals(mine.files, serverFiles)
            assertEquals(mine.head, serverTip)

            // For the next round, so that both sides differ from the base.
            pushed(A to "base again")
            mine.syncAll()
        }
    }

    @Test
    fun `without a connection nothing is resolved, and the choice can be made again`() = runBlocking<Unit> {
        pushed(A to "remote")
        mine.change(A to "local")
        conflict()
        server.beforeCommand = { server.dropConnections() }

        assertEquals(RemoteUnreachable("127.0.0.1").err(), unchanged { mine.resolve(A to REMOTE) })
        assertEquals("remote".ok(), version(A, REMOTE))

        server.beforeCommand = {}
        assertEquals(Synced(1, 2).ok(), mine.resolve(A to REMOTE))
    }

    @Test
    fun `an interrupted resolution is finished by the next sync`() = runBlocking<Unit> {
        pushed(A to "remote", B to "remote")
        mine.change(A to "local", B to "local")
        conflict()
        val lock = mine.target.resolve(".git/refs/heads/main.lock")
        mine.requestPin = {
            lock.createFile()
            rightPin()
        }
        assertFailure(mine.resolve(A to LOCAL, B to REMOTE))
        lock.deleteExisting()
        mine.requestPin = ::rightPin

        assertEquals(Synced(0, 2).ok(), mine.sync())

        assertStore(ID to "base", A to "local", B to "remote", C to "base")
        assertTrue(commit().fullMessage.startsWith("Resolve sync conflict."))
    }

    @Test
    fun `the remote moving on during the push`() = runBlocking<Unit> {
        pushed(A to "remote")
        mine.change(A to "local")
        conflict()
        var moved = false
        server.beforeCommand = {
            if (it.startsWith("git-receive-pack") && !moved) {
                moved = true
                val files = serverFiles + (A to "remote 2")
                server.repository.commitFiles("main", *files.map { file(it.key, it.value) }.toTypedArray())
            }
        }

        // What was chosen is kept here, but what the remote has now was never seen.
        assertConflict(mine.resolve(A to LOCAL), A)

        assertEquals("remote 2", serverFiles[A])
        assertEquals("local", mine.files[A])
        assertEquals("remote 2".ok(), version(A, REMOTE))
        assertIs<Synced>(mine.resolve(A to LOCAL).throwIfError())
        assertStore(ID to "base", A to "local", B to "base", C to "base")
    }

    @Test
    fun `conflictVersion returns both versions, and they decrypt`() = runBlocking<Unit> {
        val keyFile = directory.resolve("key.asc").apply { writeBytes(testKey.publicArmored()) }
        val crypto = PassCrypto(
            PublicKeyring.load(listOf(keyFile)), setOf(testKey.primaryFingerprint), mine.session,
        )
        for ([device, text] in listOf(theirs to "remote\n", mine to "local\n")) {
            val encrypted = Plaintext(text.encodeToByteArray())
                .use { crypto.encrypt(it, listOf(testKey.recipient)) }.throwIfError()
            device.store.exclusive {
                change("Edit", listOf(FileChange(A, encrypted)))
            }.throwIfError()
        }
        theirs.syncAll()
        conflict()

        for ([side, text] in listOf(LOCAL to "local\n", REMOTE to "remote\n")) {
            val version = checkNotNull(mine.store.conflictVersion(mine.seen(A), side).throwIfError())
            crypto.decrypt(version, allowUnprotected = false).throwIfError()
                .use { assertContentEquals(text.encodeToByteArray(), it.bytes) }
        }
    }

    @Test
    fun `conflictVersion is what was in conflict when it was seen`() = runBlocking<Unit> {
        pushed(A to "remote", B to null)
        mine.change(A to "local", B to "local", C to "local")
        conflict()
        val file = mine.seen(A)
        mine.change(A to "local 2")

        repeat(2) {
            assertEquals("local", mine.store.conflictVersion(file, LOCAL).throwIfError()?.bytes?.decodeToString())
            assertEquals("remote", mine.store.conflictVersion(file, REMOTE).throwIfError()?.bytes?.decodeToString())
            assertEquals("local".ok(), version(B, LOCAL))
            assertEquals(null.ok(), version(B, REMOTE))
            conflict()
        }
        assertEquals("local 2".ok(), version(A, LOCAL))
    }

    @Test
    fun `conflictVersion of an id that isn't one of a version is an error`() = runBlocking<Unit> {
        val unknown = "0123456789abcdef0123456789abcdef01234567"
        val commit = mine.head.name
        for (id in listOf("", "x", "../../config", unknown, unknown.dropLast(1), "$unknown ", commit)) {
            val version = ConflictVersion(id, Instant.fromEpochSeconds(0))
            for (side in ConflictSide.entries) {
                assertFailure(mine.store.conflictVersion(ConflictedFile(A, version, version), side))
            }
        }
    }

    @Test
    fun `conflictVersion of a file that is too large is an error`() = runBlocking<Unit> {
        val limit = 16 * 1024 * 1024
        for ([path, size] in listOf(A to limit, B to limit + 1)) {
            theirs.save(path, "\u0000".repeat(size))
        }
        theirs.syncAll()
        mine.change(A to "local", B to "local")
        conflict()

        assertEquals(limit, mine.store.conflictVersion(mine.seen(A), REMOTE).throwIfError()?.bytes?.size)
        assertFailure(mine.store.conflictVersion(mine.seen(B), REMOTE))
        assertEquals("local".ok(), version(B, LOCAL))
    }

    private companion object {
        const val ID = ".gpg-id"
        const val A = "personal/a.gpg"
        const val B = "personal/b.gpg"
        const val C = "work/c.gpg"
        val testKey = TestKeys.rsa()
    }
}
