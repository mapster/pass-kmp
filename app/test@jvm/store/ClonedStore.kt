package no.rosbach.pass.app.store

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import no.rosbach.pass.app.AppPaths
import no.rosbach.pass.app.SettingsFile
import no.rosbach.pass.app.card.CardAccess
import no.rosbach.pass.app.fill.Associations
import no.rosbach.pass.cardsim.ManualTap
import no.rosbach.pass.cardsim.SimCardConnector
import no.rosbach.pass.cardsim.SoftwareOpenPgpCard
import no.rosbach.pass.cardsim.TestKey
import no.rosbach.pass.cardsim.TestKeys
import no.rosbach.pass.core.EntryName
import no.rosbach.pass.core.OpenedEntry
import no.rosbach.pass.core.crypto.Plaintext
import no.rosbach.pass.core.ok
import no.rosbach.pass.core.throwIfError
import no.rosbach.pass.crypto.PassCrypto
import no.rosbach.pass.crypto.keys.PublicKeyring
import no.rosbach.pass.crypto.pin.Pin
import no.rosbach.pass.crypto.pin.PinPurpose
import no.rosbach.pass.git.CommitIdentity
import no.rosbach.pass.git.GitCredentialProvider
import no.rosbach.pass.git.GitStoreRepository
import no.rosbach.pass.git.RemoteUrl
import no.rosbach.pass.git.ssh.CardSshIdentity
import no.rosbach.pass.git.ssh.CardSshSigner
import no.rosbach.pass.git.ssh.KnownHosts
import no.rosbach.pass.git.transport.GitAccess
import no.rosbach.pass.gitsim.GitTestServer
import no.rosbach.pass.gitsim.RemoteFile
import no.rosbach.pass.gitsim.commitFiles
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.treewalk.TreeWalk
import java.nio.file.Path
import java.util.concurrent.atomic.AtomicInteger
import kotlin.io.path.createFile
import kotlin.io.path.deleteExisting
import kotlin.time.Clock
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** Stands still until [time] is set. */
class SettableClock : Clock {
    @Volatile
    var time: Instant = Clock.System.now()

    override fun now(): Instant = time
}

/**
 * A clone of a store with encrypted entries, from a real SSH server, for the tests of what changes it. The PIN is
 * remembered from the start, and entered whenever it is asked for, which [prompts] counts. With a [phone], the card is
 * held to that at first, and [reader] isn't used.
 */
