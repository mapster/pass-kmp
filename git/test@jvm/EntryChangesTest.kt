package no.rosbach.pass.git

import kotlinx.coroutines.runBlocking
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.PassService
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.GitIoFailure
import no.rosbach.pass.core.errors.StoreIoFailure
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.gitsim.GitTestServer
import no.rosbach.pass.gitsim.commitFiles
import no.rosbach.pass.gitsim.file
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Path
import kotlin.io.path.createFile
import kotlin.io.path.deleteExisting
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs

/** What the changes of [PassService] do to a real clone. */
class EntryChangesTest {
    @TempDir
    lateinit var directory: Path

    private lateinit var server: GitTestServer
    private lateinit var device: TestDevice
    private val a = name("personal/a")
    private val b = name("work/b")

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

    private fun name(path: String) = EntryName.parse(path).throwIfError()

    private fun entry() = Entry.parse(Plaintext("new\n".encodeToByteArray()))

    /** Makes [change] while git can't move the branch, and checks that it is there when the clone is opened again. */
    private fun assertFollowsLater(
        expected: Map<String, String>,
        change: suspend PassService.() -> Outcome<Unit, *>,
    ) = runBlocking {
        device.target.resolve(".git/refs/heads/main.lock").createFile()

        assertIs<GitIoFailure>(assertIs<Outcome.Err<*>>(device.passwords.change()).error)

        device.reopen()
        assertEquals(expected, device.files)
        assertEquals(expected, device.committed)
        assertEquals(1, device.unpushed)
        device.assertClean()
    }

    @Test
    fun `a new entry whose file can't follow yet says so, and is there after opening the clone anew`() =
        assertFollowsLater(BASE + ("new/x.gpg" to "new\n")) { create(name("new/x"), entry()) }

    @Test
    fun `an edit whose file can't follow yet says so, and is there after opening the clone anew`() =
        assertFollowsLater(BASE + ("personal/a.gpg" to "new\n")) { edit(a, entry(), versionOf(a).throwIfError()) }

    @Test
    fun `a deletion whose file can't follow yet says so, and is there after opening the clone anew`() =
        assertFollowsLater(BASE - "personal/a.gpg") { delete(a, versionOf(a).throwIfError()) }

    @Test
    fun `a rename whose files can't follow yet says so, and is there after opening the clone anew`() =
        assertFollowsLater(BASE - "personal/a.gpg" + ("new/a.gpg" to "a")) { move(a, name("new/a")) }

    @Test
    fun `an entry that is missing here but is in the last commit can't be created again nor moved onto`() =
        runBlocking {
            device.target.resolve("work/b.gpg").deleteExisting()
            fun state() = Triple(device.files, device.committed, device.head)
            val before = state()
            val refused = StoreIoFailure("save", "a file was changed or deleted outside the app: work/b.gpg").err()

            assertEquals(refused, device.passwords.create(b, entry()))
            assertEquals(refused, device.passwords.move(a, b))

            assertEquals(before, state())
        }

    private companion object {
        val testKey = TestKeys.rsa()
        val BASE = mapOf(".gpg-id" to "test@example.invalid\n", "personal/a.gpg" to "a", "work/b.gpg" to "b")
    }
}
