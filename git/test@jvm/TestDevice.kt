package no.rosbach.pass.git

import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKey
import no.rosbach.pass.core.Outcome
import no.rosbach.pass.core.PassService
import no.rosbach.pass.core.PasswordStore
import no.rosbach.pass.core.crypto.Ciphertext
import no.rosbach.pass.core.crypto.EntryCrypto
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.err
import no.rosbach.pass.core.errors.ChangeError
import no.rosbach.pass.core.errors.OpenError
import no.rosbach.pass.core.errors.SyncError
import no.rosbach.pass.core.ifError
import no.rosbach.pass.core.map
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.sync.ConflictSide
import no.rosbach.pass.core.sync.ConflictVersion
import no.rosbach.pass.core.sync.ConflictedFile
import no.rosbach.pass.core.sync.FileChange
import no.rosbach.pass.core.sync.StoreHistory
import no.rosbach.pass.core.sync.SyncResult
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.CardSession
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinProvider
import no.rosbach.pass.crypto.pin.PinRequest
import no.rosbach.pass.git.ssh.CardSshIdentity
import no.rosbach.pass.git.ssh.CardSshSigner
import no.rosbach.pass.git.ssh.KnownHosts
import no.rosbach.pass.git.ssh.SshPublicKey
import no.rosbach.pass.git.transport.GitAccess
import no.rosbach.pass.gitsim.GitTestServer
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.ObjectId
import org.eclipse.jgit.lib.PersonIdent
import org.eclipse.jgit.lib.RefUpdate
import org.eclipse.jgit.revwalk.RevCommit
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createDirectories
import kotlin.io.path.deleteExisting
import kotlin.io.path.invariantSeparatorsPathString
import kotlin.io.path.isRegularFile
import kotlin.io.path.readBytes
import kotlin.io.path.readText
import kotlin.io.path.relativeTo
import kotlin.io.path.writeBytes
import kotlin.io.path.writeText
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** A device with a simulated card that has [key], and a clone of its own of what [server] has, in [directory]. */
internal class TestDevice(directory: Path, name: String, server: GitTestServer, key: TestKey) {
    val target: Path = directory.resolve(name)
    val connector = SimCardConnector(SoftwareOpenPgpCard(key))
    val pinRequests = AtomicInteger()

    @Volatile
    var requestPin: suspend () -> Pin? = ::rightPin
    val session = CardSession(connector, object : PinProvider {
        override suspend fun requestPin(request: PinRequest): Pin? {
            pinRequests.incrementAndGet()
            return this@TestDevice.requestPin()
        }
    })
    private val author = CommitIdentity("pass-kmp test", "test@example.invalid")
    private val access: GitAccess = runBlocking {
        val identity = CardSshIdentity.read(session).throwIfError()
        val credentials = object : GitCredentialProvider {
            override fun sshSigners(remote: RemoteUrl) = listOf(CardSshSigner(session, identity)).ok()
        }
        val hosts = KnownHosts(directory.resolve("$name-hosts"))
        hosts.trust(server.hostKey("ssh-ed25519")).throwIfError()
        GitAccess(credentials, hosts)
    }
    var store: GitStoreRepository =
        runBlocking { GitStoreRepository.clone(server.remote, target, author, access).throwIfError() }
        private set

    init {
        pinRequests.set(0)
    }

    /** As when the app is started again. */
    fun reopen(beforeStep: (ChangeStep) -> Unit = {}) {
        store.close()
        store = tryOpen(beforeStep).throwIfError()
        assertNull(store.unfinished)
    }

    fun tryOpen(beforeStep: (ChangeStep) -> Unit = {}): Outcome<GitStoreRepository, OpenError> =
        GitStoreRepository.open(target, author, access, beforeStep)

    /** The entries, without encryption. */
    val passwords: PassService get() = PassService(PasswordStore(target), NoCrypto, store)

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

    /** What the last commit has. */
    val committed: Map<String, String>
        get() = inspect { repository.files().mapValues { it.value.decodeToString() } }

    /** Changes a file outside the app. */
    fun write(path: String, content: String) =
        target.resolve(path).apply { parent.createDirectories() }.writeText(content)

    suspend fun save(path: String, content: String) = store.exclusive {
        change("Save $path", listOf(FileChange(path, Ciphertext(content.encodeToByteArray()))))
    }.throwIfError()

    /** The files in the last [SyncResult.Conflicted], by path. */
    @Volatile
    private var seen: Map<String, ConflictedFile> = emptyMap()

