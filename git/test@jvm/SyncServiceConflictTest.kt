package no.rosbach.pass.git

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.RemoteUnreachable
import no.rosbach.pass.core.errors.SyncError
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.ConflictSide
import no.rosbach.pass.core.sync.ConflictSide.LOCAL
import no.rosbach.pass.core.sync.ConflictSide.REMOTE
import no.rosbach.pass.core.sync.ConflictedFile
import no.rosbach.pass.core.sync.SyncResult
import no.rosbach.pass.core.sync.SyncResult.Synced
import no.rosbach.pass.core.sync.SyncService
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.gitsim.GitTestServer
import no.rosbach.pass.gitsim.commitFiles
import no.rosbach.pass.gitsim.file
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.PersonIdent
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import java.time.Instant
import java.time.ZoneOffset.UTC
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.seconds

/** Settling a conflict through [SyncService], as the UI does, with what its state showed. */
class SyncServiceConflictTest {
    @TempDir
    lateinit var directory: Path

    private lateinit var server: GitTestServer
    private lateinit var mine: TestDevice
    private lateinit var theirs: TestDevice
    private lateinit var service: SyncService

    /** Both sides have changed [ENTRY], and the user can see that. */
    @BeforeEach
    fun startServer(): Unit = runBlocking {
        server = GitTestServer(directory.resolve("remote.git"), sshPublicKey(testKey))
        server.repository.commitFiles("main", file(ENTRY, "base"))
        mine = TestDevice(directory, "mine", server, testKey)
        theirs = TestDevice(directory, "theirs", server, testKey)
        service = SyncService(mine.store)
        pushed("remote 1")
        mine.save(ENTRY, "local")
        assertConflict(service.sync())
    }

    @AfterEach
    fun close() {
        if (::mine.isInitialized) mine.store.close()
        if (::theirs.isInitialized) theirs.store.close()
        server.close()
    }

    private val shown: List<ConflictedFile> get() = service.state.value.conflicts

    private val onServer: String get() = server.repository.blob(ENTRY).decodeToString()

    private suspend fun pushed(content: String) {
        theirs.syncAll()
        theirs.save(ENTRY, content)
        theirs.syncAll()
    }

    private fun List<ConflictedFile>.keep(side: ConflictSide) = associateWith { side }

    private fun assertConflict(result: Outcome<SyncResult, SyncError>) {
        assertEquals(listOf(ENTRY), assertIs<SyncResult.Conflicted>(result.throwIfError()).files.map { it.path })
        assertEquals(listOf(ENTRY), shown.map { it.path })
    }

    @Test
    fun `a choice is not for what a running sync finds`() = runBlocking<Unit> {
        pushed("remote 2")
        val asked = CompletableDeferred<Unit>()
        val pin = CompletableDeferred<Unit>()
        mine.requestPin = {
            asked.complete(Unit)
            pin.await()
            rightPin()
        }
        val sync = async(Dispatchers.Default) { service.sync() }
        withTimeout(10.seconds) { asked.await() }
        val choices = shown.keep(LOCAL)
        // Undispatched up to where it waits for the sync.
        val resolve = async(Dispatchers.Unconfined) { service.resolve(choices) }
        pin.complete(Unit)

        assertConflict(sync.await())
        assertConflict(resolve.await())

        assertEquals("remote 2", onServer)
        assertEquals("local", mine.files[ENTRY])
        assertIs<Synced>(service.resolve(shown.keep(LOCAL)).throwIfError())
        assertEquals("local", onServer)
    }

    @Test
    fun `a choice is not for what a sync found while the user was choosing`() = runBlocking<Unit> {
        for ([i, side] in listOf(LOCAL, REMOTE).withIndex()) {
            val choices = shown.keep(side)
            pushed("remote ${i + 2}")
            assertConflict(service.sync())

            assertConflict(service.resolve(choices))

            assertEquals("remote ${i + 2}", onServer)
            assertEquals("local", mine.files[ENTRY])
        }

        assertIs<Synced>(service.resolve(shown.keep(REMOTE)).throwIfError())
        assertEquals("remote 3", mine.files[ENTRY])
    }

    @Test
    fun `a conflict that is settled is not shown again when the push fails`() = runBlocking<Unit> {
        server.beforeCommand = { if (it.startsWith("git-receive-pack")) server.dropConnections() }

        assertEquals(RemoteUnreachable("127.0.0.1").err(), service.resolve(shown.keep(LOCAL)))

        assertEquals(emptyList(), shown)
        assertEquals(RemoteUnreachable("127.0.0.1"), service.state.value.lastError)
        server.beforeCommand = {}
        assertEquals(Synced(pulled = 0, pushed = 2).ok(), service.sync())
        assertEquals("local", onServer)
    }

    @Test
    fun `a conflict survives a restart, and can be settled then`() = runBlocking<Unit> {
        val before = shown
        mine.reopen()
        service = SyncService(mine.store)

        assertEquals(before, shown)
        assertEquals(Synced(pulled = 1, pushed = 2).ok(), service.resolve(before.keep(REMOTE)))
        assertEquals("remote 1", mine.files[ENTRY])
        assertEquals(emptyList(), shown)
        assertNull(service.state.value.lastError)
    }

    /** A commit with a malformed tree becomes the remote's tip, and the clone has it already. */
    private fun pushMalformed(): ObjectId {
        val parent = server.repository.resolve("refs/heads/main")
        val author = PersonIdent("pass-kmp test", "test@example.invalid", Instant.ofEpochSecond(2_000_000_000), UTC)
        val [commit, _] = listOf(server.repository, mine.inspect { repository }).map { repository ->
            val tree = repository.insertMalformedTree()
            repository.newObjectInserter().use { inserter ->
                insertCommit(inserter, tree, listOf(parent), "Change files", author, author).also { inserter.flush() }
            }
        }
        val _ = server.repository.updateRef("refs/heads/main").apply { setNewObjectId(commit) }.update()
        return commit
    }

    private suspend fun assertSyncFails() {
        val error = assertIs<Outcome.Err<SyncError>>(service.sync()).error
        assertIs<GitIoFailure>(error)
        assertEquals(error, service.state.value.lastError)
        assertFalse(service.state.value.running)
        assertEquals("local", mine.files[ENTRY])
    }

    @Test
    fun `a malformed tree found while fetching is an error`() = runBlocking<Unit> {
        val _ = pushMalformed()

        assertSyncFails()
    }

    @Test
    fun `the app starts with a malformed tree from the remote`() = runBlocking<Unit> {
        val malformed = pushMalformed()
        mine.inspect {
            val _ = repository.updateRef("refs/remotes/origin/main").apply { setNewObjectId(malformed) }.update()
        }
        mine.reopen()

        assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(mine.store.conflicts()).error)
        service = SyncService(mine.store)

        assertEquals(1, service.state.value.unpushed)
        assertSyncFails()
    }

    private companion object {
        const val ENTRY = "personal/example.com.gpg"
        val testKey = TestKeys.rsa()
    }
}