class ClonedStore(
    private val directory: Path,
    private val phone: ManualTap? = null,
    private val network: LocalNetwork? = null,
) : AutoCloseable {
    val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    val clock = SettableClock()
    val paths = AppPaths(directory)
    val settings = SettingsFile.open(paths).throwIfError()
    private val knownHosts = KnownHosts(paths.knownHosts)
    val associations = Associations(paths)
    val reader = SimCardConnector(SoftwareOpenPgpCard(testKey))
    val card = CardAccess(phone ?: reader, settings.current, scope, clock)
    val prompts = AtomicInteger()

    /** Whether the PIN is entered whenever it is asked for. */
    @Volatile
    var answersPrompts = true

    lateinit var server: GitTestServer
        private set
    lateinit var store: StoreSession
        private set
    lateinit var sync: StoreSync
        private set

    /** What the server has, by path. */
    private val files = sortedMapOf<String, ByteArray>()

    init {
        val _ = scope.launch {
            card.prompt.collect { prompt ->
                if (prompt == null || !answersPrompts) return@collect
                prompts.incrementAndGet()
                prompt.submit(Pin("123456".toCharArray()))
            }
        }
    }

    /** Clones a store with [entries], for [recipients], who are trusted, and opens it. */
    suspend fun start(vararg entries: Pair<String, String>, recipients: List<TestKey> = listOf(testKey)) {
        phone?.hold(checkNotNull(reader.card))
        val identity = CardSshIdentity.read(card.session).throwIfError()
        settings.update { settings ->
            settings.copy(cardIdentity = identity.toLine(), trustedKeys = recipients.map { it.recipient }.toSet())
        }.throwIfError()
        server = GitTestServer(directory.resolve("remote.git"), identity.publicKey)
        files[".gpg-id"] = recipients.joinToString("") { it.recipient + "\n" }.encodeToByteArray()
        recipients.forEachIndexed { i, key -> files[".gpg-identities/$i.asc"] = key.publicArmored() }
        commit(*entries)
        knownHosts.trust(server.hostKey("ssh-ed25519")).throwIfError()
        val credentials = object : GitCredentialProvider {
            override fun sshSigners(remote: RemoteUrl) = listOf(CardSshSigner(card.session, identity)).ok()
        }
        val setup = CommitIdentity("setup", "setup@example.invalid")
        GitStoreRepository.clone(server.remote, paths.store, setup, GitAccess(credentials, knownHosts))
            .throwIfError().close()
        open()
        check(card.pinCached.value)
        prompts.set(0)
    }

    private suspend fun open() {
        store = StoreSession.open(paths, settings, card, knownHosts, clock, network).throwIfError()
        sync = StoreSync(store, card, settings, knownHosts, associations)
    }

    /** Opens the store again, as when the app was ended and started. */
    suspend fun reopen() {
        store.close()
        open()
    }

    /** Commits [entries] on the server, as another device does. A null content deletes one. */
    fun commit(vararg entries: Pair<String, String?>) {
        for ([name, content] in entries) {
            if (content == null) files -= "$name.gpg" else files["$name.gpg"] = encrypt(content)
        }
        commitFiles()
    }

    /** Commits a file as it is on the server, as another device does. Null deletes it. */
    fun commitFile(path: String, content: ByteArray?) {
        if (content == null) files -= path else files[path] = content
        commitFiles()
    }

    private fun commitFiles() {
        val all = files.map { [path, bytes] -> RemoteFile(path, bytes) }
        val _ = server.repository.commitFiles("main", *all.toTypedArray())
    }

    /** Syncs, as the user does. */
    suspend fun syncNow() {
        val _ = sync.now().throwIfError()
    }

    private fun encrypt(content: String): ByteArray {
        val crypto = PassCrypto(PublicKeyring.of(testKey.publicRing), setOf(testKey.primaryFingerprint), card.session)
        // Each char is one byte, so that there can be some that aren't UTF-8.
        return Plaintext(content.toByteArray(Charsets.ISO_8859_1))
            .use { crypto.encrypt(it, listOf(testKey.recipient)) }.throwIfError().bytes
    }

    fun name(path: String): EntryName = EntryName.parse(path).throwIfError()

    suspend fun open(path: String): OpenedEntry = store.passwords.open(name(path)).throwIfError()

    /** What the entry has now, as in [commit]. */
    suspend fun content(path: String): String {
        val entry = store.passwords.read(name(path)).throwIfError()
        return entry.toBytes().use { it.bytes.toString(Charsets.ISO_8859_1) }.also { entry.clear() }
    }

    /** The entries that the server has. */
    fun pushed(): List<String> {
        val repository = server.repository
        val tree = repository.resolve("refs/heads/main^{tree}")
        return TreeWalk(repository).use { walk ->
            walk.isRecursive = true
            walk.addTree(tree)
            generateSequence { if (walk.next()) walk.pathString else null }
                .filter { it.endsWith(".gpg") }.map { it.removeSuffix(".gpg") }.toList()
        }
    }

    /** The messages of the clone's commits, newest first. */
    fun history(): List<String> =
        Git.open(paths.store.toFile()).use { git -> git.log().call().map { it.fullMessage.trim() } }

    val listed: List<String> get() = store.listing.value.names.map { it.path }
    val unpushed: Int? get() = store.sync?.state?.value?.unpushed

    suspend fun forgetPin() = card.clearPin().join()

    suspend fun rememberPin() {
        card.session.withUnlockedCard(emptySet(), PinPurpose.DECRYPT) { _, _ -> }.throwIfError()
        prompts.set(0)
    }

    private val indexLock get() = paths.store.resolve(".git/index.lock")

    /** From here on, a change is recorded but can't be finished. */
    fun block() {
        indexLock.createFile()
    }

    fun unblock() = indexLock.deleteExisting()

    suspend fun until(condition: suspend () -> Boolean) =
        withTimeout(10.seconds) { while (!condition()) delay(2) }

    /** Waits for what goes on, as the store must not be in use when it closes, nor the directory when it is deleted. */
    override fun close() {
        runBlocking { withTimeout(10.seconds) { scope.coroutineContext.job.cancelAndJoin() } }
        if (::store.isInitialized) store.close()
        if (::server.isInitialized) server.close()
    }

    companion object {
        /** The key on the card. */
        val testKey = TestKeys.rsa()

        /** Its encryption subkey has expired. */
        val expiredKey by lazy { TestKeys.rsa(bits = 1024, encryptionExpiresAfter = 1.hours) }

        /** This one expires an hour from now. */
        val expiringKey by lazy { TestKeys.rsa(bits = 1024, encryptionExpiresAfter = 25.hours) }
        val revokedKey by lazy { TestKeys.rsa(bits = 1024, revokeEncryption = true) }
    }
}
