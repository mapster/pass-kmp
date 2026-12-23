package no.rosbach.pass.git

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.Entry
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.PassService
import no.rosbach.pass.core.PasswordStore
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.EntryCrypto
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.CardUnavailable
import no.rosbach.pass.core.errors.CardUnavailableReason
import no.rosbach.pass.core.errors.RemoteHistoryRewritten
import no.rosbach.pass.core.errors.RemoteRejected
import no.rosbach.pass.core.errors.RemoteUnreachable
import no.rosbach.pass.core.errors.SyncError
import no.rosbach.pass.core.errors.UnrepresentableNames
import no.rosbach.pass.core.map
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.SyncResult
import no.rosbach.pass.core.sync.SyncResult.Synced
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.CardSession
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinProvider
import no.rosbach.pass.crypto.pin.PinRequest
import no.rosbach.pass.git.ssh.CardSshIdentity
import no.rosbach.pass.git.ssh.CardSshSigner
import no.rosbach.pass.git.ssh.KnownHosts
import no.rosbach.pass.git.transport.GitAccess
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.revwalk.RevCommit
import org.eclipse.jgit.transport.PostReceiveHook
import org.eclipse.jgit.transport.PreReceiveHook
import org.eclipse.jgit.transport.ReceiveCommand
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.io.TempDir
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.exists
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isRegularFile
import kotlin.io.path.readText
import kotlin.io.path.relativeTo
import kotlin.io.path.setPosixFilePermissions
import kotlin.io.path.writeText
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Two devices with a clone each, a real SSH server, and simulated cards, so a signature costs a PIN request. */
class GitSyncTest {
    @TempDir
    lateinit var directory: Path

    private lateinit var server: GitTestServer
    private lateinit var first: Device
    private lateinit var second: Device

    @BeforeEach
    fun startServer(): Unit = runBlocking {
        val publicKey = CardSshIdentity.read(CardSession(SimCardConnector(SoftwareOpenPgpCard(testKey)), NoPin))
            .throwIfError().publicKey
        server = GitTestServer(directory.resolve("remote.git"), publicKey)
        server.repository.commitFiles("main", *BASE)
        first = Device("first")
        second = Device("second")
        server.commands.clear()
    }

    @AfterEach
    fun close() {
        if (::first.isInitialized) first.store.close()
        if (::second.isInitialized) second.store.close()
        server.close()
    }

    private object NoPin : PinProvider {
        override suspend fun requestPin(request: PinRequest): Pin? = error("not needed")
    }

    /** A device with a card and a clone of its own. */
    private inner class Device(name: String) {
        val target: Path = directory.resolve(name)
        val connector = SimCardConnector(SoftwareOpenPgpCard(testKey))
        val pinRequests = AtomicInteger()

        @Volatile
        var requestPin: suspend () -> Pin? = ::rightPin
        private val session = CardSession(connector, object : PinProvider {
            override suspend fun requestPin(request: PinRequest): Pin? {
                pinRequests.incrementAndGet()
                return this@Device.requestPin()
            }
        })
        val store: GitStoreRepository = runBlocking {
            val identity = CardSshIdentity.read(session).throwIfError()
            val credentials = object : GitCredentialProvider {
                override fun sshSigners(remote: RemoteUrl) = listOf(CardSshSigner(session, identity))
            }
            val hosts = KnownHosts(directory.resolve("$name-hosts"))
            hosts.trust(server.hostKey("ssh-ed25519")).throwIfError()
            val author = CommitIdentity("pass-kmp test", "test@example.invalid")
            GitStoreRepository.clone(server.remote, target, author, GitAccess(credentials, hosts)).throwIfError()
        }

        init {
            pinRequests.set(0)
        }

        val head: ObjectId get() = inspect { repository.resolve("HEAD") }
        val tracked: ObjectId get() = inspect { repository.resolve("refs/remotes/origin/main") }
        val unpushed: Int get() = store.unpushedCommits().throwIfError()
        val messages: List<String> get() = inspect { log().call().map(RevCommit::getFullMessage) }

        /** What is on disk. */
        val files: Map<String, String>
            get() = Files.walk(target).use { it.toList() }.filter { it.isRegularFile() }
                .associate { it.relativeTo(target).invariantSeparatorsPathString to it.readText() }
                .filterKeys { !it.startsWith(".git/") }

        @IgnorableReturnValue
        fun <T> inspect(block: Git.() -> T): T = Git.open(target.toFile()).use(block)

        /** Changes a file without committing it. */
        fun write(path: String, content: String) =
            target.resolve(path).apply { parent.createDirectories() }.writeText(content)

        suspend fun save(path: String, content: String) = store.exclusive {
            write(path, content)
            commit("Save $path")
        }.throwIfError()

        suspend fun sync(): Outcome<SyncResult, SyncError> = withTimeout(20.seconds) { store.sync() }

        suspend fun syncAll(): Unit = sync().map { }.throwIfError()

        fun assertClean() = inspect {
            val status = status().call()
            assertTrue(status.isClean, "${status.uncommittedChanges} ${status.untracked}")
        }
    }