    /** What was [seen] of [path]. If nothing was, both sides have deleted it, which is never in conflict. */
    fun seen(path: String): ConflictedFile {
        val none = ConflictVersion(id = null, Instant.fromEpochSeconds(0))
        return seen[path] ?: ConflictedFile(path, none, none)
    }

    suspend fun sync(): Outcome<SyncResult, SyncError> = withTimeout(20.seconds) { store.sync() }.also(::see)

    suspend fun syncAll(): Unit = sync().map { }.throwIfError()

    /** Chooses between the versions that were [seen] when this is called. */
    suspend fun resolve(vararg choices: Pair<String, ConflictSide>): Outcome<SyncResult, SyncError> {
        val choicesSeen = choices.associate { [path, side] -> seen(path) to side }
        return withTimeout(20.seconds) { store.resolve(choicesSeen) }.also(::see)
    }

    private fun see(result: Outcome<SyncResult, SyncError>) {
        val conflicted = (result as? Outcome.Ok)?.value as? SyncResult.Conflicted ?: return
        seen = conflicted.files.associateBy { it.path }
    }

    fun assertClean() = inspect {
        val status = status().call()
        assertTrue(status.isClean, "${status.uncommittedChanges} ${status.untracked}")
    }
}

/** What a server is to accept from a device with [key]. */
internal suspend fun sshPublicKey(key: TestKey): SshPublicKey {
    val session = CardSession(SimCardConnector(SoftwareOpenPgpCard(key)), object : PinProvider {
        override suspend fun requestPin(request: PinRequest): Pin? = error("not needed")
    })
    return CardSshIdentity.read(session).throwIfError().publicKey
}

/**
 * Puts every file that differs from the last commit back, and gives what it was to `change`, as if the app had changed
 * it. Those that git ignores aren't among them.
 */
internal fun StoreHistory.Scope.commitWritten(directory: Path, message: String): Outcome<Unit, ChangeError> {
    // Nothing is to be put back when nothing can be changed.
    change(message, emptyList()).ifError { return it.err() }
    val changes = git("look for changes") {
        Git.open(directory.toFile()).use { git ->
            val repository = git.repository
            val committed = files(repository, headOf(repository).tree).associate { it.path to it.id }
            changedFiles(repository).map { path ->
                val file = directory.resolve(path)
                val content = if (file.isRegularFile()) Ciphertext(file.readBytes()) else null
                val old = committed[path]
                if (old == null) file.deleteExisting()
                else file.apply { parent.createDirectories() }.writeBytes(repository.open(old).bytes)
                FileChange(path, content)
            }
        }
    }.ifError { return it.err() }
    return change(message, changes)
}

/** Commits everything in [directory] as another git tool would, also what `change` refuses. */
internal fun commitWithGit(directory: Path, message: String): Unit = Git.open(directory.toFile()).use { git ->
    val repository = git.repository
    val index = git.add().setAll(true).setWorkingTreeIterator(StoreTreeIterator(repository)).call()
    val head = headOf(repository)
    repository.newObjectInserter().use { inserter ->
        val tree = index.writeTree(inserter)
        if (tree == head.tree) return
        val person = PersonIdent("pass-kmp test", "test@example.invalid")
        val commit = insertCommit(inserter, tree, listOf(head), message, person, person)
        inserter.flush()
        assertEquals(RefUpdate.Result.FAST_FORWARD, moveBranch(repository, head, commit, "commit"))
    }
}

internal suspend fun GitStoreRepository.commitWritten(message: String): Outcome<Unit, ChangeError> =
    exclusive { commitWritten(directory, message) }

/** Doesn't encrypt, for tests that aren't about that. */
internal object NoCrypto : EntryCrypto {
    override suspend fun decrypt(ciphertext: Ciphertext, allowUnprotected: Boolean) = error("not used")
    override fun isIntegrityProtected(ciphertext: Ciphertext) = error("not used")
    override fun matchesRecipients(ciphertext: Ciphertext, recipients: List<String>) = error("not used")
    override fun encrypt(plaintext: Plaintext, recipients: List<String>, acceptedExpired: Set<String>) =
        Ciphertext(plaintext.bytes.copyOf()).ok()
    override fun keyHealth(recipients: List<String>, now: Instant, warnWithin: Duration) = error("not used")
}

@Suppress("RedundantSuspendModifier")
internal suspend fun rightPin(): Pin? = Pin("123456".toCharArray())