    private val serverTip: ObjectId get() = server.repository.resolve("refs/heads/main")
    private val serverFiles: Map<String, String>
        get() = server.repository.files().mapValues { it.value.decodeToString() }

    /** Adds [path] on the server, as if another device had pushed it. */
    private fun pushedByOther(path: String) {
        val files = serverFiles + (path to "other")
        server.repository.commitFiles("main", *files.map { file(it.key, it.value) }.toTypedArray())
    }

    private fun setServerTip(id: ObjectId) {
        val _ = server.repository.updateRef("refs/heads/main").apply {
            setNewObjectId(id)
            isForceUpdate = true
        }.update()
        assertEquals(id, serverTip)
    }

    private fun parentOf(id: ObjectId): ObjectId = server.repository.resolve("${id.name}^")

    private fun services() = server.commands.map { it.substringBefore(' ') }

    @Test
    fun `an entry written in one clone arrives in the other`() = runBlocking<Unit> {
        first.save("personal/example.org.gpg", "new")
        first.save("example.com.gpg", "edited")
        assertEquals(2, first.unpushed)

        assertEquals(Synced(pulled = 0, pushed = 2).ok(), first.sync())
        assertEquals(0, first.unpushed)
        assertEquals(first.head, serverTip)
        assertEquals(Synced(pulled = 2, pushed = 0).ok(), second.sync())
        assertEquals(first.files, second.files)
        assertEquals("edited", second.files["example.com.gpg"])
        assertEquals(serverTip, second.head)
        second.assertClean()
    }

    @Test
    fun `commits on both sides are counted and end up on both`() = runBlocking<Unit> {
        first.save("personal/a.gpg", "a")
        first.save("personal/b.gpg", "b")
        first.syncAll()
        second.save("personal/c.gpg", "c")

        assertEquals(Synced(pulled = 2, pushed = 1).ok(), second.sync())
        assertEquals(Synced(pulled = 1, pushed = 0).ok(), first.sync())

        assertEquals(setOf("personal/a.gpg", "personal/b.gpg", "personal/c.gpg"), first.files.keys - baseNames)
        assertEquals(first.files, second.files)
        assertEquals(serverFiles, first.files)
    }

    @Test
    fun `a sync with pull and push needs one signature`() = runBlocking<Unit> {
        pushedByOther("personal/other.gpg")
        first.save("personal/mine.gpg", "mine")
        val connections = server.connections

        assertEquals(Synced(1, 1).ok(), first.sync())

        assertEquals(1, first.pinRequests.get())
        assertEquals(1, server.connections - connections)
        assertEquals(listOf("git-upload-pack", "git-receive-pack"), services())
    }

    @Test
    fun `without changes the server is asked, but nothing is pushed or committed`() = runBlocking<Unit> {
        val head = first.head

        assertEquals(Synced(0, 0).ok(), first.sync())

        assertEquals(listOf("git-upload-pack"), services())
        assertEquals(1, first.pinRequests.get())
        assertEquals(head, first.head)
    }

    @Test
    fun `a clone that was opened again can sync`() = runBlocking<Unit> {
        first.save("personal/mine.gpg", "mine")
        val hosts = KnownHosts(directory.resolve("first-hosts"))
        val credentials = object : GitCredentialProvider {
            override fun sshSigners(remote: RemoteUrl) = runBlocking {
                val session = CardSession(first.connector, object : PinProvider {
                    override suspend fun requestPin(request: PinRequest) = rightPin()
                })
                listOf(CardSshSigner(session, CardSshIdentity.read(session).throwIfError()))
            }
        }
        first.store.close()
        val identity = CommitIdentity("pass-kmp test", "test@example.invalid")

        GitStoreRepository.open(first.target, identity, GitAccess(credentials, hosts)).throwIfError().use { store ->
            assertEquals(Synced(0, 1).ok(), store.sync())
        }
    }

    @Test
    fun `without a card the commit stays local`() = runBlocking<Unit> {
        first.save("personal/mine.gpg", "mine")
        val card = first.connector.card
        first.connector.card = null
        val tip = serverTip

        assertEquals(CardUnavailable(CardUnavailableReason.NO_CARD).err(), first.sync())
        assertEquals(1, first.unpushed)
        assertEquals(tip, serverTip)

        first.connector.card = card
        assertEquals(Synced(0, 1).ok(), first.sync())
        assertEquals("mine", serverFiles["personal/mine.gpg"])
        assertEquals(0, first.unpushed)
    }

    @Test
    fun `offline keeps local commits`() = runBlocking<Unit> {
        first.save("personal/saved.gpg", "saved")
        first.write("personal/leftover.gpg", "leftover")
        server.close()

        assertEquals(RemoteUnreachable("127.0.0.1").err(), first.sync())

        assertEquals(2, first.unpushed, "what wasn't committed is, although the sync failed")
        assertEquals("Save uncommitted changes.", first.messages.first())
        first.assertClean()
    }

    @Test
    fun `a force-pushed remote is RemoteHistoryRewritten`() = runBlocking<Unit> {
        first.save("personal/old.gpg", "old")
        first.syncAll()
        second.syncAll()
        second.save("personal/mine.gpg", "mine")
        val original = serverTip
        val rolledBack = parentOf(original)
        setServerTip(rolledBack)
        pushedByOther("personal/new.gpg")
        val rewritten = serverTip

        for ([what, tip] in listOf("rewritten" to rewritten, "rolled back" to rolledBack)) {
            setServerTip(tip)
            server.commands.clear()
            // One without commits of its own, and one with.
            for (device in listOf(first, second)) {
                val [files, head] = device.files to device.head
                repeat(2) {
                    assertEquals(RemoteHistoryRewritten.err(), device.sync(), what)
                    assertEquals(files, device.files, what)
                    assertEquals(head, device.head, what)
                    assertEquals(original, device.tracked, what)
                }
            }
            assertEquals(tip, serverTip, what)
            assertEquals(List(4) { "git-upload-pack" }, services(), what)
        }

        setServerTip(original)
        assertEquals(Synced(0, 1).ok(), second.sync(), "the remote was restored")
    }

    @Test
    fun `a remote set back between fetch and push is RemoteHistoryRewritten`() = runBlocking<Unit> {
        pushedByOther("personal/other.gpg")
        first.save("personal/mine.gpg", "mine")
        val rolledBack = parentOf(serverTip)
        server.beforeCommand = { if (it.startsWith("git-receive-pack")) setServerTip(rolledBack) }

        // Git would take the push for a fast-forward.
        assertEquals(RemoteHistoryRewritten.err(), first.sync())

        assertEquals(rolledBack, serverTip)
        assertEquals(1, first.unpushed)
    }

    @Test
    fun `an entry saved while the PIN is asked for is not blocked`() = runBlocking<Unit> {
        val service = PassService(PasswordStore(first.target), FakeCrypto, first.store)
        val asked = CompletableDeferred<Unit>()
        val pin = CompletableDeferred<Unit>()
        first.requestPin = {
            asked.complete(Unit)
            pin.await()
            rightPin()
        }
        first.save("personal/before.gpg", "before")
        val sync = async(Dispatchers.Default) { first.sync() }
        withTimeout(5.seconds) {
            asked.await()
            val entry = Entry.parse(Plaintext("secret\n".encodeToByteArray()))
            service.write(EntryName.parse("personal/during").throwIfError(), entry).throwIfError()
        }
        assertFalse(sync.isCompleted)
        assertEquals(2, first.unpushed)
        pin.complete(Unit)

        assertEquals(Synced(0, 2).ok(), sync.await())
        assertEquals("secret\n", serverFiles["personal/during.gpg"])
    }

    @Test
    fun `an entry saved during the push is in the next sync`() = runBlocking<Unit> {
        first.save("personal/before.gpg", "before")
        server.beforeCommand = {
            if (it.startsWith("git-receive-pack")) {
                runBlocking { withTimeout(5.seconds) { first.save("personal/during.gpg", "during") } }
            }
        }

        assertEquals(Synced(0, 1).ok(), first.sync())
        assertEquals(1, first.unpushed)
        assertFalse("personal/during.gpg" in serverFiles)

        server.beforeCommand = {}
        assertEquals(Synced(0, 1).ok(), first.sync())
        assertEquals("during", serverFiles["personal/during.gpg"])
    }

    @Test
    fun `the remote moving between fetch and push is retried`() = runBlocking<Unit> {
        first.save("personal/mine.gpg", "mine")
        val moves = AtomicInteger()
        server.beforeCommand = {
            if (it.startsWith("git-receive-pack") && moves.get() < 2) {
                pushedByOther("personal/other${moves.incrementAndGet()}.gpg")
            }
        }

        assertEquals(Synced(pulled = 2, pushed = 1).ok(), first.sync())

        assertEquals(first.head, serverTip)
        assertEquals(serverFiles, first.files)
        assertEquals(0, first.unpushed)
        assertEquals(1, first.pinRequests.get())
    }

    @Test
    fun `after 3 rounds it is RemoteRejected`() = runBlocking<Unit> {
        first.save("personal/mine.gpg", "mine")
        val moves = AtomicInteger()
        server.beforeCommand = {
            if (it.startsWith("git-receive-pack")) pushedByOther("personal/other${moves.incrementAndGet()}.gpg")
        }

        assertIs<RemoteRejected>(assertIs<Outcome.Err<*>>(first.sync()).error)

        assertEquals(List(3) { listOf("git-upload-pack", "git-receive-pack") }.flatten(), services())
        assertEquals("mine", first.files["personal/mine.gpg"])
        assertEquals(1, first.unpushed)
        first.assertClean()
    }

    @Test
    fun `a push refused by the server is RemoteRejected`() = runBlocking<Unit> {
        first.save("personal/mine.gpg", "mine")
        val tip = serverTip
        server.configureReceive = {
            preReceiveHook = PreReceiveHook { _, commands ->
                for (command in commands) {
                    command.setResult(ReceiveCommand.Result.REJECTED_OTHER_REASON, "main is\u001B[31m protected")
                }
            }
        }

        assertEquals(RemoteRejected("main is [31m protected").err(), first.sync())

        assertEquals(listOf("git-upload-pack", "git-receive-pack"), services())
        assertEquals(tip, serverTip)
        assertEquals(1, first.unpushed)
    }

    @Test
    fun `a missing branch on the remote is RemoteRejected`() = runBlocking<Unit> {
        first.save("personal/mine.gpg", "mine")
        val _ = server.repository.updateRef("refs/heads/main").apply { isForceUpdate = true }.delete()

        assertIs<RemoteRejected>(assertIs<Outcome.Err<*>>(first.sync()).error)

        assertEquals(listOf("git-upload-pack"), services())
    }

    @Test
    fun `a push whose answer is lost is found by the next sync`() = runBlocking<Unit> {
        first.save("personal/mine.gpg", "mine")
        server.configureReceive = { postReceiveHook = PostReceiveHook { _, _ -> server.dropConnections() } }

        assertEquals(RemoteUnreachable("127.0.0.1").err(), first.sync())
        assertEquals(first.head, serverTip)
        assertEquals(1, first.unpushed)

        server.configureReceive = {}
        assertEquals(Synced(0, 0).ok(), first.sync())
        assertEquals(0, first.unpushed)
    }

    @Test
    fun `uncommitted changes are committed, not overwritten`() = runBlocking<Unit> {
        pushedByOther("personal/other.gpg")
        first.write("example.com.gpg", "edited")
        first.requestPin = {
            // As after a save whose commit failed.
            first.write("personal/late.gpg", "late")
            rightPin()
        }

        assertEquals(Synced(pulled = 1, pushed = 2).ok(), first.sync())

        val expected = baseFiles + mapOf(
            "example.com.gpg" to "edited", "personal/late.gpg" to "late", "personal/other.gpg" to "other",
        )
        assertEquals(expected, first.files)
        assertEquals(expected, serverFiles)
        assertEquals(List(2) { "Save uncommitted changes." }, first.messages.take(2))
    }

    @Test
    fun `a conflict pushes nothing`() = runBlocking<Unit> {
        second.save("example.com.gpg", "theirs")
        second.syncAll()
        first.save("personal/mine.gpg", "mine")
        first.write("example.com.gpg", "ours")
        val tip = serverTip
        server.commands.clear()

        repeat(2) {
            val result = assertIs<SyncResult.Conflicted>(first.sync().throwIfError())
            assertEquals(listOf("example.com.gpg"), result.files.map { it.path })
        }

        assertEquals("ours", first.files["example.com.gpg"])
        assertEquals(2, first.unpushed)
        assertEquals(tip, serverTip)
        assertEquals(List(2) { "git-upload-pack" }, services())
    }

    @Test
    fun `remote commits that can't be integrated are an error, and nothing is pushed`() = runBlocking<Unit> {
        server.repository.commitFiles("main", *BASE, file("personal/.git/config", "bad"))
        first.save("personal/mine.gpg", "mine")

        assertEquals(UnrepresentableNames(listOf("personal/.git/config")).err(), first.sync())

        assertEquals(listOf("git-upload-pack"), services())
        assertEquals(1, first.unpushed)
    }

    @Test
    fun `cancelling leaves a usable repository`() = runBlocking<Unit> {
        first.save("personal/mine.gpg", "mine")
        pushedByOther("personal/other.gpg")

        for (service in listOf(null, "git-upload-pack", "git-receive-pack")) {
            val reached = CompletableDeferred<Unit>()
            val done = CountDownLatch(1)
            if (service == null) {
                first.requestPin = {
                    reached.complete(Unit)
                    awaitCancellation()
                }
            }
            server.beforeCommand = {
                if (service != null && it.startsWith(service)) {
                    reached.complete(Unit)
                    done.await()
                }
            }
            val sync = async(Dispatchers.Default) { first.sync() }
            withTimeout(10.seconds) {
                reached.await()
                sync.cancelAndJoin()
            }
            assertTrue(sync.isCancelled, "$service")
            done.countDown()
            first.requestPin = ::rightPin
        }
        server.beforeCommand = {}
        assertEquals(1, first.unpushed)

        // The remote's commit came with the sync that was cancelled when it pushed.
        assertEquals(Synced(pulled = 0, pushed = 1).ok(), first.sync())
        assertEquals(serverFiles, first.files)
        first.assertClean()
    }

    @Test
    fun `concurrent syncs run one after the other`() = runBlocking<Unit> {
        first.save("personal/mine.gpg", "mine")
        val running = AtomicInteger()
        val most = AtomicInteger()
        val asked = CompletableDeferred<Unit>()
        val pin = CompletableDeferred<Unit>()
        first.requestPin = {
            most.accumulateAndGet(running.incrementAndGet(), ::maxOf)
            asked.complete(Unit)
            pin.await()
            running.decrementAndGet()
            rightPin()
        }

        val syncs = List(3) { async(Dispatchers.Default) { first.sync() } }
        withTimeout(5.seconds) { asked.await() }
        pin.complete(Unit)
        val results = syncs.map { it.await() }

        assertEquals(1, most.get())
        assertEquals(3, first.pinRequests.get())
        assertEquals(setOf(Synced(0, 1).ok(), Synced(0, 0).ok()), results.toSet())
        assertEquals(1, results.count { it == Synced(0, 1).ok() })
    }

    @Test
    fun `the pre-push hook is not run`() = runBlocking<Unit> {
        val marker = directory.resolve("hook-was-run")
        val hook = first.target.resolve(".git/hooks").createDirectories().resolve("pre-push")
        hook.writeText("#!/bin/sh\necho run > '$marker'\n")
        hook.setPosixFilePermissions(PosixFilePermissions.fromString("rwx------"))
        // To see that the hook works, a push by JGit's own command.
        first.inspect {
            val _ = push().setRemote(server.repository.directory.path).add("HEAD:refs/heads/other").call()
        }
        assertTrue(marker.exists())
        marker.deleteExisting()
        first.save("personal/mine.gpg", "mine")

        assertEquals(Synced(0, 1).ok(), first.sync())

        assertFalse(marker.exists())
    }

    /** Doesn't encrypt, as this is not about that. */
    private object FakeCrypto : EntryCrypto {
        override suspend fun decrypt(ciphertext: Ciphertext, allowUnprotected: Boolean) = error("not used")
        override fun isIntegrityProtected(ciphertext: Ciphertext) = error("not used")
        override fun encrypt(plaintext: Plaintext, recipients: List<String>, allowExpired: Boolean) =
            Ciphertext(plaintext.bytes.copyOf()).ok()
        override fun keyHealth(recipients: List<String>, now: Instant, warnWithin: Duration) = error("not used")
    }

    private companion object {
        val testKey = TestKeys.rsa()
        val BASE = arrayOf(file(".gpg-id", "test@example.invalid\n"), file("example.com.gpg", "entry"))
        val baseFiles = BASE.associate { it.path to it.content.decodeToString() }
        val baseNames = baseFiles.keys

        @Suppress("RedundantSuspendModifier")
        suspend fun rightPin(): Pin? = Pin("123456".toCharArray())
    }
}
